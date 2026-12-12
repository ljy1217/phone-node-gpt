package mobile1.lab.app

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import java.io.File
import java.util.ServiceLoader
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class ExperimentActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var suiteSpinner: Spinner
    private lateinit var techniqueSpinner: Spinner
    private lateinit var trialsField: EditText
    private lateinit var profilesField: EditText
    private lateinit var delayField: EditText
    private lateinit var failureSpinner: Spinner
    private lateinit var output: TextView
    private lateinit var runAll: Button
    private lateinit var runSelected: Button
    private lateinit var share: Button
    private var suites: List<MobileExperiment> = emptyList()
    private var lastReport: ExperimentReport? = null
    private var lastSingleJson: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "모바일1 실험실"
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(24))
        }
        scroll.addView(root)
        setContentView(scroll)

        addTitle(root, "독립 기술 실험")
        addBody(root, "오프라인 실험실입니다. 보존된 기준 벡터로 기존 방식과 후보 기법을 같은 입력으로 비교합니다. 이 화면은 배터리 절감률이나 검증 성공을 만들어 표시하지 않습니다.")

        suiteSpinner = addSpinner(root, "실험 분야", emptyList())
        techniqueSpinner = addSpinner(root, "단일 실행 기법 (전체 비교와 별도)", emptyList())
        trialsField = addNumberField(root, "반복 횟수", "1")
        profilesField = addNumberField(root, "프로필 수", "3")
        delayField = addNumberField(root, "모의 네트워크 지연 (ms)", "0")
        failureSpinner = addSpinner(root, "모의 실패 조건", listOf("none", "timeout", "429", "503", "source-mismatch", "tamper"))

        runAll = Button(this).apply { text = "전체 비교 실행" }
        root.addView(runAll, matchWidth())
        runSelected = Button(this).apply { text = "선택 기법 1회 실행" }
        root.addView(runSelected, matchWidth())
        share = Button(this).apply { text = "결과 JSON 공유 / 내보내기"; isEnabled = false }
        root.addView(share, matchWidth())
        output = TextView(this).apply {
            text = "실험 모듈 등록 상태를 확인하는 중…"
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, dp(16), 0, dp(12))
        }
        root.addView(output, matchWidth())

        suites = runCatching { LabUiModel.registeredSuites(ServiceLoader.load(MobileExperiment::class.java, classLoader).toList()) }
            .getOrElse {
                output.text = "실험 모듈을 불러오지 못했습니다: ${it.javaClass.simpleName}: ${it.message ?: "오류"}"
                emptyList()
            }
        if (suites.isEmpty()) {
            output.text = "등록된 실험 모듈이 없습니다. ServiceLoader 등록 및 모듈 연결을 확인해야 하며, 결과는 미실시입니다."
        } else {
            suiteSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, suites.map { "${it.title} (${it.id})" })
            updateTechniques(0)
            suiteSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateTechniques(position)
            }
        }

        runAll.setOnClickListener { executeComparison() }
        runSelected.setOnClickListener { executeSelected() }
        share.setOnClickListener { shareResult() }
    }

    private fun updateTechniques(suiteIndex: Int) {
        val suite = suites.getOrNull(suiteIndex) ?: return
        techniqueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, suite.techniques.map(LabUiModel::techniqueLabel))
    }

    private fun executeComparison() {
        val suite = suites.getOrNull(suiteSpinner.selectedItemPosition) ?: return showError("실험 분야를 찾을 수 없습니다.")
        val input = readInput() ?: return
        setRunning(true, "비교를 실행 중입니다… 앱을 화면에 둔 채 완료될 때까지 기다리세요.")
        executor.execute {
            val result = runCatching { suite.compare(input) }
            runOnUiThread {
                setRunning(false, "")
                result.onSuccess { report ->
                    lastReport = report
                    lastSingleJson = null
                    share.isEnabled = true
                    output.text = LabUiModel.reportTable(report, suite)
                }.onFailure { showError("실험이 완료되지 않았습니다: ${it.javaClass.simpleName}: ${it.message ?: "오류"}") }
            }
        }
    }

    private fun executeSelected() {
        val suite = suites.getOrNull(suiteSpinner.selectedItemPosition) ?: return showError("실험 분야를 찾을 수 없습니다.")
        val technique = suite.techniques.getOrNull(techniqueSpinner.selectedItemPosition) ?: return showError("기법을 선택할 수 없습니다.")
        val input = readInput() ?: return
        setRunning(true, "선택 기법을 실행 중입니다…")
        executor.execute {
            val result = runCatching { suite.runTechnique(technique.id, input) }
            runOnUiThread {
                setRunning(false, "")
                result.onSuccess { measured ->
                    lastReport = null
                    lastSingleJson = singleResultJson(suite, technique, input, measured)
                    share.isEnabled = true
                    output.text = "${suite.title} · ${suite.id}\n단일 실행 결과 — 다른 기법과 정확성 동등성을 판정하지 않았습니다.\n\n${LabUiModel.techniqueLabel(technique)}\n${LabUiModel.resultText(measured)}"
                }.onFailure { showError("실험이 완료되지 않았습니다: ${it.javaClass.simpleName}: ${it.message ?: "오류"}") }
            }
        }
    }

    private fun readInput(): ExperimentInput? = runCatching {
        val trials = trialsField.text.toString().trim().toInt()
        require(trials in 1..10_000) { "반복 횟수는 1–10,000 범위여야 합니다." }
        val profiles = profilesField.text.toString().trim().toInt()
        require(profiles in 1..64) { "프로필 수는 1–64 범위여야 합니다." }
        val delay = delayField.text.toString().trim().toLong()
        require(delay in 0..300_000) { "모의 지연은 0–300,000 ms 범위여야 합니다." }
        ExperimentInput(
            fixtureRoot = fixtureDirectory().absolutePath,
            trials = trials,
            profileCount = profiles,
            networkDelayMillis = delay,
            failureMode = failureSpinner.selectedItem.toString()
        )
    }.getOrElse { showError("입력값이 잘못되었습니다: ${it.message ?: "범위를 확인하세요"}"); null }

    private fun fixtureDirectory(): File {
        val destination = File(filesDir, "experiment-fixtures-v1")
        val marker = File(destination, ".copied-from-app-assets-v2")
        if (marker.exists()) return destination
        destination.deleteRecursively()
        destination.mkdirs()
        copyAssetTree("fixtures", File(destination, "test-vectors"))
        marker.writeText("fixture set bundled with this experiment app; layout is test-vectors/*\n")
        return destination
    }

    private fun copyAssetTree(assetPath: String, destination: File) {
        val entries = assets.list(assetPath).orEmpty()
        if (entries.isEmpty()) {
            destination.parentFile?.mkdirs()
            assets.open(assetPath).use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
        } else {
            destination.mkdirs()
            entries.forEach { name -> copyAssetTree("$assetPath/$name", File(destination, name)) }
        }
    }

    private fun shareResult() {
        val json = lastReport?.let(ExperimentJson::encode) ?: lastSingleJson ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_TEXT, json)
            putExtra(Intent.EXTRA_SUBJECT, "모바일1 독립 실험 결과")
        }
        startActivity(Intent.createChooser(send, "결과 JSON 공유"))
    }

    private fun singleResultJson(suite: MobileExperiment, technique: Technique, input: ExperimentInput, r: mobile1.lab.TechniqueResult): String =
        JSONObject().apply {
            put("experimentId", suite.id)
            put("title", suite.title)
            put("singleTechnique", technique.id)
            put("input", JSONObject().apply {
                put("fixtureRoot", input.fixtureRoot)
                put("trials", input.trials)
                put("profileCount", input.profileCount)
                put("periodMillis", input.periodMillis)
                put("maxFreshnessMillis", input.maxFreshnessMillis)
                put("networkDelayMillis", input.networkDelayMillis)
                put("failureMode", input.failureMode)
                put("seed", input.seed)
            })
            put("result", JSONObject().apply {
                put("verificationChecks", r.verificationChecks)
                put("acceptedChecks", r.acceptedChecks)
                put("rejectedChecks", r.rejectedChecks)
                put("outcomeDigest", r.outcomeDigest)
                put("proofOperations", r.proofOperations)
                put("logicalRequests", r.logicalRequests)
                put("physicalAttempts", r.physicalAttempts)
                put("bytesSent", r.bytesSent)
                put("bytesReceived", r.bytesReceived)
                put("cpuTimeNanos", r.cpuTimeNanos ?: JSONObject.NULL)
                put("wallTimeNanos", r.wallTimeNanos)
                put("peakHeapBytes", r.peakHeapBytes ?: JSONObject.NULL)
                put("maxObservedStalenessMillis", r.maxObservedStalenessMillis)
                put("errors", JSONArray(r.errors))
            })
        }.toString(2)

    private fun setRunning(running: Boolean, message: String) {
        runAll.isEnabled = !running
        runSelected.isEnabled = !running
        suiteSpinner.isEnabled = !running
        output.text = message
    }

    private fun showError(message: String) { output.text = message }

    private fun addTitle(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply { this.text = text; textSize = 24f; setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(8)) }, matchWidth())
    }

    private fun addBody(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply { this.text = text; textSize = 14f; setPadding(0, 0, 0, dp(12)) }, matchWidth())
    }

    private fun addSpinner(parent: LinearLayout, label: String, values: List<String>): Spinner {
        parent.addView(TextView(this).apply { text = label; textSize = 14f; setPadding(0, dp(8), 0, 0) }, matchWidth())
        return Spinner(this).also { spinner ->
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values)
            parent.addView(spinner, matchWidth())
        }
    }

    private fun addNumberField(parent: LinearLayout, label: String, initial: String): EditText {
        parent.addView(TextView(this).apply { text = label; textSize = 14f; setPadding(0, dp(8), 0, 0) }, matchWidth())
        return EditText(this).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(initial)
            gravity = Gravity.START
            parent.addView(this, matchWidth())
        }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
