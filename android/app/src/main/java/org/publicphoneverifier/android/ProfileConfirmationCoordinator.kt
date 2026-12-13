package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog

/** Owns the final explicit trust-confirmation dialogs and profile persistence. */
internal class ProfileConfirmationCoordinator(
    private val activity: Activity,
    private val cancelCurrentRun: () -> Unit,
    private val showMessage: (String) -> Unit,
    private val refreshStatus: () -> Unit,
    private val startAfterProfileSaved: () -> Unit
) {
    fun confirmBitcoin(profile: MobileNodeProfile) {
        val checkpoint = profile.anchor.checkpoint
        val sources = profile.sources.joinToString("\n") { "${it.identity.operatorId}: ${it.route}" }
        val message = "체인: Bitcoin Mainnet\n신뢰 체크포인트 높이: ${checkpoint.position}\n블록 해시: ${checkpoint.blockId}\n확정 깊이: 6개 블록\n한 번의 검증에서 최대 6개 헤더를 확인합니다.\n\n앱 registry가 식별한 Esplora 출처:\n$sources\n\n이 시작 체크포인트를 신뢰하려면 높이와 해시를 직접 대조해야 합니다."
        confirmChainProfile(
            title = "비트코인 신뢰 시작점 확인",
            message = message,
            profile = profile,
            chain = ChainChoice.BITCOIN,
            positiveLabel = "확인하고 프로필 저장",
            successMessage = "비트코인 증명 검증 프로필을 공통 실행 경로에 등록했습니다",
            failureMessage = "프로필 저장 실패"
        )
    }

    fun confirmEthereum(profile: MobileNodeProfile, periodText: String) {
        val checkpoint = profile.anchor.checkpoint
        val sourceSummary = profile.sources.joinToString("\n") { "${it.identity.operatorId}: ${it.route}" }
        val message = "체인: Ethereum Mainnet\n체크포인트 slot: ${checkpoint.position}\n확정 root: ${checkpoint.blockId}\nsync committee period: $periodText\n\n앱 registry가 식별한 공개 출처:\n$sourceSummary\n\n출처 운영자 확인은 HTTP 통신 경로의 식별이며, 서명·Merkle 증거는 휴대폰에서 별도로 검증합니다. 입력한 체크포인트를 신뢰 시작점으로 선택하면 되돌아갈 수 없습니다. 직접 대조한 경우에만 계속하세요."
        confirmChainProfile(
            title = "신뢰 시작점 확인",
            message = message,
            profile = profile,
            chain = ChainChoice.ETHEREUM,
            positiveLabel = "확인하고 실행 프로필 저장",
            successMessage = "이더리움 프로필을 공통 검증 엔진에 등록했습니다",
            failureMessage = "프로필 저장 실패"
        )
    }

    fun confirmSolana(profile: MobileNodeProfile, trustedEpoch: String, rankMapHash: String) {
        val message = "네트워크: Solana Mainnet Beta\n시작 슬롯: ${profile.current.position}\n시작 블록 ID: ${profile.current.blockId}\nrank map epoch: $trustedEpoch\nrank map SHA-256: $rankMapHash\n\n인증서 피드 2개와 rank map 출처 2개를 서로 독립된 곳에서 확보했는지 확인하세요. 출처 일치만으로 정직성이 증명되지는 않습니다. 체크포인트와 rank map 해시를 별도 경로에서 직접 대조한 경우에만 저장하세요."
        confirmChainProfile(
            title = "솔라나 신뢰 시작점 확인",
            message = message,
            profile = profile,
            chain = ChainChoice.SOLANA_COMPAT,
            positiveLabel = "확인하고 프로필 저장",
            successMessage = "Solana Alpenglow 프로필을 공통 검증 경로에 등록했습니다",
            failureMessage = "프로필 저장 실패"
        )
    }

    fun confirmImported(profile: MobileNodeProfile) {
        val sources = profile.sources.joinToString("\n") { "• ${it.identity.sourceId}: ${it.route} (운영자 표시는 사용자 제공)" }
        val message = "체인: ${profile.chain.chainId}\n네트워크: ${profile.chain.networkId}\n신뢰 앵커: ${profile.anchor.anchorId}\n체크포인트: ${profile.anchor.checkpoint.position} / ${profile.anchor.checkpoint.blockId}\n\n출처:\n$sources\n\n이 파일의 체크포인트는 자동으로 신뢰되지 않습니다. 출처 주소만으로 독립 운영이 증명되지 않습니다. 위 신뢰 시작점이 맞는지 별도로 확인한 뒤 저장하세요."
        AlertDialog.Builder(activity).setTitle("신뢰 시작점 직접 확인")
            .setMessage(message)
            .setNegativeButton("취소", null)
            .setPositiveButton("확인하고 저장") { _, _ -> runCatching {
                NodeProfileStore(activity).put(profile.copy(trustConfirmed = true), explicitTrustConfirmation = true)
            }.onSuccess {
                runCatching { cancelCurrentRun() }
                showMessage("프로필 저장됨. 플러그인 지원 여부를 확인합니다.")
                refreshStatus()
                if (profile.chain == solana.alpenglow.SolanaMobilePlugin.CHAIN) enableAutomaticVerification()
            }.onFailure { showMessage(it.message ?: "프로필 저장 실패") } }
            .show()
    }

    private fun confirmChainProfile(
        title: String,
        message: String,
        profile: MobileNodeProfile,
        chain: ChainChoice,
        positiveLabel: String,
        successMessage: String,
        failureMessage: String
    ) {
        AlertDialog.Builder(activity).setTitle(title)
            .setMessage(message)
            .setNegativeButton("취소", null)
            .setPositiveButton(positiveLabel) { _, _ -> runCatching {
                NodeProfileStore(activity).put(profile.copy(trustConfirmed = true), explicitTrustConfirmation = true)
                NodePreferences.saveChain(activity, chain)
                cancelCurrentRun()
            }.onSuccess {
                showMessage(successMessage)
                refreshStatus()
                if (profile.chain == solana.alpenglow.SolanaMobilePlugin.CHAIN) enableAutomaticVerification()
            }.onFailure { showMessage(it.message ?: failureMessage) } }
            .show()
    }

    private fun enableAutomaticVerification() {
        activity.getSharedPreferences("node_status_v1", Activity.MODE_PRIVATE)
            .edit().putBoolean("autoNodeEnabled", true).apply()
        startAfterProfileSaved()
    }
}
