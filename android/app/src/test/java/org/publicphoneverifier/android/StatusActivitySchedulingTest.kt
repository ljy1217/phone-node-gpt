package org.publicphoneverifier.android

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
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
            val pondWordmark = views.filterIsInstance<TextView>().first { it.text.toString() == "POND" }
            assertEquals("POND wordmark remains a single line on narrow phones", 1, pondWordmark.maxLines)
            assertTrue(text.any { it.contains("내 노드 보상") && it.contains("누적 지급량 미측정") })
            assertTrue(text.any { it.contains("POND 참여자 수") && it.contains("집계 미연결") })
            assertFalse(text.any { it.contains("0.001 SOL") || it.contains("1,254,327") || it.contains("참여 노드 수") && it.contains("0명") })

            val refresh = views.filterIsInstance<Button>().first { it.text == "BTC · ETH · SOL 팁 새로고침" }
            val settings = views.filterIsInstance<Button>().first { it.text == "⚙" }
            val homeTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n홈") }
            val participantsTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n네트워크") }
            val infoTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n정보") }
            val settingsTab = views.filterIsInstance<TextView>().first { it.text.toString().endsWith("\n설정") }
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
            homeTab.performClick()
            assertFalse("Returning to the dashboard hides internal observation", refresh.isShown)
            assertFalse("Returning to the dashboard hides chain switching", chainChoices.isShown)
            settingsTab.performClick()
            assertTrue("Bottom settings button opens settings", importProfile.isShown)
            homeTab.performClick()
            participantsTab.performClick()
            val participantNotice = views.filterIsInstance<TextView>().first {
                it.text.toString().contains("POND 참여자 집계 출처가 연결되지 않아")
            }
            val profileSummary = views.filterIsInstance<TextView>().first {
                it.text.toString().contains("선택된 검증 프로필 없음")
            }
            assertTrue("Network tab explains missing POND aggregation without inventing a count", participantNotice.isShown)
            assertTrue("Network tab shows the profile status card", profileSummary.isShown)
            assertFalse("No fabricated participant count is shown", views.filterIsInstance<TextView>().any {
                it.isShown && (it.text.toString().contains("1,254,327") || it.text.toString().contains("0.001 SOL"))
            })
            infoTab.performClick()
            assertTrue("Info tab opens the device and verifier information page", views.filterIsInstance<TextView>().any {
                it.isShown && it.text.toString() == "기기 · 검증 정보"
            })
            assertTrue("Info tab shows execution history", views.filterIsInstance<TextView>().any {
                it.isShown && it.text.toString() == "검증 실행 기록"
            })
            settings.performClick()
            assertTrue("Header settings icon opens settings", refresh.isShown)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun allViews(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(allViews(root.getChildAt(index)))
    }
}
