package org.publicphoneverifier.android

import android.content.Context
import core.ChainCheckpoint
import core.ChainRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VerificationRunStateTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)

    @Test fun newGenerationClearsPriorResultAndExecutionIdentity() {
        prefs.edit().clear().putString("lastResultProfileId", "old-profile")
            .putString("mobileResultGeneration", "old-generation")
            .putString("mobileResultExecutionId", "old-execution")
            .putLong("lastConfirmedHeight", 99).putString("lastConfirmedHash", "old-hash").commit()

        val generation = VerificationRunState.newGeneration()
        VerificationRunState.prepare(prefs, generation)

        val run = VerificationRunState.snapshot(prefs)
        assertEquals(generation, run.generation)
        assertEquals("STARTING", run.status)
        assertNullValues("lastResultProfileId", "mobileResultGeneration", "mobileResultExecutionId",
            "lastConfirmedHeight", "lastConfirmedHash", "lastBytesReceived")
        assertEquals("NOT_RUN", prefs.getString("proofStatus", null))
    }

    @Test fun lateOldExecutionCannotOverwriteTheCurrentRun() {
        val oldGeneration = VerificationRunState.newGeneration()
        val oldExecution = VerificationRunState.newExecutionId()
        VerificationRunState.prepare(prefs, oldGeneration)
        assertTrue(VerificationRunState.begin(prefs, oldGeneration, oldExecution, "profile-old"))

        val currentGeneration = VerificationRunState.newGeneration()
        val currentExecution = VerificationRunState.newExecutionId()
        VerificationRunState.prepare(prefs, currentGeneration)
        assertTrue(VerificationRunState.begin(prefs, currentGeneration, currentExecution, "profile-current"))
        assertFalse(VerificationRunState.finish(
            prefs, oldGeneration, oldExecution, "profile-old", "VERIFIED", "late", "VERIFIED", "ACCEPTED",
            12, ChainCheckpoint(ChainRef("chain", "network"), "10", "old-hash")
        ))

        val snapshot = VerificationRunState.snapshot(prefs)
        assertEquals(currentGeneration, snapshot.generation)
        assertEquals(currentExecution, snapshot.executionId)
        assertEquals("RUNNING", snapshot.status)
        assertEquals("profile-current", snapshot.profileId)
        assertFalse(prefs.contains("lastResultProfileId"))
    }

    @Test fun cancellationRemainsRequestedUntilWorkerOrWorkManagerConfirmsStop() {
        val generation = VerificationRunState.newGeneration()
        val execution = VerificationRunState.newExecutionId()
        VerificationRunState.prepare(prefs, generation)
        assertTrue(VerificationRunState.begin(prefs, generation, execution, "profile"))

        assertTrue(VerificationRunState.requestCancel(prefs, generation))
        assertEquals("RUNNING", VerificationRunState.snapshot(prefs).status)
        assertEquals("CANCEL_REQUESTED", VerificationRunState.snapshot(prefs).cancelState)
        assertFalse(VerificationRunState.finish(
            prefs, generation, execution, "profile", "VERIFIED", "too-late", "VERIFIED", "ACCEPTED", 1, null
        ))
        assertEquals("CANCEL_REQUESTED", VerificationRunState.snapshot(prefs).cancelState)

        assertTrue(VerificationRunState.completeCancellation(prefs, generation, execution, "WORK_CANCELLED"))
        assertEquals("CANCELLED", VerificationRunState.snapshot(prefs).status)
        assertEquals("CANCELLED", VerificationRunState.snapshot(prefs).cancelState)
        assertEquals("NOT_RUN", prefs.getString("proofStatus", null))
    }

    @Test fun recreatedPreflightCancellationCanSettleWhenSchedulerHasNoActiveWork() {
        val generation = VerificationRunState.newGeneration()
        VerificationRunState.prepare(prefs, generation)
        assertTrue(VerificationRunState.requestCancel(prefs, generation))

        assertFalse(VerificationRunState.completeCancellationIfNoActiveWork(prefs, generation, hasActiveWork = true))
        assertEquals("STARTING", VerificationRunState.snapshot(prefs).status)
        assertEquals("CANCEL_REQUESTED", VerificationRunState.snapshot(prefs).cancelState)

        assertTrue(VerificationRunState.completeCancellationIfNoActiveWork(prefs, generation, hasActiveWork = false))
        assertEquals("CANCELLED", VerificationRunState.snapshot(prefs).status)
        assertEquals("CANCELLED", VerificationRunState.snapshot(prefs).cancelState)
        assertEquals("NOT_RUN", prefs.getString("proofStatus", null))
    }

    @Test fun stalePreflightCannotReplaceWorkScheduledByTheRestartedGeneration() {
        val oldGeneration = VerificationRunState.newGeneration()
        VerificationRunState.prepare(prefs, oldGeneration)
        assertTrue(VerificationRunState.requestCancel(prefs, oldGeneration))
        assertTrue(VerificationRunState.completeCancellationIfNoActiveWork(prefs, oldGeneration, hasActiveWork = false))

        val restartedGeneration = VerificationRunState.newGeneration()
        VerificationRunState.prepare(prefs, restartedGeneration)
        var oldRequestScheduled = false
        var restartedRequestScheduled = false

        assertFalse(VerificationRunState.enqueueIfCurrentAndNotCancelled(prefs, oldGeneration) {
            oldRequestScheduled = true
            true
        })
        assertTrue(VerificationRunState.enqueueIfCurrentAndNotCancelled(prefs, restartedGeneration) {
            restartedRequestScheduled = true
            true
        })
        assertFalse(oldRequestScheduled)
        assertTrue(restartedRequestScheduled)
    }

    @Test fun oneExecutionCanPublishOnlyOneFinalResult() {
        val generation = VerificationRunState.newGeneration()
        val execution = VerificationRunState.newExecutionId()
        val checkpoint = ChainCheckpoint(ChainRef("chain", "network"), "10", "block-10")
        VerificationRunState.prepare(prefs, generation)
        assertTrue(VerificationRunState.begin(prefs, generation, execution, "profile"))

        assertTrue(VerificationRunState.finish(
            prefs, generation, execution, "profile", "VERIFIED", "proof accepted", "VERIFIED", "ACCEPTED", 20, checkpoint
        ))
        assertFalse(VerificationRunState.finish(
            prefs, generation, execution, "profile", "UNAVAILABLE", "late error", "NOT_RUN", "NOT_RUN", null, null
        ))
        assertEquals("VERIFIED", VerificationRunState.snapshot(prefs).status)
        assertEquals("proof accepted", prefs.getString("mobileReason", null))
        assertEquals("block-10", prefs.getString("lastConfirmedHash", null))
    }

    private fun assertNullValues(vararg keys: String) {
        keys.forEach { assertFalse("$it should be removed", prefs.contains(it)) }
    }
}
