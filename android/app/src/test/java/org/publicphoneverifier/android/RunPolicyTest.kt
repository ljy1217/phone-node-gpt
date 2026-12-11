package org.publicphoneverifier.android

import androidx.work.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunPolicyTest {
    @Test fun unpluggedRunsRemainSubjectToNetworkAndBatteryGates() {
        assertTrue(RunPolicy.mayRun(wifi = true, unmetered = true, batteryLow = false))
        assertFalse(RunPolicy.mayRun(wifi = false, unmetered = true, batteryLow = false))
        assertFalse(RunPolicy.mayRun(wifi = true, unmetered = false, batteryLow = false))
        assertFalse(RunPolicy.mayRun(wifi = true, unmetered = true, batteryLow = true))
    }

    @Test fun temperatureAndDeadlineGuardsStayStrict() {
        assertFalse(RunPolicy.mustStop(399))
        assertTrue(RunPolicy.mustStop(400))
        assertTrue(RunPolicy.mustStop(null))
        assertFalse(RunPolicy.timeLimitReached(1_000, 300_999))
        assertTrue(RunPolicy.timeLimitReached(1_000, 301_000))
    }

    @Test fun selectedProfileStartCreatesOneBoundedNonRecurringRequest() {
        val request = SelectedNodeWork.oneTimeRequest("profile-1", "generation-1")
        val constraints = request.workSpec.constraints
        assertEquals(0L, request.workSpec.intervalDuration)
        assertFalse(constraints.requiresCharging())
        assertTrue(constraints.requiresBatteryNotLow())
        assertEquals(NetworkType.UNMETERED, constraints.requiredNetworkType)
        assertEquals("profile-1", request.workSpec.input.getString(NodeWorker.INPUT_PROFILE_ID))
        assertEquals("generation-1", request.workSpec.input.getString(VerificationRunState.INPUT_GENERATION))
        assertTrue(request.tags.contains(VerificationRunState.workTag("generation-1")))
    }

    @Test fun manualGateAllowsUnpluggedButRejectsUnsafeNetworkOrBattery() {
        var enqueues = 0
        listOf(
            WifiReadiness(charging = false, wifi = false, unmetered = true, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = false, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = false)
        ).forEach { readiness ->
            assertEquals(ManualCheckGate.WAIT_MESSAGE, ManualCheckGate.request(readiness) { enqueues++ })
        }
        val result = ManualCheckGate.request(
            WifiReadiness(charging = false, wifi = true, unmetered = true, batteryNotLow = true)
        ) { enqueues++ }
        assertEquals("확인 작업을 예약했습니다", result)
        assertEquals(1, enqueues)
    }
}
