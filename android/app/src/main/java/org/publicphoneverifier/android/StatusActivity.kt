package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One native settings/status screen; it exposes no signing control or WebView. */
class StatusActivity : Activity() {
    companion object { private const val MOBILE_WORK_NAME = "mobile-runtime-selected-profile-v2" }
    private lateinit var status: TextView
    private lateinit var chainInfo: TextView
    private lateinit var startNodeButton: Button
    private lateinit var stopNodeButton: Button
    private lateinit var bitcoinPanel: LinearLayout
    private lateinit var ethereumPanel: LinearLayout
    private lateinit var solanaPanel: LinearLayout
    private lateinit var source1: EditText
    private lateinit var source2: EditText
    private lateinit var checkpointHeight: EditText
    private lateinit var checkpointHash: EditText
    private lateinit var solanaRpc1: EditText
    private lateinit var solanaRpc2: EditText
    private lateinit var beacon1: EditText
    private lateinit var beacon2: EditText
    private lateinit var operator1: EditText
    private lateinit var operator2: EditText
    private lateinit var ethereumRoot: EditText
    private lateinit var ethereumPeriod: EditText
    private lateinit var ethereumSlot: EditText
    private val fileRequest = 442
    private val profileRequest = 443
    private val documentExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mobile1-document-import").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cancel static-key trial work left by older installs. Profile-ID work
        // uses a separate key and remains the only user-facing scheduler.
        runCatching {
            val workManager = WorkManager.getInstance(this)
            LegacyNodeWorkMigration.cancelPending { name -> workManager.cancelUniqueWork(name) }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
            setBackgroundColor(Color.rgb(247, 246, 252))
        }
        val scroll = ScrollView(this).apply {
            addView(content)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        content.addView(TextView(this).apply {
            text = "모바일1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 27f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(35, 24, 69))
        })
        content.addView(TextView(this).apply {
            text = "휴대폰에서 블록체인 증거를 직접 확인합니다"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(103, 97, 119))
            setPadding(0, dp(3), 0, dp(14))
        })
        chainInfo = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(63, 48, 106))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedSurface(Color.WHITE, 16)
        }
        content.addView(chainInfo, lp())
        startNodeButton = Button(this).apply {
            text = "노드 시작"
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(102, 56, 190))
            setOnClickListener { startMobileNode() }
        }
        content.addView(startNodeButton, lp())
        stopNodeButton = Button(this).apply {
            text = "모바일 검증 중지"
            backgroundTintList = ColorStateList.valueOf(Color.rgb(232, 228, 240))
            setTextColor(Color.rgb(54, 45, 70))
            setOnClickListener { stopMobileNode() }
        }
        content.addView(stopNodeButton, lp())
        content.addView(Button(this).apply {
            text = "체인 검증 프로필 가져오기 (최초 1회)"
            setOnClickListener { chooseMobileProfile() }
        }, lp())
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        content.addView(Button(this).apply {
            text = "고급 설정 / 이전 시험 도구"
            setOnClickListener { advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }, lp())
        advanced.addView(TextView(this).apply {
            text = "아래 체인별 값은 이전 시험 설정입니다. 새 프로필 기반 노드 시작과 별도이며, 주소나 체크포인트를 저장해도 검증 작업은 예약되지 않습니다."
            textSize = 14f
            setPadding(0, dp(8), 0, dp(8))
        }, lp())
        val choices = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val bitcoinRadio = RadioButton(this).apply { id = View.generateViewId(); text = "비트코인 (기본)" }
        val ethereumRadio = RadioButton(this).apply { id = View.generateViewId(); text = "이더리움" }
        val solanaRadio = RadioButton(this).apply { id = View.generateViewId(); text = "솔라나 호환" }
        choices.addView(bitcoinRadio); choices.addView(ethereumRadio); choices.addView(solanaRadio); advanced.addView(choices, lp())

        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(47, 42, 61))
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedSurface(Color.WHITE, 20)
        }
        content.addView(status, lp())

        bitcoinPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        source1 = EditText(this).apply { hint = "공개 HTTPS 헤더 출처 1"; inputType = 33 }
        source2 = EditText(this).apply { hint = "공개 HTTPS 헤더 출처 2"; inputType = 33 }
        checkpointHeight = EditText(this).apply { hint = "신뢰 체크포인트 높이"; inputType = 2 }
        checkpointHash = EditText(this).apply { hint = "신뢰 체크포인트 블록 해시"; inputType = 33 }
        bitcoinPanel.addView(source1, lp()); bitcoinPanel.addView(source2, lp())
        bitcoinPanel.addView(checkpointHeight, lp()); bitcoinPanel.addView(checkpointHash, lp())
        bitcoinPanel.addView(Button(this).apply { text = "기본값 채우기"; setOnClickListener { fillBitcoinDefaults() } }, lp())
        bitcoinPanel.addView(Button(this).apply { text = "비트코인 설정 저장"; setOnClickListener { saveBitcoinSettings() } }, lp())
        advanced.addView(bitcoinPanel, lp())

        ethereumPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ethereumPanel.addView(TextView(this).apply {
            text = "신뢰 root·period·slot을 직접 입력합니다. 실행 출처는 앱의 고정 registry에서 PublicNode와 ChainSafe Lodestar만 확인합니다."
            textSize = 14f
        }, lp())
        beacon1 = EditText(this).apply { hint = "https://ethereum-beacon-api.publicnode.com"; inputType = 33 }
        beacon2 = EditText(this).apply { hint = "https://lodestar-mainnet.chainsafe.io"; inputType = 33 }
        operator1 = EditText(this).apply { hint = "출처 운영자 ID: publicnode"; inputType = 1 }
        operator2 = EditText(this).apply { hint = "출처 운영자 ID: chainsafe"; inputType = 1 }
        ethereumRoot = EditText(this).apply { hint = "신뢰 finalized block root (64자리 hex)"; inputType = 33 }
        ethereumPeriod = EditText(this).apply { hint = "신뢰 sync committee period"; inputType = 2 }
        ethereumSlot = EditText(this).apply { hint = "신뢰 finalized block slot"; inputType = 2 }
        ethereumPanel.addView(beacon1, lp()); ethereumPanel.addView(beacon2, lp())
        ethereumPanel.addView(operator1, lp()); ethereumPanel.addView(operator2, lp())
        ethereumPanel.addView(ethereumRoot, lp()); ethereumPanel.addView(ethereumPeriod, lp()); ethereumPanel.addView(ethereumSlot, lp())
        ethereumPanel.addView(Button(this).apply { text = "이더리움 검증 프로필 만들기"; setOnClickListener { saveEthereumSettings() } }, lp())
        advanced.addView(ethereumPanel, lp())

        solanaPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        solanaPanel.addView(TextView(this).apply {
            text = "현재 Alpenglow 체인은 확인 불가\n솔라나 호환 화면과 RPC 설정은 유지되며, 확인·서명 작업은 실행하지 않습니다."
            textSize = 15f
        }, lp())
        solanaRpc1 = EditText(this).apply { hint = "공개 RPC 주소 1 (HTTPS)"; inputType = 33 }
        solanaRpc2 = EditText(this).apply { hint = "공개 RPC 주소 2 (HTTPS)"; inputType = 33 }
        solanaPanel.addView(solanaRpc1, lp()); solanaPanel.addView(solanaRpc2, lp())
        solanaPanel.addView(Button(this).apply { text = "솔라나 RPC 주소 저장"; setOnClickListener {
            runCatching { NodeConfig.saveRpc(this@StatusActivity, solanaRpc1.text.toString(), solanaRpc2.text.toString()); toast("주소 저장됨") }
                .onFailure { toast(it.message ?: "저장 실패") }
        } }, lp())
        solanaPanel.addView(Button(this).apply { text = "신뢰 스냅샷 선택"; setOnClickListener { chooseSnapshot() } }, lp())
        advanced.addView(solanaPanel, lp())

        advanced.addView(Button(this).apply { text = "측정 기록 내보내기"; setOnClickListener { shareMeasurements() } }, lp())
        advanced.addView(Button(this).apply { text = "키 증명 인증서 체인 내보내기"; setOnClickListener { shareAttestationChain() } }, lp())
        content.addView(advanced, lp())

        val saved = getSharedPreferences("node_config_v1", MODE_PRIVATE)
        solanaRpc1.setText(saved.getString("rpc1", "")); solanaRpc2.setText(saved.getString("rpc2", ""))
        val settings = NodePreferences.bitcoin(this)
        source1.setText(settings.sources[0]); source2.setText(settings.sources[1])
        checkpointHeight.setText(settings.checkpoint.height.toString()); checkpointHash.setText(settings.checkpoint.hash)
        val ethSettings = EthereumPreferences.load(this)
        beacon1.setText(ethSettings.endpoints[0].ifBlank { "https://ethereum-beacon-api.publicnode.com" })
        beacon2.setText(ethSettings.endpoints[1].ifBlank { "https://lodestar-mainnet.chainsafe.io" })
        operator1.setText(ethSettings.operators[0].ifBlank { "publicnode" })
        operator2.setText(ethSettings.operators[1].ifBlank { "chainsafe" })
        ethereumRoot.setText(ethSettings.checkpointRoot); ethereumPeriod.setText(if (ethSettings.checkpointPeriod >= 0) ethSettings.checkpointPeriod.toString() else "")
        ethereumSlot.setText(if (ethSettings.checkpointSlot >= 0) ethSettings.checkpointSlot.toString() else "")
        val choice = NodePreferences.chain(this)
        bitcoinRadio.isChecked = choice == ChainChoice.BITCOIN
        ethereumRadio.isChecked = choice == ChainChoice.ETHEREUM
        solanaRadio.isChecked = choice == ChainChoice.SOLANA_COMPAT
        choices.setOnCheckedChangeListener { _, checkedId ->
            val selected = when (checkedId) {
                ethereumRadio.id -> ChainChoice.ETHEREUM
                solanaRadio.id -> ChainChoice.SOLANA_COMPAT
                else -> ChainChoice.BITCOIN
            }
            NodePreferences.saveChain(this, selected); updateChainPanel(selected); refresh()
        }
        setContentView(scroll)
        WindowInsetPolicy.install(scroll)
        updateChainPanel(choice)
        refresh()
    }

    override fun onResume() { super.onResume(); if (::status.isInitialized) refresh() }

    override fun onDestroy() {
        documentExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun fillBitcoinDefaults() {
        source1.setText(BitcoinDefaults.SOURCE_ONE); source2.setText(BitcoinDefaults.SOURCE_TWO)
        val anchor = CheckpointStore(this).getOrCreateDefault()
        checkpointHeight.setText(anchor.height.toString()); checkpointHash.setText(anchor.hash)
    }

    private fun saveBitcoinSettings() = runCatching {
        NodePreferences.saveBitcoin(this, source1.text.toString(), source2.text.toString(), checkpointHeight.text.toString(), checkpointHash.text.toString())
        toast("비트코인 설정을 저장했습니다")
        refresh()
    }.onFailure { toast(it.message ?: "설정 저장 실패") }

    private fun saveEthereumSettings() = runCatching {
        saveEthereumSettingsOrThrow()
        val profile = EthereumProfileFactory.create(EthereumPreferences.load(this))
        val sourceSummary = profile.sources.joinToString("\n") { "${it.identity.operatorId}: ${it.route}" }
        val checkpoint = profile.anchor.checkpoint
        val message = "체인: Ethereum Mainnet\n체크포인트 slot: ${checkpoint.position}\n확정 root: ${checkpoint.blockId}\nsync committee period: ${ethereumPeriod.text}\n\n앱 registry가 식별한 공개 출처:\n$sourceSummary\n\n출처 운영자 확인은 HTTP 통신 경로의 식별이며, 서명·Merkle 증거는 휴대폰에서 별도로 검증합니다. 입력한 체크포인트를 신뢰 시작점으로 선택하면 되돌아갈 수 없습니다. 직접 대조한 경우에만 계속하세요."
        AlertDialog.Builder(this).setTitle("신뢰 시작점 확인")
            .setMessage(message)
            .setNegativeButton("취소", null)
            .setPositiveButton("확인하고 실행 프로필 저장") { _, _ -> runCatching {
                NodeProfileStore(this).put(profile.copy(trustConfirmed = true), explicitTrustConfirmation = true)
                NodePreferences.saveChain(this, ChainChoice.ETHEREUM)
            }.onSuccess { toast("이더리움 프로필을 공통 검증 엔진에 등록했습니다"); refresh() }
                .onFailure { toast(it.message ?: "프로필 저장 실패") } }
            .show()
    }.onFailure { toast(it.message ?: "설정 또는 체크포인트 오류") }

    private fun saveEthereumSettingsOrThrow() = EthereumPreferences.save(this,
        listOf(beacon1.text.toString(), beacon2.text.toString()), listOf(operator1.text.toString(), operator2.text.toString()),
        ethereumRoot.text.toString(), ethereumPeriod.text.toString(), ethereumSlot.text.toString())

    private fun chooseMobileProfile() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE), profileRequest)
    }

    private fun showProfileConfirmation(profile: MobileNodeProfile) {
        val sources = profile.sources.joinToString("\n") { "• ${it.identity.sourceId}: ${it.route} (운영자 표시는 사용자 제공)" }
        val message = "체인: ${profile.chain.chainId}\n네트워크: ${profile.chain.networkId}\n신뢰 앵커: ${profile.anchor.anchorId}\n체크포인트: ${profile.anchor.checkpoint.position} / ${profile.anchor.checkpoint.blockId}\n\n출처:\n$sources\n\n이 파일의 체크포인트는 자동으로 신뢰되지 않습니다. 출처 주소만으로 독립 운영이 증명되지 않습니다. 위 신뢰 시작점이 맞는지 별도로 확인한 뒤 저장하세요."
        AlertDialog.Builder(this).setTitle("신뢰 시작점 직접 확인")
            .setMessage(message)
            .setNegativeButton("취소", null)
            .setPositiveButton("확인하고 저장") { _, _ -> runCatching {
                val confirmed = profile.copy(trustConfirmed = true)
                NodeProfileStore(this).put(confirmed, explicitTrustConfirmation = true)
            }.onSuccess {
                runCatching { cancelMobileWork() }
                toast("프로필 저장됨. 플러그인 지원 여부를 확인합니다."); refresh()
            }
                .onFailure { toast(it.message ?: "프로필 저장 실패") } }
            .show()
    }

    private fun chooseSnapshot() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE), fileRequest)
    }

    @Deprecated("Use Activity Result API in a later UI-only change")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode == profileRequest || requestCode == fileRequest) && resultCode == RESULT_OK) {
            val uri = runCatching { SelectedDocumentInput.requireGrantedContentUri(data) }
                .getOrElse { toast(it.message ?: "문서 선택 오류"); return }
            documentExecutor.execute {
                val parsed = runCatching {
                    val limit = if (requestCode == profileRequest) NodeProfileStore.MAX_PROFILE_IMPORT_BYTES else 1_048_576
                    val bytes = SelectedDocumentInput.readBounded(this, uri, limit)
                    if (requestCode == profileRequest) NodeProfileStore(this).parseUntrustedImport(bytes) else bytes
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    parsed.onSuccess { value ->
                        if (requestCode == profileRequest) showProfileConfirmation(value as MobileNodeProfile)
                        else showSnapshotConfirmation(value as ByteArray)
                    }.onFailure { toast(it.message ?: "문서 파일을 읽을 수 없습니다") }
                }
            }
        }
    }

    private fun showSnapshotConfirmation(bytes: ByteArray) {
        AlertDialog.Builder(this).setTitle("신뢰 스냅샷 확인")
            .setMessage("신뢰 대상과 지분 기준을 직접 검토했습니까?")
            .setNegativeButton("취소", null)
            .setPositiveButton("확인했음") { _, _ -> runCatching { NodeConfig.saveSnapshot(this, bytes, humanConfirmed = true) }
                .onSuccess { toast("스냅샷 저장됨") }.onFailure { toast(it.message ?: "스냅샷 오류") } }
            .show()
    }

    private fun updateChainPanel(choice: ChainChoice) {
        bitcoinPanel.visibility = if (choice == ChainChoice.BITCOIN) View.VISIBLE else View.GONE
        ethereumPanel.visibility = if (choice == ChainChoice.ETHEREUM) View.VISIBLE else View.GONE
        solanaPanel.visibility = if (choice == ChainChoice.SOLANA_COMPAT) View.VISIBLE else View.GONE
        chainInfo.text = "선택 체인: ${choice.label}"
    }

    private fun refresh() {
        val p = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val time = p.getLong("lastAt", 0L).takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(it)) } ?: "기록 없음"
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val count = if (p.getString("countDay", null) == today) p.getInt("count", 0) else 0
        val activeChain = NodePreferences.chain(this)
        val runtime = MobileRuntimeBindings.current(applicationContext)
        val profiles = NodeProfileStore(this)
        val selectedProfile = runCatching { profiles.selected() }.getOrNull()
        val preflight = MobileNodeController(profiles, runtime).preflight(selectedProfile?.profileId)
        val selectedAvailable = selectedProfile != null && preflight == null
        val resultProfileId = p.getString("lastResultProfileId", "").orEmpty()
        val resultProfile = resultProfileId.takeIf { it.isNotBlank() }?.let { runCatching { profiles.get(it) }.getOrNull() }
        val resultMatchesSelection = selectedProfile != null && selectedProfile.profileId == resultProfileId
        val runtimeProfileId = p.getString("mobileRuntimeProfileId", "").orEmpty()
        val runtimeMatchesSelection = selectedProfile != null && selectedProfile.profileId == runtimeProfileId
        startNodeButton.isEnabled = selectedAvailable
        stopNodeButton.isEnabled = selectedProfile != null
        chainInfo.text = when {
            selectedAvailable -> "선택된 모바일 프로필: ${selectedProfile!!.chain.chainId}/${selectedProfile!!.chain.networkId}\n정책 사전검사 통과\n실행 예약은 네트워크·배터리 상태에 따라 OS가 지연할 수 있습니다.\n화면 꺼짐 중 실행은 보장되지 않습니다."
            selectedProfile != null -> "선택된 모바일 프로필: ${selectedProfile.chain.chainId}/${selectedProfile.chain.networkId}\n시작 불가: ${preflight?.let(::readinessMessage) ?: "사전 확인 필요"}"
            else -> "시작 불가: ${preflight?.let(::readinessMessage) ?: "사용자가 확인한 모바일 프로필이 없습니다"}"
        }
        val trustCheckpoint = selectedProfile?.let {
            "${it.chain.chainId}/${it.chain.networkId} · position=${it.current.position} · root=${it.current.blockId}"
        } ?: when (activeChain) {
            ChainChoice.BITCOIN -> runCatching { CheckpointStore(this).getOrCreateDefault().let { "${it.height} ${it.hash}" } }.getOrDefault("없음")
            ChainChoice.ETHEREUM -> runCatching { EthereumCheckpointStore(this).existingOrNull()?.let { "period=${it.period} slot=${it.slot} root=${it.root}" } ?: "설정 전" }.getOrDefault("설정 전")
            ChainChoice.SOLANA_COMPAT -> "Alpenglow 체크포인트 미지원"
        }
        val confirmedHeight = p.getLong("lastConfirmedHeight", -1L).takeIf { it >= 0 }?.toString() ?: "실제 확인 기록 없음"
        val confirmedHash = p.getString("lastConfirmedHash", "기록 없음")
        val daily = MeasurementJournal(this).daily()
        status.text = listOf(
            "검증 상태   ${if (runtimeMatchesSelection) p.getString("mobileRuntimeStatus", "시작 전") else "선택 프로필 상태 없음"}",
            "판정 결과   ${if (resultMatchesSelection) p.getString("proofStatus", "기록 없음") else "현재 선택 프로필의 검증 결과 없음"} · 출처 ${if (resultMatchesSelection) p.getString("sourcePolicyStatus", "기록 없음") else "기록 미연결"}",
            "결과 체인   ${if (resultMatchesSelection) selectedProfile!!.chain.chainId else resultProfile?.chain?.chainId?.let { "$it (현재 선택 프로필과 다름)" } ?: "선택 프로필 결과 없음"}",
            "최근 확정 높이   ${if (resultMatchesSelection) confirmedHeight else "현재 선택 프로필 결과 아님"}",
            "최근 확정 해시   ${if (resultMatchesSelection) confirmedHash else "현재 선택 프로필 결과 아님"}",
            "신뢰 시작점   $trustCheckpoint",
            "마지막 실행   $time",
            "오늘 작업   전체 ${daily.runs}회 · 검증 완료 ${daily.verifiedRuns}회 · 수신 ${daily.knownBytes}바이트 · 바이트 미확인 ${daily.runsWithoutByteCount}회",
            "앱 추가 배터리 사용량   ${daily.additionalBatteryUseLabel}",
            "작업 전후 관측 잔량 변화 합   ${daily.observedBatteryLevelDeltaPercent}% (앱 소비량 아님)",
            "기기 키   ${p.getString("keyKind", "미생성")}",
            "상태 설명   ${if (runtimeMatchesSelection) p.getString("mobileReason", "실행 기록 없음") else "다른 프로필 실행 기록"}"
        ).joinToString("\n\n")
    }

    private fun readinessMessage(status: MobileNodeStatus): String = when (status.reason.substringBefore(':')) {
        "USER_CONFIRMED_PROFILE_REQUIRED" -> "사용자가 확인한 프로필을 가져오세요"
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

    private fun startMobileNode() {
        val profiles = NodeProfileStore(this)
        val selected = runCatching { profiles.selected() }.getOrNull()
        val statusPrefs = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        invalidatePreviousVerificationResult(statusPrefs)
        val decision = MobileNodeController(profiles, MobileRuntimeBindings.current(applicationContext)).start(
            selected?.profileId, MobileRuntimeReadinessProbe.current(this), ::enqueueMobileWork
        )
        statusPrefs.edit()
            .putString("mobileRuntimeStatus", decision.state.name)
            .putString("mobileReason", decision.reason)
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN")
            .putString("chain", selected?.chain?.chainId ?: "")
            .putString("mobileRuntimeProfileId", selected?.profileId ?: "")
            .putLong("lastAt", System.currentTimeMillis()).apply()
        refresh()
    }

    private fun legacyMobileWorkName(profileId: String) = "mobile-runtime-" + core.sha256(profileId).take(24)

    private fun enqueueMobileWork(profileId: String): Boolean = runCatching {
        val manager = WorkManager.getInstance(this)
        // Migrate/cancel every per-profile schedule from earlier releases. The
        // single stable name below makes the profile selection mutually exclusive.
        runCatching { NodeProfileStore(this).all().forEach { manager.cancelUniqueWork(legacyMobileWorkName(it.profileId)) } }
        manager.cancelUniqueWork(legacyMobileWorkName(profileId))
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true).build()
        val request = PeriodicWorkRequestBuilder<NodeWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(workDataOf(NodeWorker.INPUT_PROFILE_ID to profileId)).build()
        manager.enqueueUniquePeriodicWork(MOBILE_WORK_NAME, ExistingPeriodicWorkPolicy.REPLACE, request)
        true
    }.getOrDefault(false)

    private fun cancelMobileWork() {
        val manager = WorkManager.getInstance(this)
        manager.cancelUniqueWork(MOBILE_WORK_NAME)
        runCatching { NodeProfileStore(this).all().forEach { manager.cancelUniqueWork(legacyMobileWorkName(it.profileId)) } }
    }

    private fun stopMobileNode() {
        cancelMobileWork()
        getSharedPreferences("node_status_v1", MODE_PRIVATE).edit()
            .putString("mobileRuntimeStatus", "UNAVAILABLE")
            .putString("mobileReason", "USER_STOP_REQUESTED")
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN").apply()
        refresh()
    }

    private fun shareMeasurements() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "모바일1 측정 기록")
            .putExtra(Intent.EXTRA_TEXT, MeasurementJournal(this).exportText())
        startActivity(Intent.createChooser(intent, "측정 기록 내보내기"))
    }

    private fun shareAttestationChain() = runCatching {
        val info = DeviceSigner(this).keyInfo()
        val text = org.json.JSONObject().put("format", "mobile1-android-key-attestation-v1")
            .put("hardwareKind", info.hardware).put("challengeHex", info.attestationChallengeHex)
            .put("certificateChainBase64", org.json.JSONArray(info.certificateChainBase64)).toString(2)
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "모바일1 하드웨어 키 증명 체인")
            .putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(intent, "인증서 체인 내보내기"))
    }.onFailure { toast(it.message ?: "키 증명 체인 내보내기 실패") }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun roundedSurface(color: Int, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        setStroke(dp(1), Color.rgb(235, 231, 243))
    }
    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 }
}
