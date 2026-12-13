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

    @Test fun screenUsesDashboardTabsAndKeepsMultiChainObservationInsideSettings() {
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
            assertTrue(text.any { it.contains("내 노드 보상") && it.contains("0 SOL") && it.contains("지급 자료 미연결") })
            assertTrue(text.any { it.contains("참여 노드 수") && it.contains("0명") && it.contains("실집계 대기") })
            assertTrue(text.any { it.contains("내 노드 번호") && it.contains("등록 대기") })
            assertTrue(text.any { it == "앱 전력" })
            assertTrue(text.any { it == "미측정" })
            assertTrue(text.any { it.contains("누적 실행") && it.contains("검증 기록") })

            val refresh = views.filterIsInstance<Button>().first { it.text == "BTC · ETH · SOL 팁 새로고침" }
            val settings = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n설정") }
            val homeTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n홈") }
            val participantsTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n네트워크") }
            val start = views.filterIsInstance<Button>().first { it.text == "검증 시작" }
            val importProfile = views.filterIsInstance<Button>().first { it.text == "기존 체인 프로필 가져오기" }
            val profileSetup = views.filterIsInstance<Button>().first { it.text == "체인 프로필 설정" }
            val chainChoices = views.filterIsInstance<RadioGroup>().first()
            assertFalse("Verification must start after an explicitly trusted profile is saved, without a start button", start.isShown)
            assertFalse("Profile management belongs in settings", importProfile.isShown)
            assertFalse("Profile setup button belongs in settings", profileSetup.isShown)
            assertFalse("Multi-chain RPC observation must be hidden on the customer screen", refresh.isShown)
            assertFalse("Chain switching must stay out of the customer home view", chainChoices.isShown)
            settings.performClick()
            assertTrue("Profile import appears inside settings", importProfile.isShown)
            assertTrue("Profile setup appears inside settings", profileSetup.isShown)
            assertTrue("Multi-chain observation appears only after opening settings", refresh.isShown)
            assertTrue("Chain switching appears only inside settings", chainChoices.isShown)
            homeTab.performClick()
            assertFalse("Returning to the dashboard hides internal observation", refresh.isShown)
            assertFalse("Returning to the dashboard hides chain switching", chainChoices.isShown)
            participantsTab.performClick()
            val participantNotice = views.filterIsInstance<TextView>().first {
                it.text.toString().contains("현재 POND 참여자 집계 자료가 연결되지 않아 0명으로 표시")
            }
            assertTrue("The zero participant placeholder explains that live aggregation is not connected", participantNotice.isShown)
            assertFalse("No fabricated participant count is shown", views.filterIsInstance<TextView>().any {
                it.isShown && it.text.toString().contains("1,254,327")
            })
            settings.performClick()
            assertTrue("Bottom settings tab opens settings", refresh.isShown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun allViews(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(allViews(root.getChildAt(index)))
    }
}
