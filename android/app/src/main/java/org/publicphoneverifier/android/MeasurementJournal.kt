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
        val runId: String = java.util.UUID.randomUUID().toString()
    )
    data class Row(val startedAtMillis: Long, val endedAtMillis: Long?, val batteryStartPercent: Int?,
        val batteryEndPercent: Int?, val temperatureStartTenthsC: Int?, val temperatureEndTenthsC: Int?,
        val bytesReceived: Long?, val status: String, val stopReason: String,
        val elapsedStartRealtimeMillis: Long? = null, val elapsedEndRealtimeMillis: Long? = null,
        val chargeCounterStartMicroAh: Long? = null, val chargeCounterEndMicroAh: Long? = null,
        val currentStartMicroAmps: Long? = null, val currentEndMicroAmps: Long? = null,
        val voltageStartMilliVolts: Int? = null, val voltageEndMilliVolts: Int? = null,
        val runId: String = java.util.UUID.randomUUID().toString()) {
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
            snapshot.voltageMilliVolts)
        val rows = read().map { row ->
            if (row.status == "RUNNING") row.copy(status = "UNAVAILABLE", stopReason = "PROCESS_RESTART_BEFORE_RESULT") else row
        } + Row(start.atMillis, null, start.batteryPercent, null, start.temperatureTenthsC, null,
            null, "RUNNING", "WORK_IN_PROGRESS", start.elapsedRealtimeMillis, null,
            start.chargeCounterMicroAh, null, start.currentNowMicroAmps, null,
            start.voltageMilliVolts, null, start.runId)
        write(rows)
        return start
    }

    @Synchronized fun append(context: Context, start: Start, bytes: Long?, status: String, reason: String) {
        require(bytes == null || bytes >= 0) { "MEASUREMENT_BYTES_INVALID" }
        val ending = battery(context)
        val row = Row(start.atMillis, System.currentTimeMillis(), start.batteryPercent, ending.percent,
            start.temperatureTenthsC, ending.temperatureTenthsC, bytes, status.take(80), reason.take(240),
            start.elapsedRealtimeMillis, ending.elapsedRealtimeMillis, start.chargeCounterMicroAh,
            ending.chargeCounterMicroAh, start.currentNowMicroAmps, ending.currentNowMicroAmps,
            start.voltageMilliVolts, ending.voltageMilliVolts, start.runId)
        val rows = (read().filterNot { it.runId == start.runId } + row).takeLast(MAX_ROWS)
        write(rows)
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

    private fun decode(j: JSONObject) = Row(j.getLong("startedAtMillis"), nullableLong(j, "endedAtMillis"),
        nullableInt(j, "batteryStartPercent"), nullableInt(j, "batteryEndPercent"), nullableInt(j, "temperatureStartTenthsC"),
        nullableInt(j, "temperatureEndTenthsC"), if (j.isNull("bytesReceived")) null else j.getLong("bytesReceived"),
        j.getString("status"), j.getString("stopReason"), nullableLong(j, "elapsedStartRealtimeMillis"),
        nullableLong(j, "elapsedEndRealtimeMillis"), nullableLong(j, "chargeCounterStartMicroAh"),
        nullableLong(j, "chargeCounterEndMicroAh"), nullableLong(j, "currentStartMicroAmps"),
        nullableLong(j, "currentEndMicroAmps"), nullableInt(j, "voltageStartMilliVolts"),
        nullableInt(j, "voltageEndMilliVolts"), j.optString("runId", java.util.UUID.randomUUID().toString()))

    private fun nullableInt(j: JSONObject, name: String) = if (j.isNull(name)) null else j.getInt(name)
    private fun nullableLong(j: JSONObject, name: String) = if (!j.has(name) || j.isNull(name)) null else j.getLong(name)

    private fun elapsedMillis(row: Row) = if (row.elapsedStartRealtimeMillis != null && row.elapsedEndRealtimeMillis != null)
        (row.elapsedEndRealtimeMillis - row.elapsedStartRealtimeMillis).coerceAtLeast(0) else null

    private data class BatterySnapshot(val percent: Int?, val temperatureTenthsC: Int?, val elapsedRealtimeMillis: Long?,
        val chargeCounterMicroAh: Long?, val currentNowMicroAmps: Long?, val voltageMilliVolts: Int?)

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
        return BatterySnapshot(percent, temperature, elapsed, charge, current, voltage)
    }

    companion object { const val MAX_ROWS = 1_000; const val MAX_FILE_BYTES = 1_048_576 }
}
