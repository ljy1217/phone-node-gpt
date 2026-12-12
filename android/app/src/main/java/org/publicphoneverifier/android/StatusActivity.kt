package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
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
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkInfo
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

internal fun uniqueWorkChainHasActiveItems(states: Iterable<WorkInfo.State>): Boolean =
    states.any { it in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED) }

internal fun maySettleCancellation(
    generation: String?,
    cancelState: String,
    confirmedGeneration: String?,
    workStates: Iterable<WorkInfo.State>
): Boolean = generation != null && cancelState == "CANCEL_REQUESTED" &&
    confirmedGeneration == generation && !uniqueWorkChainHasActiveItems(workStates)

/** One native settings/status screen; it exposes no signing control or WebView. */
class StatusActivity : Activity() {
    companion object {
        private const val MOBILE_WORK_NAME = SelectedNodeWork.UNIQUE_NAME
        private const val TELEMETRY_REFRESH_MILLIS = 60_000L
        private const val RUN_MEASUREMENT_REFRESH_MILLIS = MeasurementJournal.SAMPLE_INTERVAL_MS
        private const val PLAY_UPDATE_REQUEST = 446
        private val cancellationConfirmationExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "mobile1-cancel-confirmation").apply { isDaemon = true }
        }
    }
    private lateinit var status: TextView
    private lateinit var chainInfo: TextView
    private lateinit var liveChainStatus: TextView
    private lateinit var liveChainCards: LinearLayout
    private val liveChainRows = mutableMapOf<String, TextView>()
    private lateinit var deviceTelemetry: TextView
    private lateinit var liveRefreshButton: Button
    private lateinit var startNodeButton: Button
    private lateinit var stopNodeButton: Button
    private lateinit var bitcoinPanel: LinearLayout
    private lateinit var ethereumPanel: LinearLayout
    private lateinit var solanaPanel: LinearLayout
    private lateinit var source1: EditText
    private lateinit var source2: EditText
    private lateinit var checkpointHeight: EditText
    private lateinit var checkpointHash: EditText
    private lateinit var solanaCert1: EditText
    private lateinit var solanaCert2: EditText
    private lateinit var solanaRank1: EditText
    private lateinit var solanaRank2: EditText
    private lateinit var solanaCheckpointSlot: EditText
    private lateinit var solanaCheckpointBlock: EditText
    private lateinit var solanaTrustedEpoch: EditText
    private lateinit var solanaTrustedHash: EditText
    private lateinit var beacon1: EditText
    private lateinit var beacon2: EditText
    private lateinit var operator1: EditText
    private lateinit var operator2: EditText
    private lateinit var ethereumRoot: EditText
    private lateinit var ethereumPeriod: EditText
    private lateinit var ethereumSlot: EditText
    private lateinit var advancedPanel: LinearLayout
    private lateinit var appUpdateStatus: TextView
    private lateinit var appUpdateButton: Button
    private val appUpdateManager: AppUpdateManager by lazy { AppUpdateManagerFactory.create(this) }
    private var updatePromptedThisSession = false
    private var playUpdateDownloaded = false
    private var updateInstallDialogShown = false
    private var updateInstallPromptDismissedThisSession = false
    private val updateStateListener = InstallStateUpdatedListener { state ->
        if (::appUpdateStatus.isInitialized) {
            mainHandler.post {
                when (state.installStatus()) {
                    InstallStatus.PENDING -> appUpdateStatus.text = "Google Play 업데이트를 준비하고 있습니다"
                    InstallStatus.DOWNLOADING -> appUpdateStatus.text = "Google Play에서 업데이트를 내려받고 있습니다"
                    InstallStatus.DOWNLOADED -> {
                        playUpdateDownloaded = true
                        appUpdateStatus.text = "업데이트 다운로드 완료 · 설치를 진행할 수 있습니다"
                        if (::appUpdateButton.isInitialized) appUpdateButton.text = "업데이트 설치"
                        maybePromptPlayUpdateInstall()
                    }
                    InstallStatus.INSTALLING -> appUpdateStatus.text = "업데이트를 설치하고 있습니다"
                    InstallStatus.FAILED -> {
                        playUpdateDownloaded = false
                        appUpdateStatus.text = "업데이트 다운로드 실패 · Google Play에서 다시 확인해 주세요"
                    }
                    InstallStatus.CANCELED -> {
                        playUpdateDownloaded = false
                        appUpdateStatus.text = "업데이트가 취소되었습니다 · 필요할 때 다시 확인할 수 있습니다"
                        if (::appUpdateButton.isInitialized) appUpdateButton.text = "Google Play 업데이트 확인"
                    }
                }
            }
        }
    }
    private val profileRequest = 443
    private val documentExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mobile1-document-import").apply { isDaemon = true }
    }
    private val screenExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mobile1-status-state").apply { isDaemon = true }
    }
    private val liveObservationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mobile1-live-chain-observation").apply { isDaemon = true }
    }
    private val liveObservationMonitor = LiveChainHeadMonitor()
    private val liveObservationInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var liveDashboardActive = false
    private val liveRefreshRunnable = Runnable { refreshLiveChainObservations() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var runTelemetry: TextView
    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (!::deviceTelemetry.isInitialized || isFinishing || isDestroyed) return
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val battery = if (level >= 0 && scale > 0) "${(level * 100 / scale).coerceIn(0, 100)}%" else "미확인"
            val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it >= 0 }
                ?.let { "%.1f°C".format(java.util.Locale.ROOT, it / 10.0) } ?: "미지원"
            val observedAt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date())
            deviceTelemetry.text = "배터리  $battery        배터리 온도  $temperature\n기기 보고값 · 관측 $observedAt\n앱 추가 소모량은 실기기 계측 전까지 미확인입니다."
            mainHandler.postDelayed(this, TELEMETRY_REFRESH_MILLIS)
        }
    }
    private val runMeasurementRunnable = object : Runnable {
        override fun run() {
            if (!::runTelemetry.isInitialized || isFinishing || isDestroyed) return
            screenExecutor.execute {
                val summary = runCatching {
                    MeasurementJournal(applicationContext).latestRunSummary()
                }.getOrElse { "실행 중 계측 기록을 읽지 못했습니다" }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    runTelemetry.text = summary
                    mainHandler.postDelayed(this, RUN_MEASUREMENT_REFRESH_MILLIS)
                }
            }
        }
    }
    @Volatile private var workInfos: List<WorkInfo> = emptyList()
    private var observedWork: LiveData<List<WorkInfo>>? = null
    private val workObserver = Observer<List<WorkInfo>> { infos ->
        workInfos = infos.orEmpty()
        val prefs = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val run = VerificationRunState.snapshot(prefs)
        val currentWork = run.generation?.let { generation ->
            workInfos.firstOrNull { it.tags.contains(VerificationRunState.workTag(generation)) }
        }
        if (maySettleCancellation(
                run.generation, run.cancelState, cancellationConfirmedGeneration, workInfos.map { it.state }
            )) {
            // The unique chain can still contain an older generation while a
            // replacement is being cancelled. Reconcile the whole chain rather
            // than requiring a WorkInfo tagged with the current generation.
            run.generation?.let { generation ->
                VerificationRunState.completeCancellationIfNoActiveWork(prefs, generation, hasActiveWork = false)
            }
        } else if (run.generation != null && currentWork?.state == WorkInfo.State.FAILED) {
            VerificationRunState.failFromWorkManager(prefs, run.generation, "WORKMANAGER_FAILED")
        }
        refresh()
    }
    @Volatile private var startPending = false
    private var refreshSequence = 0L
    @Volatile private var cancellationConfirmedGeneration: String? = null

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
            setPadding(dp(16), dp(12), dp(16), dp(24))
            setBackgroundColor(Color.rgb(250, 248, 255))
        }
        val scroll = ScrollView(this).apply {
            addView(content)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        advancedPanel = advanced
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        brandRow.addView(TextView(this).apply {
            text = "✓"
            gravity = android.view.Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedSurface(Color.rgb(116, 50, 220), 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        })
        brandRow.addView(TextView(this).apply {
            text = "POND"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 29f)
            setTypeface(typeface, Typeface.BOLD_ITALIC)
            setTextColor(Color.rgb(85, 34, 184))
            setPadding(dp(9), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        brandRow.addView(Button(this).apply {
            text = "⚙"
            textSize = 22f
            isAllCaps = false
            setTextColor(Color.rgb(83, 49, 135))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener {
                advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                liveDashboardActive = advanced.visibility == View.VISIBLE
                mainHandler.removeCallbacks(liveRefreshRunnable)
                if (liveDashboardActive) {
                    scroll.post { scroll.smoothScrollTo(0, advanced.top) }
                    refreshLiveChainObservations()
                }
            }
        }, LinearLayout.LayoutParams(dp(52), dp(48)))
        content.addView(brandRow, lp())
        content.addView(TextView(this).apply {
            text = "휴대폰 노드 검증자"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 27f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(29, 20, 62))
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }, lp())
        content.addView(TextView(this).apply {
            text = "Mobile Node Verifier"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.rgb(112, 102, 133))
            gravity = android.view.Gravity.CENTER
        })
        content.addView(TextView(this).apply {
            text = "블록 증거를 휴대폰에서 직접 확인합니다"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(90, 79, 114))
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(4), 0, dp(10))
        })
        content.addView(TextView(this).apply {
            text = "기기 상태 · 실시간 관측"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(45, 36, 69))
        }, lp())
        deviceTelemetry = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(47, 42, 61))
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedSurface(Color.WHITE, 20)
        }
        content.addView(deviceTelemetry, lp())
        runTelemetry = TextView(this).apply {
            text = "실행 중 계측 · 아직 기록 없음"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(76, 54, 105))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedSurface(Color.WHITE, 18)
        }
        content.addView(runTelemetry, lp())
        advanced.addView(TextView(this).apply {
            text = "내부 시험 도구 · 다중 체인 팁 관측"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(35, 26, 65))
            setPadding(0, dp(14), 0, 0)
        }, lp())
        advanced.addView(TextView(this).apply {
            text = "설정 화면에서 요청할 때만 공개 팁을 조회합니다. 이 관측은 블록 증명 검증을 뜻하지 않습니다."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(107, 98, 127))
            setPadding(0, dp(2), 0, dp(4))
        })
        liveChainStatus = TextView(this).apply {
            text = "공개 API/RPC에서 받은 팁 정보입니다. 블록 증명 검증 결과와 구분해 표시합니다."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(87, 71, 116))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        advanced.addView(liveChainStatus, lp())
        liveChainCards = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf("비트코인", "이더리움", "솔라나").forEach { chain ->
            val row = TextView(this).apply {
                text = "$chain · 조회 대기"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.rgb(47, 42, 61))
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedSurface(Color.WHITE, 18)
            }
            liveChainRows[chain] = row
            liveChainCards.addView(row, lp())
        }
        advanced.addView(liveChainCards, lp())
        liveRefreshButton = Button(this).apply {
            text = "BTC · ETH · SOL 팁 새로고침"
            isAllCaps = false
            setTextColor(Color.rgb(91, 43, 173))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener { refreshLiveChainObservations() }
        }
        advanced.addView(liveRefreshButton, lp())
        content.addView(TextView(this).apply {
            text = "선택된 검증 체인"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(35, 26, 65))
            setPadding(0, dp(10), 0, 0)
        }, lp())
        chainInfo = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.rgb(63, 48, 106))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedSurface(Color.WHITE, 18)
        }
        content.addView(chainInfo, lp())
        val choices = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedSurface(Color.WHITE, 18)
        }
        val bitcoinRadio = RadioButton(this).apply {
            id = View.generateViewId(); text = "BTC"; textSize = 13f
            buttonTintList = ColorStateList.valueOf(Color.rgb(111, 54, 194))
        }
        val ethereumRadio = RadioButton(this).apply {
            id = View.generateViewId(); text = "ETH"; textSize = 13f
            buttonTintList = ColorStateList.valueOf(Color.rgb(111, 54, 194))
        }
        val solanaRadio = RadioButton(this).apply {
            id = View.generateViewId(); text = "SOL"; textSize = 13f
            buttonTintList = ColorStateList.valueOf(Color.rgb(111, 54, 194))
        }
        choices.addView(bitcoinRadio, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        choices.addView(ethereumRadio, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        choices.addView(solanaRadio, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        advanced.addView(TextView(this).apply {
            text = "내부 시험·설정 · 체인 변경"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(67, 47, 104))
            setPadding(0, dp(12), 0, 0)
        }, lp())
        advanced.addView(TextView(this).apply {
            text = "한 번에 선택한 체인 프로필 하나만 검증합니다."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(107, 98, 127))
        }, lp())
        advanced.addView(choices, lp())
        startNodeButton = Button(this).apply {
            text = "검증 시작"
            isEnabled = false
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(143, 60, 226), Color.rgb(91, 26, 191))).apply { cornerRadius = dp(20).toFloat() }
            setOnClickListener { startMobileNode() }
        }
        startNodeButton.minHeight = dp(58)
        content.addView(startNodeButton, lp())
        stopNodeButton = Button(this).apply {
            text = "검증 중지"
            isEnabled = false
            isAllCaps = false
            setTextColor(Color.rgb(83, 44, 143))
            background = roundedSurface(Color.WHITE, 18)
            setOnClickListener { stopMobileNode() }
        }
        content.addView(stopNodeButton, lp())
        content.addView(TextView(this).apply {
            text = "검증을 시작하려면 체인 프로필이 필요합니다. 기존 프로필을 가져오거나, 설정에서 체인과 신뢰 시작점을 입력해 직접 만들 수 있습니다."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(90, 79, 114))
            setPadding(dp(4), dp(6), dp(4), dp(2))
        }, lp())
        content.addView(Button(this).apply {
            text = "기존 체인 프로필 가져오기"
            isAllCaps = false
            setTextColor(Color.rgb(85, 49, 143))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener { chooseMobileProfile() }
        }, lp())
        content.addView(Button(this).apply {
            text = "체인 프로필 만들기 · 설정 열기"
            isAllCaps = false
            setTextColor(Color.rgb(85, 49, 143))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener {
                advancedPanel.visibility = View.VISIBLE
                liveDashboardActive = true
                mainHandler.removeCallbacks(liveRefreshRunnable)
                scroll.post {
                    scroll.smoothScrollTo(0, maxOf(0, advancedPanel.top + choices.top - dp(64)))
                }
                refreshLiveChainObservations()
            }
        }, lp())
        content.addView(Button(this).apply {
            text = "첫 시험: 솔라나 프로필 설정"
            isAllCaps = false
            setTextColor(Color.rgb(85, 49, 143))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener {
                advancedPanel.visibility = View.VISIBLE
                liveDashboardActive = false
                mainHandler.removeCallbacks(liveRefreshRunnable)
                solanaRadio.isChecked = true
                scroll.post {
                    scroll.smoothScrollTo(0, maxOf(0, advancedPanel.top + solanaPanel.top - dp(64)))
                }
            }
        }, lp())
        content.addView(advanced, lp())
        advanced.addView(TextView(this).apply {
            text = "체인별 공개 출처와 신뢰 시작점을 설정합니다. 입력한 값은 별도 확인을 거쳐야 하며, 출처 일치만으로 암호학적 증명이 되지 않습니다."
            textSize = 14f
            setPadding(0, dp(8), 0, dp(8))
        }, lp())

        content.addView(TextView(this).apply {
            text = "검증 실행 기록"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(35, 26, 65))
            setPadding(0, dp(12), 0, 0)
        }, lp())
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
        bitcoinPanel.addView(Button(this).apply { text = "비트코인 검증 프로필 만들기"; setOnClickListener { saveBitcoinProfile() } }, lp())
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
            text = "첫 시험은 Solana Mainnet Beta입니다. 인증서 피드 2개와 rank map 출처 2개, 직접 대조한 시작 슬롯·블록 ID·rank map SHA-256이 필요합니다. 테스트 숫자를 신뢰 시작점으로 쓰지 마세요. Alpenglow 빠른 최종화 증명만 확인합니다."
            textSize = 15f
        }, lp())
        solanaCert1 = EditText(this).apply { hint = "Alpenglow 인증서 피드 1 (HTTPS)"; inputType = 33 }
        solanaCert2 = EditText(this).apply { hint = "서로 다른 인증서 피드 2 (HTTPS)"; inputType = 33 }
        solanaRank1 = EditText(this).apply { hint = "Rank map 출처 1 (예: Pipe feed)"; inputType = 33 }
        solanaRank2 = EditText(this).apply { hint = "Rank map 출처 2 (mainnet-beta RPC 포함)"; inputType = 33 }
        solanaCheckpointSlot = EditText(this).apply { hint = "직접 대조한 시작 슬롯"; inputType = 2 }
        solanaCheckpointBlock = EditText(this).apply { hint = "시작 블록 ID (Base58)"; inputType = 1 }
        solanaTrustedEpoch = EditText(this).apply { hint = "rank map 신뢰 epoch"; inputType = 2 }
        solanaTrustedHash = EditText(this).apply { hint = "rank map commitment SHA-256 (64자리)"; inputType = 33 }
        listOf(solanaCert1, solanaCert2, solanaRank1, solanaRank2, solanaCheckpointSlot,
            solanaCheckpointBlock, solanaTrustedEpoch, solanaTrustedHash).forEach { solanaPanel.addView(it, lp()) }
        solanaPanel.addView(Button(this).apply { text = "솔라나 검증 프로필 만들기"; setOnClickListener { saveSolanaProfile() } }, lp())
        advanced.addView(solanaPanel, lp())

        advanced.addView(Button(this).apply { text = "측정 기록 내보내기"; setOnClickListener { shareMeasurements() } }, lp())
        advanced.addView(Button(this).apply { text = "키 증명 인증서 체인 내보내기"; setOnClickListener { shareAttestationChain() } }, lp())
        advanced.addView(TextView(this).apply {
            text = "앱 업데이트"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(67, 47, 104))
            setPadding(0, dp(14), 0, 0)
        }, lp())
        appUpdateStatus = TextView(this).apply {
            text = "Google Play에서 업데이트를 확인합니다."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.rgb(87, 71, 116))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedSurface(Color.WHITE, 18)
        }
        advanced.addView(appUpdateStatus, lp())
        appUpdateButton = Button(this).apply {
            text = "Google Play 업데이트 확인"
            isAllCaps = false
            setTextColor(Color.rgb(91, 43, 173))
            background = roundedSurface(Color.WHITE, 16)
            setOnClickListener {
                if (playUpdateDownloaded) {
                    completePlayUpdate()
                } else {
                    checkForPlayUpdate(manual = true)
                }
            }
        }
        advanced.addView(appUpdateButton, lp())

        val saved = getSharedPreferences("solana_profile_draft_v1", MODE_PRIVATE)
        solanaCert1.setText(saved.getString("cert1", "")); solanaCert2.setText(saved.getString("cert2", ""))
        solanaRank1.setText(saved.getString("rank1", "https://pipe.network/solana-data/alpenglow"))
        solanaRank2.setText(saved.getString("rank2", "https://api.mainnet-beta.solana.com"))
        solanaCheckpointSlot.setText(saved.getString("slot", "")); solanaCheckpointBlock.setText(saved.getString("block", ""))
        solanaTrustedEpoch.setText(saved.getString("epoch", "")); solanaTrustedHash.setText(saved.getString("hash", ""))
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
        runCatching {
            WorkManager.getInstance(applicationContext)
                .getWorkInfosForUniqueWorkLiveData(MOBILE_WORK_NAME)
        }.onSuccess { liveData ->
            observedWork = liveData
            liveData.observeForever(workObserver)
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        appUpdateManager.registerListener(updateStateListener)
        mainHandler.removeCallbacks(telemetryRunnable)
        mainHandler.post(telemetryRunnable)
        mainHandler.removeCallbacks(runMeasurementRunnable)
        mainHandler.post(runMeasurementRunnable)
        liveDashboardActive = ::advancedPanel.isInitialized && advancedPanel.visibility == View.VISIBLE
        if (liveDashboardActive) refreshLiveChainObservations()
        if (::status.isInitialized) {
            if (VerificationRunState.snapshot(getSharedPreferences("node_status_v1", MODE_PRIVATE)).cancelState == "CANCEL_REQUESTED") {
                // Retry reconciliation after Activity/process recreation. The
                // prior Activity may have died before WorkManager reported a
                // terminal WorkInfo.
                cancelMobileWork()
            }
            refresh()
        }
        if (::appUpdateStatus.isInitialized) checkForPlayUpdate(manual = false)
    }

    override fun onPause() {
        liveDashboardActive = false
        mainHandler.removeCallbacks(liveRefreshRunnable)
        mainHandler.removeCallbacks(telemetryRunnable)
        mainHandler.removeCallbacks(runMeasurementRunnable)
        appUpdateManager.unregisterListener(updateStateListener)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && playUpdateDownloaded) mainHandler.post { maybePromptPlayUpdateInstall() }
    }

    override fun onDestroy() {
        documentExecutor.shutdownNow()
        refreshSequence++
        screenExecutor.shutdown()
        liveObservationExecutor.shutdownNow()
        mainHandler.removeCallbacks(liveRefreshRunnable)
        mainHandler.removeCallbacks(runMeasurementRunnable)
        observedWork?.removeObserver(workObserver)
        observedWork = null
        super.onDestroy()
    }

    private fun refreshLiveChainObservations() {
        if (!::liveChainStatus.isInitialized || isFinishing || isDestroyed ||
            !liveObservationInFlight.compareAndSet(false, true)) return
        val readiness = runCatching { RunReadiness.current(applicationContext) }.getOrNull()
        if (readiness == null || !RunPolicy.mayRun(readiness.wifi, readiness.unmetered, !readiness.batteryNotLow)) {
            liveObservationInFlight.set(false)
            liveRefreshButton.isEnabled = true
            liveChainStatus.text = "관측 대기 · 비종량 Wi-Fi와 배터리 15% 초과 조건이 필요합니다.\n조건이 맞으면 세 체인을 다시 조회합니다."
            if (liveDashboardActive) {
                mainHandler.removeCallbacks(liveRefreshRunnable)
                mainHandler.postDelayed(liveRefreshRunnable, 30_000L)
            }
            return
        }
        liveRefreshButton.isEnabled = false
        liveChainStatus.text = "세 체인의 최신 팁을 조회 중입니다. 조회 값은 암호학적 검증과 별개입니다."
        liveObservationExecutor.execute {
            val observations = runCatching { liveObservationMonitor.observe(applicationContext) }
                .getOrElse { listOf(LiveChainHeadMonitor.Observation("체인", "관측 실패", detail = it.message)) }
            mainHandler.post {
                liveObservationInFlight.set(false)
                if (!isFinishing && !isDestroyed) {
                    observations.forEach { observation ->
                        liveChainRows[observation.chain]?.text = buildString {
                            append(observation.chain).append(" · ").append(observation.state)
                            if (observation.position != null)
                                append("\n").append(observation.positionLabel).append(": ").append(observation.position)
                            if (observation.updatedAtMillis != null)
                                append("\n관측 시각: ").append(java.text.SimpleDateFormat("HH:mm:ss", Locale.KOREA)
                                    .format(Date(observation.updatedAtMillis)))
                            if (!observation.detail.isNullOrBlank()) append("\n").append(observation.detail)
                        }
                    }
                    liveChainStatus.text = "조회 시각: ${SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())} · 공개 출처 관측이며 증명 검증과 구분됩니다."
                    liveRefreshButton.isEnabled = true
                    if (liveDashboardActive) {
                        mainHandler.removeCallbacks(liveRefreshRunnable)
                        mainHandler.postDelayed(liveRefreshRunnable, 30_000L)
                    }
                }
            }
        }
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

    private fun saveBitcoinProfile() = runCatching {
        NodePreferences.saveBitcoin(this, source1.text.toString(), source2.text.toString(), checkpointHeight.text.toString(), checkpointHash.text.toString())
        val profile = BitcoinProfileFactory.create(NodePreferences.bitcoin(this))
        val checkpoint = profile.anchor.checkpoint
        val sources = profile.sources.joinToString("\n") { "${it.identity.operatorId}: ${it.route}" }
        val message = "체인: Bitcoin Mainnet\n신뢰 체크포인트 높이: ${checkpoint.position}\n블록 해시: ${checkpoint.blockId}\n확정 깊이: 6개 블록\n한 번의 검증에서 최대 6개 헤더를 확인합니다.\n\n앱 registry가 식별한 Esplora 출처:\n$sources\n\n이 시작 체크포인트를 신뢰하려면 높이와 해시를 직접 대조해야 합니다."
        AlertDialog.Builder(this).setTitle("비트코인 신뢰 시작점 확인")
            .setMessage(message)
            .setNegativeButton("취소", null)
            .setPositiveButton("확인하고 프로필 저장") { _, _ -> runCatching {
                NodeProfileStore(this).put(profile.copy(trustConfirmed = true), explicitTrustConfirmation = true)
                NodePreferences.saveChain(this, ChainChoice.BITCOIN)
                cancelMobileWork()
            }.onSuccess { toast("비트코인 증명 검증 프로필을 공통 실행 경로에 등록했습니다"); refresh() }
                .onFailure { toast(it.message ?: "프로필 저장 실패") } }
            .show()
    }.onFailure { toast(it.message ?: "비트코인 프로필 생성 실패") }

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
                cancelMobileWork()
            }.onSuccess { toast("이더리움 프로필을 공통 검증 엔진에 등록했습니다"); refresh() }
                .onFailure { toast(it.message ?: "프로필 저장 실패") } }
            .show()
    }.onFailure { toast(it.message ?: "설정 또는 체크포인트 오류") }

    private fun saveEthereumSettingsOrThrow() = EthereumPreferences.save(this,
        listOf(beacon1.text.toString(), beacon2.text.toString()), listOf(operator1.text.toString(), operator2.text.toString()),
        ethereumRoot.text.toString(), ethereumPeriod.text.toString(), ethereumSlot.text.toString())

    private fun saveSolanaProfile() = runCatching {
        val prefs = getSharedPreferences("solana_profile_draft_v1", MODE_PRIVATE)
        prefs.edit().putString("cert1", solanaCert1.text.toString().trim())
            .putString("cert2", solanaCert2.text.toString().trim())
            .putString("rank1", solanaRank1.text.toString().trim())
            .putString("rank2", solanaRank2.text.toString().trim())
            .putString("slot", solanaCheckpointSlot.text.toString().trim())
            .putString("block", solanaCheckpointBlock.text.toString().trim())
            .putString("epoch", solanaTrustedEpoch.text.toString().trim())
            .putString("hash", solanaTrustedHash.text.toString().trim()).apply()
        val profile = SolanaProfileFactory.create(SolanaSettings(
            listOf(solanaCert1.text.toString(), solanaCert2.text.toString()),
            listOf(solanaRank1.text.toString(), solanaRank2.text.toString()),
            solanaCheckpointSlot.text.toString().trim().toLongOrNull() ?: error("SOLANA_CHECKPOINT_SLOT_INVALID"),
            solanaCheckpointBlock.text.toString(),
            solanaTrustedEpoch.text.toString().trim().toLongOrNull() ?: error("SOLANA_TRUSTED_EPOCH_INVALID"),
            solanaTrustedHash.text.toString().trim()
        ))
        val summary = "네트워크: Solana Mainnet Beta\n시작 슬롯: ${profile.current.position}\n시작 블록 ID: ${profile.current.blockId}\nrank map epoch: ${solanaTrustedEpoch.text}\nrank map SHA-256: ${solanaTrustedHash.text}\n\n인증서 피드 2개와 rank map 출처 2개를 서로 독립된 곳에서 확보했는지 확인하세요. 출처 일치만으로 정직성이 증명되지는 않습니다. 체크포인트와 rank map 해시를 별도 경로에서 직접 대조한 경우에만 저장하세요."
        AlertDialog.Builder(this).setTitle("솔라나 신뢰 시작점 확인")
            .setMessage(summary).setNegativeButton("취소", null)
            .setPositiveButton("확인하고 프로필 저장") { _, _ -> runCatching {
                NodeProfileStore(this).put(profile.copy(trustConfirmed = true), explicitTrustConfirmation = true)
                NodePreferences.saveChain(this, ChainChoice.SOLANA_COMPAT)
                cancelMobileWork()
            }.onSuccess { toast("Solana Alpenglow 프로필을 공통 검증 경로에 등록했습니다"); refresh() }
                .onFailure { toast(it.message ?: "프로필 저장 실패") } }
            .show()
    }.onFailure { toast(it.message ?: "솔라나 프로필 생성 실패") }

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

    @Deprecated("Use Activity Result API in a later UI-only change")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PLAY_UPDATE_REQUEST) {
            if (!::appUpdateStatus.isInitialized) return
            if (resultCode == RESULT_OK) {
                appUpdateStatus.text = "업데이트를 내려받고 있습니다"
            } else {
                appUpdateStatus.text = "업데이트는 보류되었습니다 · Google Play에서 언제든 다시 확인할 수 있습니다"
                if (resultCode == RESULT_CANCELED) toast("업데이트를 나중으로 미뤘습니다")
                else toast("Google Play 업데이트를 시작하지 못했습니다")
            }
            return
        }
        if (requestCode == profileRequest && resultCode == RESULT_OK) {
            val uri = runCatching { SelectedDocumentInput.requireGrantedContentUri(data) }
                .getOrElse { toast(it.message ?: "문서 선택 오류"); return }
            documentExecutor.execute {
                val parsed = runCatching {
                    val bytes = SelectedDocumentInput.readBounded(this, uri, NodeProfileStore.MAX_PROFILE_IMPORT_BYTES)
                    NodeProfileStore(this).parseUntrustedImport(bytes)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    parsed.onSuccess { value ->
                        showProfileConfirmation(value as MobileNodeProfile)
                    }.onFailure { toast(it.message ?: "문서 파일을 읽을 수 없습니다") }
                }
            }
        }
    }

    private fun updateChainPanel(choice: ChainChoice) {
        bitcoinPanel.visibility = if (choice == ChainChoice.BITCOIN) View.VISIBLE else View.GONE
        ethereumPanel.visibility = if (choice == ChainChoice.ETHEREUM) View.VISIBLE else View.GONE
        solanaPanel.visibility = if (choice == ChainChoice.SOLANA_COMPAT) View.VISIBLE else View.GONE
        chainInfo.text = "선택 체인: ${choice.label}"
    }

    private data class ScreenSnapshot(
        val startEnabled: Boolean,
        val stopEnabled: Boolean,
        val chainInfo: String,
        val statusText: String
    )

    private fun refresh() {
        if (!::status.isInitialized || isFinishing || isDestroyed) return
        val sequence = ++refreshSequence
        screenExecutor.execute {
            val snapshot = runCatching { buildScreenSnapshot() }.getOrElse { error ->
                ScreenSnapshot(false, false, "상태를 불러올 수 없습니다", "상태 확인 실패 · ${error.javaClass.simpleName}")
            }
            mainHandler.post {
                if (isFinishing || isDestroyed || sequence != refreshSequence) return@post
                startNodeButton.isEnabled = snapshot.startEnabled
                stopNodeButton.isEnabled = snapshot.stopEnabled
                chainInfo.text = snapshot.chainInfo
                status.text = snapshot.statusText
            }
        }
    }

    /** File reads, preflight, and daily journal aggregation stay off the UI thread. */
    private fun buildScreenSnapshot(): ScreenSnapshot {
        val p = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val time = p.getLong("lastAt", 0L).takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(it)) } ?: "기록 없음"
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val count = if (p.getString("countDay", null) == today) p.getInt("count", 0) else 0
        val runtime = MobileRuntimeBindings.current(applicationContext)
        val profiles = NodeProfileStore(applicationContext)
        val selectedProfile = runCatching { profiles.selected() }.getOrNull()
        val preflight = MobileNodeController(profiles, runtime).preflight(selectedProfile?.profileId)
        val selectedAvailable = selectedProfile != null && preflight == null
        val run = VerificationRunState.snapshot(p)
        val resultProfileId = p.getString("lastResultProfileId", "").orEmpty()
        val resultProfile = resultProfileId.takeIf { it.isNotBlank() && it != selectedProfile?.profileId }
            ?.let { runCatching { profiles.get(it) }.getOrNull() }
        val resultMatchesSelection = selectedProfile != null && selectedProfile.profileId == resultProfileId &&
            p.getString("mobileResultGeneration", null) == run.generation &&
            !p.getString("mobileResultExecutionId", "").isNullOrBlank() &&
            run.status in setOf("VERIFIED", "MISMATCH", "UNAVAILABLE", "FAILED")
        val runtimeMatchesSelection = selectedProfile != null && selectedProfile.profileId == run.profileId &&
            run.generation != null
        val currentWork = run.generation?.let { generation ->
            workInfos.firstOrNull { it.tags.contains(VerificationRunState.workTag(generation)) }
        }
        val workActive = currentWork?.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)
        val runActive = run.status in setOf("STARTING", "QUEUED", "OS_DEFERRED", "RUNNING")
        val startEnabled = selectedAvailable && !startPending && !workActive && !runActive && run.cancelState != "CANCEL_REQUESTED"
        // STARTING includes the asynchronous preflight window, which can outlive
        // an Activity recreation before WorkManager has created a WorkInfo.
        val stopEnabled = selectedProfile != null && (workActive || startPending || runActive || run.cancelState == "CANCEL_REQUESTED")
        val chainText = when {
            selectedAvailable -> "선택된 모바일 프로필: ${selectedProfile!!.chain.chainId}/${selectedProfile!!.chain.networkId}\n정책 사전검사 통과\n실행 예약은 네트워크·배터리 상태에 따라 OS가 지연할 수 있습니다.\n화면 꺼짐 중 실행은 보장되지 않습니다."
            selectedProfile != null -> "선택된 모바일 프로필: ${selectedProfile.chain.chainId}/${selectedProfile.chain.networkId}\n시작 불가: ${preflight?.let(::readinessMessage) ?: "사전 확인 필요"}"
            else -> "시작 불가: ${preflight?.let(::readinessMessage) ?: "사용자가 확인한 모바일 프로필이 없습니다"}"
        }
        val trustCheckpoint = selectedProfile?.let {
            "${it.chain.chainId}/${it.chain.networkId} · position=${it.current.position} · root=${it.current.blockId}"
        } ?: "사용자 확인된 모바일 프로필 없음 · 신뢰 시작점 미사용"
        val confirmedHeight = if (resultMatchesSelection) p.getLong("lastConfirmedHeight", -1L).takeIf { it >= 0 }?.toString() ?: "실제 확인 기록 없음" else "현재 실행 결과 없음"
        val confirmedHash = if (resultMatchesSelection) p.getString("lastConfirmedHash", "기록 없음") else "현재 실행 결과 없음"
        val daily = MeasurementJournal(this).daily()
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
            "판정 결과   ${if (currentResult) p.getString("proofStatus", "기록 없음") else "현재 실행 결과 없음"} · 출처 ${if (currentResult) p.getString("sourcePolicyStatus", "기록 없음") else "기록 미연결"}",
            "결과 체인   ${if (resultMatchesSelection) selectedProfile!!.chain.chainId else resultProfile?.chain?.chainId?.let { "$it (현재 선택 프로필과 다름)" } ?: "선택 프로필 결과 없음"}",
            "최근 확정 높이   $confirmedHeight",
            "최근 확정 해시   $confirmedHash",
            "신뢰 시작점   $trustCheckpoint",
            "마지막 실행   $time",
            "오늘 작업   전체 ${daily.runs}회 · 검증 완료 ${daily.verifiedRuns}회 · 수신 ${daily.knownBytes}바이트 · 바이트 미확인 ${daily.runsWithoutByteCount}회",
            "앱 추가 배터리 사용량   ${daily.additionalBatteryUseLabel}",
            "작업 전후 관측 잔량 변화 합   ${daily.observedBatteryLevelDeltaPercent}% (앱 소비량 아님)",
            "기기 키   ${p.getString("keyKind", "미생성")}",
            "상태 설명   ${if (runtimeMatchesSelection) run.reason.ifBlank { "실행 기록 없음" } else "다른 프로필 실행 기록"}"
        ).joinToString("\n\n")
        return ScreenSnapshot(startEnabled, stopEnabled, chainText, statusText)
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

    private fun checkForPlayUpdate(manual: Boolean) {
        if (!::appUpdateStatus.isInitialized || isFinishing || isDestroyed) return
        appUpdateStatus.text = "Google Play에서 업데이트 확인 중"
        appUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                if (isFinishing || isDestroyed) return@addOnSuccessListener
                when {
                    info.installStatus() == InstallStatus.DOWNLOADED -> {
                        playUpdateDownloaded = true
                        appUpdateStatus.text = "업데이트 다운로드 완료 · 설치를 진행할 수 있습니다"
                        appUpdateButton.text = "업데이트 설치"
                        maybePromptPlayUpdateInstall()
                    }
                    info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE -> {
                        playUpdateDownloaded = false
                        appUpdateButton.text = "Google Play 업데이트 확인"
                        if (!info.isUpdateTypeAllowed(AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build())) {
                            appUpdateStatus.text = "Google Play에 업데이트가 있지만 지금은 시작할 수 없습니다"
                        } else if (manual || !updatePromptedThisSession) {
                            updatePromptedThisSession = true
                            appUpdateStatus.text = "새 버전을 찾았습니다 · Google Play 업데이트를 시작합니다"
                            runCatching {
                                appUpdateManager.startUpdateFlowForResult(
                                    info,
                                    this,
                                    AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(),
                                    PLAY_UPDATE_REQUEST
                                )
                            }.onSuccess { started ->
                                if (!started) appUpdateStatus.text = "Google Play에서 업데이트를 시작하지 못했습니다"
                            }.onFailure {
                                appUpdateStatus.text = "업데이트를 시작하지 못했습니다 · Google Play에서 다시 확인해 주세요"
                            }
                        } else {
                            appUpdateStatus.text = "Google Play에 새 버전이 있습니다"
                        }
                    }
                    info.updateAvailability() == UpdateAvailability.UPDATE_NOT_AVAILABLE -> {
                        playUpdateDownloaded = false
                        appUpdateStatus.text = "최신 버전입니다"
                        appUpdateButton.text = "Google Play 업데이트 확인"
                        if (manual) toast("Google Play 기준 최신 버전입니다")
                    }
                    else -> {
                        playUpdateDownloaded = false
                        appUpdateStatus.text = "Google Play 업데이트 상태를 확인할 수 없습니다"
                        appUpdateButton.text = "Google Play 업데이트 다시 확인"
                    }
                }
            }
            .addOnFailureListener { error ->
                if (isFinishing || isDestroyed) return@addOnFailureListener
                appUpdateStatus.text = "Play 설치본에서 업데이트를 확인할 수 있습니다"
                if (manual) toast("Google Play 설치 상태를 확인해 주세요 · ${error.message ?: "확인 실패"}")
            }
    }

    private fun maybePromptPlayUpdateInstall() {
        if (!playUpdateDownloaded || updateInstallDialogShown ||
            updateInstallPromptDismissedThisSession || isFinishing || isDestroyed || !hasWindowFocus()) return
        updateInstallDialogShown = true
        AlertDialog.Builder(this)
            .setTitle("업데이트 다운로드 완료")
            .setMessage("새 버전을 설치하려면 앱을 다시 시작해야 합니다. 지금 설치할까요?")
            .setPositiveButton("지금 설치") { _, _ ->
                updateInstallDialogShown = false
                completePlayUpdate()
            }
            .setNegativeButton("나중에") { _, _ ->
                updateInstallDialogShown = false
                updateInstallPromptDismissedThisSession = true
            }
            .setOnCancelListener {
                updateInstallDialogShown = false
                updateInstallPromptDismissedThisSession = true
            }
            .show()
    }

    private fun completePlayUpdate() {
        appUpdateStatus.text = "Google Play 업데이트 설치 중"
        appUpdateManager.completeUpdate()
            .addOnSuccessListener {
                if (!isFinishing && !isDestroyed) appUpdateStatus.text = "업데이트 설치를 마쳤습니다"
            }
            .addOnFailureListener { error ->
                if (!isFinishing && !isDestroyed) {
                    appUpdateStatus.text = "업데이트를 설치하지 못했습니다 · 다시 시도해 주세요"
                    toast(error.message ?: "Google Play 업데이트 실패")
                }
            }
    }

    private fun startMobileNode() {
        if (startPending) return
        startPending = true
        val statusPrefs = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val generation = VerificationRunState.newGeneration()
        VerificationRunState.prepare(statusPrefs, generation)
        refresh()
        screenExecutor.execute {
            val context = applicationContext
            val enqueued = java.util.concurrent.atomic.AtomicBoolean(false)
            val startResult = runCatching {
                val profiles = NodeProfileStore(context)
                val selected = runCatching { profiles.selected() }.getOrNull()
                val decision = MobileNodeController(profiles, MobileRuntimeBindings.current(context)).start(
                    selected?.profileId,
                    MobileRuntimeReadinessProbe.current(context)
                ) { profileId ->
                    if (VerificationRunState.cancellationRequested(statusPrefs, generation)) false
                    else enqueueMobileWork(profileId, generation).also { enqueued.set(it) }
                }
                selected?.profileId to decision
            }.getOrElse { error ->
                null to MobileNodeStatus(MobileNodeState.UNAVAILABLE, "PREFLIGHT_FAILED:${error.javaClass.simpleName}")
            }
            if (VerificationRunState.cancellationRequested(statusPrefs, generation)) {
                if (!enqueued.get()) VerificationRunState.completeCancellation(
                    statusPrefs, generation, reason = "CANCELLED_BEFORE_WORK_QUEUED"
                ) else WorkManager.getInstance(context).cancelUniqueWork(MOBILE_WORK_NAME)
            } else {
                VerificationRunState.setPreflight(
                    statusPrefs, generation, startResult.first, startResult.second.state.name, startResult.second.reason
                )
            }
            mainHandler.post {
                if (!isFinishing && !isDestroyed &&
                    VerificationRunState.isCurrent(statusPrefs, generation)) {
                    startPending = false
                    refresh()
                }
            }
        }
    }

    private fun legacyMobileWorkName(profileId: String) = "mobile-runtime-" + core.sha256(profileId).take(24)

    private fun enqueueMobileWork(profileId: String, generation: String): Boolean = runCatching {
        val context = applicationContext
        val prefs = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val manager = WorkManager.getInstance(context)
        // Migrate/cancel every per-profile schedule from earlier releases. The
        // single stable name below makes the profile selection mutually exclusive.
        runCatching { NodeProfileStore(context).all().forEach { manager.cancelUniqueWork(legacyMobileWorkName(it.profileId)) } }
        manager.cancelUniqueWork(legacyMobileWorkName(profileId))
        val request = SelectedNodeWork.oneTimeRequest(profileId, generation)
        val accepted = VerificationRunState.enqueueIfCurrentAndNotCancelled(prefs, generation) {
            manager.enqueueUniqueWork(MOBILE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
            true
        }
        if (!accepted) return false
        if (VerificationRunState.cancellationRequested(prefs, generation)) {
            manager.cancelUniqueWork(MOBILE_WORK_NAME)
            return false
        }
        true
    }.getOrDefault(false)

    private fun cancelMobileWork() {
        val prefs = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val generation = VerificationRunState.snapshot(prefs).generation
        generation?.let { VerificationRunState.requestCancel(prefs, it) }
        val manager = runCatching { WorkManager.getInstance(applicationContext) }.getOrNull() ?: return
        val operation = runCatching { manager.cancelUniqueWork(MOBILE_WORK_NAME) }.getOrNull() ?: return
        runCatching { NodeProfileStore(applicationContext).all().forEach { manager.cancelUniqueWork(legacyMobileWorkName(it.profileId)) } }
        if (generation != null) {
            operation.result.addListener({
                runCatching {
                    val infos = manager.getWorkInfosForUniqueWork(MOBILE_WORK_NAME).get(5, TimeUnit.SECONDS)
                    workInfos = infos.orEmpty()
                    val run = VerificationRunState.snapshot(prefs)
                    if (run.generation == generation && run.cancelState == "CANCEL_REQUESTED")
                        cancellationConfirmedGeneration = generation
                    val active = uniqueWorkChainHasActiveItems(workInfos.map { it.state })
                    VerificationRunState.completeCancellationIfNoActiveWork(prefs, generation, active)
                }
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) refresh()
                }
            }, cancellationConfirmationExecutor)
        }
    }

    private fun stopMobileNode() {
        cancelMobileWork()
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
