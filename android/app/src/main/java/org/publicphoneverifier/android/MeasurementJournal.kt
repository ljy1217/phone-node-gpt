package org.publicphoneverifier.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Private, bounded device-only run measurements; these rows are not signed chain evidence. */
internal class MeasurementJournal(context: Context) {
    data class Start(
        val atMillis: Long,
        val batteryPercent: Int?,
        val temperatureTenthsC: Int?,
        val elapsedRealtimeMillis: Long? = null,
        val chargeCounterMicroAh: Long? = null,
        val currentNowMicroAmps: Long? = null,
        val voltageMilliVolts: Int? = null,
        val runId: String = java.util.UUID.randomUUID().toString(),
        val processCpuMillis: Long? = null
    )
    data class Row(val startedAtMillis: Long, val endedAtMillis: Long?, val batteryStartPercent: Int?,
        val batteryEndPercent: Int?, val temperatureStartTenthsC: Int?, val temperatureEndTenthsC: Int?,
        val bytesReceived: Long?, val status: String, val stopReason: String,
        val elapsedStartRealtimeMillis: Long? = null, val elapsedEndRealtimeMillis: Long? = null,
        val chargeCounterStartMicroAh: Long? = null, val chargeCounterEndMicroAh: Long? = null,
        val currentStartMicroAmps: Long? = null, val currentEndMicroAmps: Long? = null,
        val voltageStartMilliVolts: Int? = null, val voltageEndMilliVolts: Int? = null,
        val runId: String = java.util.UUID.randomUUID().toString(),
        val sampleCount: Int = 0,
        val lastSampleAtMillis: Long? = null,
        val minObservedBatteryPercent: Int? = null,
        val maxObservedTemperatureTenthsC: Int? = null,
        val processCpuStartMillis: Long? = null,
        val processCpuEndMillis: Long? = null,
        val peakAppPssKb: Int? = null) {
        val processCpuDeltaMillis: Long? get() = if (processCpuStartMillis != null && processCpuEndMillis != null)
            (processCpuEndMillis - processCpuStartMillis).coerceAtLeast(0) else null
        val observedChargeCounterDeltaMicroAh: Long?
            get() = if (chargeCounterStartMicroAh != null && chargeCounterEndMicroAh != null)
                chargeCounterEndMicroAh - chargeCounterStartMicroAh else null
    }
    data class Daily(
        val runs: Int,
        val knownBytes: Long,
        val runsWithoutByteCount: Int,
        val observedBatteryLevelDeltaPercent: Int,
        val verifiedRuns: Int,
        val runsWithChargeCounter: Int,
        val observedChargeCounterDeltaMicroAh: Long?
    ) {
        /** No app-attributable battery energy measurement exists yet. */
        val additionalBatteryUseLabel: String = "미측정"

        /** Kept for source compatibility; this is observed level change, never app energy use. */
        @Deprecated("Observed battery level change is not app-attributable energy use")
        val batteryDeltaPercent: Int get() = observedBatteryLevelDeltaPercent
    }

    private val file = AtomicFile(File(context.filesDir, "measurement-journal-v1.json"))

    @Synchronized fun start(context: Context): Start {
        val snapshot = battery(context)
        val start = Start(System.currentTimeMillis(), snapshot.percent, snapshot.temperatureTenthsC,
            snapshot.elapsedRealtimeMillis, snapshot.chargeCounterMicroAh, snapshot.currentNowMicroAmps,
            snapshot.voltageMilliVolts, processCpuMillis = snapshot.processCpuMillis)
        val rows = read().map { row ->
            if (row.status == "RUNNING") row.copy(status = "UNAVAILABLE", stopReason = "PROCESS_RESTART_BEFORE_RESULT") else row
        } + Row(start.atMillis, null, start.batteryPercent, null, start.temperatureTenthsC, null,
            null, "RUNNING", "WORK_IN_PROGRESS", start.elapsedRealtimeMillis, null,
            start.chargeCounterMicroAh, null, start.currentNowMicroAmps, null,
            start.voltageMilliVolts, null, start.runId, processCpuStartMillis = start.processCpuMillis)
        write(rows)
        return start
    }

    @Synchronized fun append(context: Context, start: Start, bytes: Long?, status: String, reason: String) {
        require(bytes == null || bytes >= 0) { "MEASUREMENT_BYTES_INVALID" }
        val ending = battery(context)
        val previous = read().firstOrNull { it.runId == start.runId }
        val row = Row(start.atMillis, System.currentTimeMillis(), start.batteryPercent, ending.percent,
            start.temperatureTenthsC, ending.temperatureTenthsC, bytes, status.take(80), reason.take(240),
            start.elapsedRealtimeMillis, ending.elapsedRealtimeMillis, start.chargeCounterMicroAh,
            ending.chargeCounterMicroAh, start.currentNowMicroAmps, ending.currentNowMicroAmps,
            start.voltageMilliVolts, ending.voltageMilliVolts, start.runId,
            sampleCount = previous?.sampleCount ?: 0,
            lastSampleAtMillis = previous?.lastSampleAtMillis,
            minObservedBatteryPercent = previous?.minObservedBatteryPercent,
            maxObservedTemperatureTenthsC = previous?.maxObservedTemperatureTenthsC,
            processCpuStartMillis = start.processCpuMillis, processCpuEndMillis = ending.processCpuMillis,
            peakAppPssKb = previous?.peakAppPssKb)
        val rows = (read().filterNot { it.runId == start.runId } + row).takeLast(MAX_ROWS)
        write(rows)
    }

    /** Persist one bounded in-run resource sample without treating it as a separate run. */
    @Synchronized fun sample(context: Context, start: Start, sampledAtMillis: Long = System.currentTimeMillis()): Boolean {
        val snapshot = battery(context)
        val rows = read()
        val index = rows.indexOfLast { it.runId == start.runId && it.status == "RUNNING" }
        if (index < 0) return false
        val current = rows[index]
        if (current.sampleCount >= MAX_SAMPLES_PER_RUN) return false
        if (current.lastSampleAtMillis?.let { sampledAtMillis - it < SAMPLE_INTERVAL_MS } == true) return false
        val updated = current.copy(
            sampleCount = current.sampleCount + 1,
            lastSampleAtMillis = sampledAtMillis,
            minObservedBatteryPercent = listOfNotNull(current.minObservedBatteryPercent, snapshot.percent).minOrNull(),
            maxObservedTemperatureTenthsC = listOfNotNull(current.maxObservedTemperatureTenthsC, snapshot.temperatureTenthsC).maxOrNull(),
            processCpuEndMillis = snapshot.processCpuMillis,
            peakAppPssKb = listOfNotNull(current.peakAppPssKb, snapshot.appPssKb).maxOrNull()
        )
        write(rows.toMutableList().also { it[index] = updated })
        return true
    }

    @Synchronized private fun write(rows: List<Row>) {
        val json = JSONArray().also { array -> rows.takeLast(MAX_ROWS).forEach { array.put(encode(it)) } }
        val out = file.startWrite()
        try { out.write(json.toString().toByteArray(Charsets.UTF_8)); out.fd.sync(); file.finishWrite(out) }
        catch (t: Throwable) { file.failWrite(out); throw t }
    }

    @Synchronized fun read(): List<Row> {
        if (!file.baseFile.exists()) return emptyList()
        require(file.baseFile.length() in 1..MAX_FILE_BYTES.toLong()) { "MEASUREMENT_JOURNAL_SIZE_INVALID" }
        val array = JSONArray(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        require(array.length() <= MAX_ROWS) { "MEASUREMENT_JOURNAL_TOO_LARGE" }
        return (0 until array.length()).map { decode(array.getJSONObject(it)) }
    }

    fun daily(date: String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())): Daily {
        val dayRows = read().filter { SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(it.startedAtMillis)) == date }
        return Daily(
            runs = dayRows.size,
            knownBytes = dayRows.mapNotNull { it.bytesReceived }.sum(),
            runsWithoutByteCount = dayRows.count { it.bytesReceived == null },
            observedBatteryLevelDeltaPercent = dayRows.mapNotNull { row ->
                if (row.batteryStartPercent != null && row.batteryEndPercent != null) row.batteryEndPercent - row.batteryStartPercent else null
            }.sum(),
            verifiedRuns = dayRows.count { it.status == "VERIFIED" || it.status == "확인 완료" },
            runsWithChargeCounter = dayRows.count { it.observedChargeCounterDeltaMicroAh != null },
            observedChargeCounterDeltaMicroAh = dayRows.mapNotNull { it.observedChargeCounterDeltaMicroAh }
                .takeIf { it.isNotEmpty() }?.sum()
        )
    }

    /** Human-readable latest-run resource observations for the status screen. */
    fun latestRunSummary(): String {
        val row = read().lastOrNull() ?: return "실행 중 계측 · 아직 기록 없음"
        val status = when (row.status) {
            "RUNNING" -> "실행 중"
            "VERIFIED", "확인 완료" -> "실행 종료 · 검증 완료"
            "MISMATCH" -> "실행 종료 · 증거 불일치"
            else -> "실행 종료 · ${row.status}"
        }
        val sampledAt = row.lastSampleAtMillis?.let {
            SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(it))
        } ?: "표본 대기"
        val minBattery = row.minObservedBatteryPercent?.let { "$it%" } ?: "미측정"
        val maxTemperature = row.maxObservedTemperatureTenthsC?.let {
            "%.1f°C".format(Locale.ROOT, it / 10.0)
        } ?: "미측정"
        val cpu = row.processCpuDeltaMillis?.let { "$it ms" } ?: "미측정"
        val pss = row.peakAppPssKb?.let { "$it KB" } ?: "미측정"
        return "최근 실행 계측 · $status\n" +
            "표본 ${row.sampleCount}회 · 잔량 최저 $minBattery · 배터리 최고 온도 $maxTemperature\n" +
            "프로세스 CPU $cpu · 앱 메모리 최고 $pss\n" +
            "최근 표본 $sampledAt · 앱 추가 배터리 소모량은 미측정"
    }

    fun exportText(): String = buildString {
        appendLine("모바일1 측정 기록")
        appendLine("기록 수: ${read().size}")
        val today = daily()
        appendLine("오늘 전체 작업: ${today.runs}회 · 검증 완료: ${today.verifiedRuns}회")
        appendLine("수신 바이트: ${today.knownBytes} (바이트 미확인 작업 ${today.runsWithoutByteCount}회)")
        appendLine("앱 추가 배터리 사용량: ${today.additionalBatteryUseLabel}")
        appendLine("작업 전후 관측 잔량 변화 합: ${today.observedBatteryLevelDeltaPercent}% (정수 잔량 차이의 합이며 앱 소비량 아님)")
        appendLine("작업 전후 충전량 계수기 변화 합: ${today.observedChargeCounterDeltaMicroAh?.let { "$it µAh (end-start, 앱 소비량 아님; ${today.runsWithChargeCounter}회 관측)" } ?: "미지원 또는 미확인"}")
        read().forEach { row ->
            appendLine("시작=${row.startedAtMillis} 종료=${row.endedAtMillis} 경과=${elapsedMillis(row) ?: "미확인"}ms 관측 잔량=${row.batteryStartPercent ?: "미확인"}%→${row.batteryEndPercent ?: "미확인"}% 온도=${row.temperatureStartTenthsC?.div(10.0) ?: "미확인"}→${row.temperatureEndTenthsC?.div(10.0) ?: "미확인"}°C 충전량계수기Δ=${row.observedChargeCounterDeltaMicroAh?.let { "$it µAh" } ?: "미지원/미확인"} 순간전류=${row.currentStartMicroAmps ?: "미지원/미확인"}→${row.currentEndMicroAmps ?: "미지원/미확인"}µA 전압=${row.voltageStartMilliVolts ?: "미지원/미확인"}→${row.voltageEndMilliVolts ?: "미지원/미확인"}mV 수신바이트=${row.bytesReceived ?: "미확인"} 결과=${row.status} 사유=${row.stopReason}")
            appendLine("실행 중 계측 " + row.sampleCount + "회 · 잔량 최저 " + (row.minObservedBatteryPercent?.toString() ?: "미확인") +
                "% · 최고 배터리온도 " + (row.maxObservedTemperatureTenthsC?.let { "%.1f°C".format(Locale.ROOT, it / 10.0) } ?: "미지원") +
                " · CPU " + (row.processCpuDeltaMillis?.let { "$it ms" } ?: "미지원/미확인") +
                " · 앱 메모리 최고 " + (row.peakAppPssKb?.let { "$it KB" } ?: "미지원/미확인"))
        }
    }

    private fun encode(row: Row) = JSONObject().put("startedAtMillis", row.startedAtMillis).put("endedAtMillis", row.endedAtMillis)
        .put("batteryStartPercent", row.batteryStartPercent ?: JSONObject.NULL).put("batteryEndPercent", row.batteryEndPercent ?: JSONObject.NULL)
        .put("temperatureStartTenthsC", row.temperatureStartTenthsC ?: JSONObject.NULL).put("temperatureEndTenthsC", row.temperatureEndTenthsC ?: JSONObject.NULL)
        .put("bytesReceived", row.bytesReceived ?: JSONObject.NULL).put("status", row.status).put("stopReason", row.stopReason)
        .put("runId", row.runId).put("elapsedStartRealtimeMillis", row.elapsedStartRealtimeMillis ?: JSONObject.NULL)
        .put("elapsedEndRealtimeMillis", row.elapsedEndRealtimeMillis ?: JSONObject.NULL)
        .put("chargeCounterStartMicroAh", row.chargeCounterStartMicroAh ?: JSONObject.NULL)
        .put("chargeCounterEndMicroAh", row.chargeCounterEndMicroAh ?: JSONObject.NULL)
        .put("currentStartMicroAmps", row.currentStartMicroAmps ?: JSONObject.NULL)
        .put("currentEndMicroAmps", row.currentEndMicroAmps ?: JSONObject.NULL)
        .put("voltageStartMilliVolts", row.voltageStartMilliVolts ?: JSONObject.NULL)
        .put("voltageEndMilliVolts", row.voltageEndMilliVolts ?: JSONObject.NULL)
        .put("sampleCount", row.sampleCount).put("lastSampleAtMillis", row.lastSampleAtMillis ?: JSONObject.NULL)
        .put("minObservedBatteryPercent", row.minObservedBatteryPercent ?: JSONObject.NULL)
        .put("maxObservedTemperatureTenthsC", row.maxObservedTemperatureTenthsC ?: JSONObject.NULL)
        .put("processCpuStartMillis", row.processCpuStartMillis ?: JSONObject.NULL)
        .put("processCpuEndMillis", row.processCpuEndMillis ?: JSONObject.NULL)
        .put("peakAppPssKb", row.peakAppPssKb ?: JSONObject.NULL)

    private fun decode(j: JSONObject) = Row(j.getLong("startedAtMillis"), nullableLong(j, "endedAtMillis"),
        nullableInt(j, "batteryStartPercent"), nullableInt(j, "batteryEndPercent"), nullableInt(j, "temperatureStartTenthsC"),
        nullableInt(j, "temperatureEndTenthsC"), if (j.isNull("bytesReceived")) null else j.getLong("bytesReceived"),
        j.getString("status"), j.getString("stopReason"), nullableLong(j, "elapsedStartRealtimeMillis"),
        nullableLong(j, "elapsedEndRealtimeMillis"), nullableLong(j, "chargeCounterStartMicroAh"),
        nullableLong(j, "chargeCounterEndMicroAh"), nullableLong(j, "currentStartMicroAmps"),
        nullableLong(j, "currentEndMicroAmps"), nullableInt(j, "voltageStartMilliVolts"),
        nullableInt(j, "voltageEndMilliVolts"), j.optString("runId", java.util.UUID.randomUUID().toString()),
        j.optInt("sampleCount", 0), nullableLong(j, "lastSampleAtMillis"), nullableInt(j, "minObservedBatteryPercent"),
        nullableInt(j, "maxObservedTemperatureTenthsC"), nullableLong(j, "processCpuStartMillis"),
        nullableLong(j, "processCpuEndMillis"), nullableInt(j, "peakAppPssKb"))

    private fun nullableInt(j: JSONObject, name: String) = if (j.isNull(name)) null else j.getInt(name)
    private fun nullableLong(j: JSONObject, name: String) = if (!j.has(name) || j.isNull(name)) null else j.getLong(name)

    private fun elapsedMillis(row: Row) = if (row.elapsedStartRealtimeMillis != null && row.elapsedEndRealtimeMillis != null)
        (row.elapsedEndRealtimeMillis - row.elapsedStartRealtimeMillis).coerceAtLeast(0) else null

    private data class BatterySnapshot(val percent: Int?, val temperatureTenthsC: Int?, val elapsedRealtimeMillis: Long?,
        val chargeCounterMicroAh: Long?, val currentNowMicroAmps: Long?, val voltageMilliVolts: Int?,
        val processCpuMillis: Long?, val appPssKb: Int?)

    private fun battery(context: Context): BatterySnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null
        val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it >= 0 }
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it >= 0 }
        val charge = runCatching { manager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) }
            .getOrNull()?.takeIf { it >= 0 }
        // CURRENT_NOW is instantaneous and may legitimately be negative while charging.
        val current = runCatching { manager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }
            .getOrNull()?.takeIf { it != Long.MIN_VALUE && it != -1L }
        val processCpu = runCatching { android.os.Process.getElapsedCpuTime() }.getOrNull()?.takeIf { it >= 0 }
        val appPssKb = runCatching { android.os.Debug.getPss() }.getOrNull()
            ?.takeIf { it >= 0 && it <= Int.MAX_VALUE.toLong() }?.toInt()
        return BatterySnapshot(percent, temperature, elapsed, charge, current, voltage, processCpu, appPssKb)
    }

    companion object {
        const val MAX_ROWS = 1_000
        const val MAX_FILE_BYTES = 1_048_576
        const val SAMPLE_INTERVAL_MS = 10_000L
        const val MAX_SAMPLES_PER_RUN = 300
    }
}
