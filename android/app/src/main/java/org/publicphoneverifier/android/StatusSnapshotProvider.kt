package org.publicphoneverifier.android

import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Builds the screen's status projection away from the Android view layer. */
internal class StatusSnapshotProvider(private val context: Context) {
    internal data class Snapshot(
        val startEnabled: Boolean,
        val stopEnabled: Boolean,
        val chainInfo: String,
        val statusText: String
    )

    fun build(
        preferences: SharedPreferences,
        workInfos: List<WorkInfo>,
        startPending: Boolean
    ): Snapshot {
        val time = preferences.getLong("lastAt", 0L).takeIf { it > 0 }
            ?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(it)) }
            ?: "기록 없음"
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val count = if (preferences.getString("countDay", null) == today) preferences.getInt("count", 0) else 0
        val runtime = MobileRuntimeBindings.current(context)
        val profiles = NodeProfileStore(context)
        val selectedProfile = runCatching { profiles.selected() }.getOrNull()
        val preflight = MobileNodeController(profiles, runtime).preflight(selectedProfile?.profileId)
        val selectedAvailable = selectedProfile != null && preflight == null
        val run = VerificationRunState.snapshot(preferences)
        val resultProfileId = preferences.getString("lastResultProfileId", "").orEmpty()
        val resultProfile = resultProfileId.takeIf { it.isNotBlank() && it != selectedProfile?.profileId }
            ?.let { runCatching { profiles.get(it) }.getOrNull() }
        val resultMatchesSelection = selectedProfile != null && selectedProfile.profileId == resultProfileId &&
            preferences.getString("mobileResultGeneration", null) == run.generation &&
            !preferences.getString("mobileResultExecutionId", "").isNullOrBlank() &&
            run.status in setOf("VERIFIED", "MISMATCH", "UNAVAILABLE", "FAILED")
        val runtimeMatchesSelection = selectedProfile != null && selectedProfile.profileId == run.profileId &&
            run.generation != null
        val currentWork = run.generation?.let { generation ->
            workInfos.firstOrNull { it.tags.contains(VerificationRunState.workTag(generation)) }
        }
        val workActive = currentWork?.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)
        val runActive = run.status in setOf("STARTING", "QUEUED", "OS_DEFERRED", "RUNNING")
        val startEnabled = selectedAvailable && !startPending && !workActive && !runActive && run.cancelState != "CANCEL_REQUESTED"
        val stopEnabled = selectedProfile != null && (workActive || startPending || runActive || run.cancelState == "CANCEL_REQUESTED")
        val chainText = when {
            selectedAvailable -> "선택된 모바일 프로필: ${selectedProfile!!.chain.chainId}/${selectedProfile!!.chain.networkId}\n정책 사전검사 통과\n실행 예약은 네트워크·배터리 상태에 따라 OS가 지연할 수 있습니다.\n화면 꺼짐 중 실행은 보장되지 않습니다."
            selectedProfile != null -> "선택된 모바일 프로필: ${selectedProfile.chain.chainId}/${selectedProfile.chain.networkId}\n시작 불가: ${preflight?.let(::readinessMessage) ?: "사전 확인 필요"}"
            else -> "시작 불가: ${preflight?.let(::readinessMessage) ?: "사용자가 확인한 모바일 프로필이 없습니다"}"
        }
        val trustCheckpoint = selectedProfile?.let {
            "${it.chain.chainId}/${it.chain.networkId} · position=${it.current.position} · root=${it.current.blockId}"
        } ?: "사용자 확인된 모바일 프로필 없음 · 신뢰 시작점 미사용"
        val confirmedHeight = if (resultMatchesSelection) preferences.getLong("lastConfirmedHeight", -1L)
            .takeIf { it >= 0 }?.toString() ?: "실제 확인 기록 없음" else "현재 실행 결과 없음"
        val confirmedHash = if (resultMatchesSelection) preferences.getString("lastConfirmedHash", "기록 없음") else "현재 실행 결과 없음"
        val daily = MeasurementJournal(context).daily()
        val runStatusLabel = when {
            run.cancelState == "CANCEL_REQUESTED" -> "취소 요청 · Worker 종료 확인 중"
            run.cancelState == "CANCELLED" -> "예약 취소 완료${if (run.status in setOf("VERIFIED", "MISMATCH", "UNAVAILABLE")) " · 마지막 검증 ${run.status}" else ""}"
            currentWork?.state == WorkInfo.State.RUNNING || run.status == "RUNNING" -> "실행 중"
            run.status == "VERIFIED" -> "검증 완료"
            run.status == "MISMATCH" -> "증거 불일치"
            run.status == "UNAVAILABLE" -> "검증 미완료"
            run.status == "FAILED" -> "작업 실패"
            run.status == "STARTING" -> "프로필 사전검사 중"
            currentWork?.state == WorkInfo.State.ENQUEUED || currentWork?.state == WorkInfo.State.BLOCKED ->
                if (run.status == "OS_DEFERRED") "OS 대기" else "실행 예약됨"
            currentWork?.state == WorkInfo.State.FAILED -> "실행 실패"
            runtimeMatchesSelection -> run.status
            else -> "시작 전"
        }
        val currentResult = resultMatchesSelection && run.status !in setOf("RUNNING", "STARTING", "QUEUED", "OS_DEFERRED", "CANCELLED")
        val statusText = listOf(
            "작업 상태   ${if (runtimeMatchesSelection || workActive || startPending || runActive || run.cancelState == "CANCEL_REQUESTED") runStatusLabel else "선택 프로필 상태 없음"}",
            "실행 ID   ${if (runtimeMatchesSelection) run.executionId?.take(8) ?: "예약 대기" else "없음"}",
            "판정 결과   ${if (currentResult) preferences.getString("proofStatus", "기록 없음") else "현재 실행 결과 없음"} · 출처 ${if (currentResult) preferences.getString("sourcePolicyStatus", "기록 없음") else "기록 미연결"}",
            "결과 체인   ${if (resultMatchesSelection) selectedProfile!!.chain.chainId else resultProfile?.chain?.chainId?.let { "$it (현재 선택 프로필과 다름)" } ?: "선택 프로필 결과 없음"}",
            "최근 확정 높이   $confirmedHeight",
            "최근 확정 해시   $confirmedHash",
            "신뢰 시작점   $trustCheckpoint",
            "마지막 실행   $time",
            "오늘 작업   전체 ${daily.runs}회 · 검증 완료 ${daily.verifiedRuns}회 · 수신 ${daily.knownBytes}바이트 · 바이트 미확인 ${daily.runsWithoutByteCount}회",
            "앱 추가 배터리 사용량   ${daily.additionalBatteryUseLabel}",
            "작업 전후 관측 잔량 변화 합   ${daily.observedBatteryLevelDeltaPercent}% (앱 소비량 아님)",
            "기기 키   ${preferences.getString("keyKind", "미생성")}",
            "상태 설명   ${if (runtimeMatchesSelection) run.reason.ifBlank { "실행 기록 없음" } else "다른 프로필 실행 기록"}"
        ).joinToString("\n\n")
        return Snapshot(startEnabled, stopEnabled, chainText, statusText)
    }

    private fun readinessMessage(status: MobileNodeStatus): String = when (status.reason.substringBefore(':')) {
        "USER_CONFIRMED_PROFILE_REQUIRED" -> "검증을 시작하려면 기존 프로필을 가져오거나 체인 설정에서 새 프로필을 만들어야 합니다"
        "USER_PROFILE_INVALID" -> "프로필을 읽을 수 없습니다"
        "START_POINT_NOT_USER_CONFIRMED" -> "신뢰 시작점에 대한 사용자 확인이 필요합니다"
        "CHAIN_PLUGIN_UNAVAILABLE" -> "이 체인의 검증 플러그인이 앱에 없습니다"
        "EVIDENCE_TRANSPORT_UNAVAILABLE" -> "증거 전송 기능을 사용할 수 없습니다"
        "SOURCE_POLICY_NEEDS_MORE_SOURCES" -> "검증 정책이 요구하는 출처 수가 부족합니다"
        "SOURCE_POLICY_OPERATOR_GROUPS_UNCONFIRMED" -> "필요한 출처 운영자 그룹이 신뢰 registry에 등록되지 않았습니다"
        "SOURCE_POLICY_NETWORK_GROUPS_UNCONFIRMED" -> "필요한 출처 네트워크 그룹이 신뢰 registry에 등록되지 않았습니다"
        "PROFILE_CHAIN_NETWORK_MISMATCH" -> "프로필과 체크포인트의 체인 또는 네트워크가 다릅니다"
        "CHECKPOINT_ORDER_UNAVAILABLE" -> "체크포인트 순서를 확인할 수 없습니다"
        "CURRENT_CHECKPOINT_BEFORE_TRUST_ANCHOR" -> "현재 체크포인트가 신뢰 시작점보다 이전입니다"
        "CHECKPOINT_ORDER_INCOMPARABLE" -> "체크포인트 순서를 비교할 수 없습니다"
        else -> "검증 시작 조건을 충족하지 못했습니다 (${status.reason})"
    }
}
