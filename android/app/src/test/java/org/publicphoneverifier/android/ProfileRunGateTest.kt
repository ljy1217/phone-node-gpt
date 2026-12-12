package org.publicphoneverifier.android

import core.BoundedRunControl
import core.RunBudget
import core.RunLimitException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRunGateTest {
    @Test fun normalRunAcquiresAndReleasesItsExclusiveLease() {
        val first = ProfileRunGate.tryAcquire()
        assertNotNull(first)
        assertNull("overlapping run must be rejected", ProfileRunGate.tryAcquire())
        first!!.close()
        assertNotNull("a run may start after completion", ProfileRunGate.tryAcquire()?.also { it.close() })
    }

    @Test fun cancellationDisconnectsTheActiveBlockingConnectionImmediately() {
        val delegate = BoundedRunControl(RunBudget(1, 1, 32, 32, 0, 5_000))
        val control = CancellationAwareRunControl(delegate)
        val connection = RecordingConnection(URL("https://example.invalid"))
        val registration = control.register(connection)
        control.cancel("WORK_CANCELLED")
        assertTrue("cancel must disconnect the active socket", connection.disconnected)
        try { control.checkActive(); throw AssertionError("cancelled control remained active") }
        catch (e: RunLimitException) { assertEquals("WORK_CANCELLED", e.reason) }
        registration.close()
    }

    @Test fun cancellationBeforeConnectionRegistrationDoesNotLeaveSocketOpen() {
        val control = CancellationAwareRunControl(BoundedRunControl(RunBudget(1, 1, 32, 32, 0, 5_000)))
        control.cancel("USER_STOP_REQUESTED")
        val connection = RecordingConnection(URL("https://example.invalid"))
        control.register(connection)
        assertTrue(connection.disconnected)
    }

    private class RecordingConnection(url: URL) : HttpURLConnection(url) {
        @Volatile var disconnected = false
        override fun disconnect() { disconnected = true }
        override fun usingProxy(): Boolean = false
        override fun connect() { connected = true }
    }
}
