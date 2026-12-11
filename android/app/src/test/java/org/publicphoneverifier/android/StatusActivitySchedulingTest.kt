package org.publicphoneverifier.android

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StatusActivitySchedulingTest {
    @Test fun meteredNetworkIsNotReportedAsReadyForTheUnmeteredProfileScheduler() {
        assertFalse(MobileRuntimeReadiness(connected = true, batteryNotLow = true, unmetered = false).ready)
        assertTrue(MobileRuntimeReadiness(connected = true, batteryNotLow = true, unmetered = true).ready)
    }

    @Test fun cancellationWaitsForOlderGenerationWorkInTheSameUniqueChain() {
        assertTrue(uniqueWorkChainHasActiveItems(listOf(
            androidx.work.WorkInfo.State.RUNNING,
            androidx.work.WorkInfo.State.CANCELLED
        )))
        assertFalse(uniqueWorkChainHasActiveItems(listOf(
            androidx.work.WorkInfo.State.CANCELLED,
            androidx.work.WorkInfo.State.SUCCEEDED
        )))
    }

    @Test fun cancellationRequiresConfirmedSchedulerQueryAndNoActiveGeneration() {
        val oldGenerationRunning = listOf(androidx.work.WorkInfo.State.RUNNING)
        val oldGenerationStopped = listOf(androidx.work.WorkInfo.State.CANCELLED)
        assertFalse(maySettleCancellation("current", "CANCEL_REQUESTED", null, emptyList()))
        assertFalse(maySettleCancellation("current", "CANCEL_REQUESTED", "current", oldGenerationRunning))
        assertTrue(maySettleCancellation("current", "CANCEL_REQUESTED", "current", oldGenerationStopped))
        assertFalse(maySettleCancellation("other", "CANCEL_REQUESTED", "current", oldGenerationStopped))
    }

    @Test fun screenDoesNotExposeLegacySchedulerOrChargingClaimAndShowsCurrentControls() {
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        try {
            val text = allViews(controller.get().window.decorView).mapNotNull { view ->
                when (view) {
                    is Button -> view.text?.toString()
                    is TextView -> view.text?.toString()
                    else -> null
                }
            }
            assertFalse(text.any { it.contains("이전 시험용 정기 확인 예약") })
            assertFalse(text.any { it.contains("충전·비종량") || it.contains("충전 중") })
            assertTrue(text.any { it == "검증 시작" })
            assertTrue(text.any { it == "검증 중지" })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun allViews(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(allViews(root.getChildAt(index)))
    }
}
