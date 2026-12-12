package org.publicphoneverifier.android

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioGroup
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
        assertFalse(MobileRuntimeReadiness(connected = true, batteryNotLow = true, unmetered = true).ready)
        assertTrue(MobileRuntimeReadiness(connected = true, batteryNotLow = true, unmetered = true, charging = true).ready)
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

    @Test fun screenKeepsMultiChainObservationInsideOptInTestSettings() {
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        try {
            val root = controller.get().window.decorView
            val views = allViews(root)
            val text = views.mapNotNull { view -> when (view) {
                is Button -> view.text?.toString()
                is TextView -> view.text?.toString()
                else -> null
            } }
            assertFalse(text.any { it.contains("이전 시험용 정기 확인 예약") })
            assertFalse(text.any { it.contains("충전·비종량") || it.contains("충전 중") })
            assertTrue(text.any { it == "검증 시작" })
            assertTrue(text.any { it == "검증 중지" })

            val refresh = views.filterIsInstance<Button>().first { it.text == "BTC · ETH · SOL 팁 새로고침" }
            val settings = views.filterIsInstance<Button>().first { it.text == "⚙" }
            val start = views.filterIsInstance<Button>().first { it.text == "검증 시작" }
            val importProfile = views.filterIsInstance<Button>().first { it.text == "기존 체인 프로필 가져오기" }
            val chainChoices = views.filterIsInstance<RadioGroup>().first()
            assertFalse("Verification must start after an explicitly trusted profile is saved, without a start button", start.isShown)
            assertFalse("Profile management belongs in settings", importProfile.isShown)
            assertFalse("Multi-chain RPC observation must be hidden on the customer screen", refresh.isShown)
            assertFalse("Chain switching must stay out of the customer home view", chainChoices.isShown)
            settings.performClick()
            assertTrue("Profile import appears inside settings", importProfile.isShown)
            assertTrue("Multi-chain observation appears only after opening settings", refresh.isShown)
            assertTrue("Chain switching appears only inside settings", chainChoices.isShown)
            settings.performClick()
            assertFalse("Closing settings stops exposing the internal panel", refresh.isShown)
            assertFalse("Closing settings hides chain switching", chainChoices.isShown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun allViews(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(allViews(root.getChildAt(index)))
    }
}
