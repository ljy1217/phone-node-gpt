package org.publicphoneverifier.android

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class MeasurementJournalTest {
    private fun clean(context: Context): File = File(context.filesDir, "measurement-journal-v1.json").also {
        it.delete()
        File(context.filesDir, "measurement-journal-v1.json.bak").delete()
    }

    @Test fun importsOlderRowsAndReportsRawTelemetryWithoutCallingItAppEnergy() {
        val context: Context = org.robolectric.RuntimeEnvironment.getApplication()
        val file = clean(context)
        val now = System.currentTimeMillis()
        try {
            file.writeText("""[
              {"startedAtMillis":$now,"endedAtMillis":${now + 250},"batteryStartPercent":80,"batteryEndPercent":79,"temperatureStartTenthsC":321,"temperatureEndTenthsC":322,"bytesReceived":32,"status":"VERIFIED","stopReason":"complete","elapsedStartRealtimeMillis":1000,"elapsedEndRealtimeMillis":1250,"chargeCounterStartMicroAh":1000000,"chargeCounterEndMicroAh":999950,"currentStartMicroAmps":120000,"currentEndMicroAmps":150000,"voltageStartMilliVolts":4100,"voltageEndMilliVolts":4050},
              {"startedAtMillis":$now,"endedAtMillis":${now + 500},"batteryStartPercent":79,"batteryEndPercent":79,"temperatureStartTenthsC":322,"temperatureEndTenthsC":323,"bytesReceived":24,"status":"UNAVAILABLE","stopReason":"network_error","elapsedStartRealtimeMillis":1250,"elapsedEndRealtimeMillis":1500,"chargeCounterStartMicroAh":999950,"chargeCounterEndMicroAh":999925,"currentStartMicroAmps":150000,"currentEndMicroAmps":140000,"voltageStartMilliVolts":4050,"voltageEndMilliVolts":4040},
              {"startedAtMillis":$now,"endedAtMillis":${now + 1},"batteryStartPercent":80,"batteryEndPercent":80,"temperatureStartTenthsC":321,"temperatureEndTenthsC":321,"bytesReceived":null,"status":"UNAVAILABLE","stopReason":"legacy"}
            ]""")
            val journal = MeasurementJournal(context)
            val rows = journal.read()
            assertEquals(250L, rows[0].elapsedEndRealtimeMillis!! - rows[0].elapsedStartRealtimeMillis!!)
            assertEquals(-50L, rows[0].observedChargeCounterDeltaMicroAh)
            assertEquals(-25L, rows[1].observedChargeCounterDeltaMicroAh)
            val daily = journal.daily()
            val measuredDeltas = rows.mapNotNull { it.observedChargeCounterDeltaMicroAh }
            assertEquals(-75L, daily.observedChargeCounterDeltaMicroAh)
            assertEquals(measuredDeltas.sum(), daily.observedChargeCounterDeltaMicroAh)
            assertEquals(measuredDeltas.size, daily.runsWithChargeCounter)
            assertEquals(2, daily.runsWithChargeCounter)
            assertEquals("미측정", journal.daily().additionalBatteryUseLabel)
            assertTrue(journal.exportText().contains("앱 소비량 아님"))
            assertTrue(journal.exportText().contains("미지원/미확인"))
        } finally { clean(context) }
    }

    @Test fun persistsRunningMarkerAndRecoversAbandonedWorkOnNextRun() {
        val context: Context = org.robolectric.RuntimeEnvironment.getApplication()
        clean(context)
        try {
            val journal = MeasurementJournal(context)
            val abandoned = journal.start(context)
            assertEquals("RUNNING", journal.read().single().status)
            assertEquals(abandoned.runId, journal.read().single().runId)

            val current = journal.start(context)
            val interim = journal.read()
            assertEquals("UNAVAILABLE", interim.first().status)
            assertEquals("PROCESS_RESTART_BEFORE_RESULT", interim.first().stopReason)
            assertEquals("RUNNING", interim.last().status)

            journal.append(context, current, 12L, "VERIFIED", "complete")
            val rows = journal.read()
            assertEquals(2, rows.size)
            assertEquals("UNAVAILABLE", rows.first().status)
            assertEquals("VERIFIED", rows.last().status)
            assertEquals(current.runId, rows.last().runId)
            assertNotNull(rows.last().elapsedStartRealtimeMillis)
            assertNotNull(rows.last().elapsedEndRealtimeMillis)
        } finally { clean(context) }
    }

    @Test fun samplesActiveRunInPlaceAndStopsSamplingAfterFinalization() {
        val context: Context = org.robolectric.RuntimeEnvironment.getApplication()
        clean(context)
        try {
            val journal = MeasurementJournal(context)
            val start = journal.start(context)
            val first = start.atMillis + MeasurementJournal.SAMPLE_INTERVAL_MS
            assertTrue(journal.sample(context, start, first))
            assertFalse(journal.sample(context, start, first + 1_000))
            assertTrue(journal.sample(context, start, first + MeasurementJournal.SAMPLE_INTERVAL_MS))
            val running = journal.read().single()
            assertEquals("RUNNING", running.status)
            assertEquals(2, running.sampleCount)
            assertEquals(first + MeasurementJournal.SAMPLE_INTERVAL_MS, running.lastSampleAtMillis)
            val summary = journal.latestRunSummary()
            assertTrue(summary.contains("최근 실행 계측 · 실행 중"))
            assertTrue(summary.contains("표본 2회"))
            assertTrue(summary.contains("앱 추가 배터리 소모량은 미측정"))

            journal.append(context, start, 12L, "VERIFIED", "complete")
            val finished = journal.read().single()
            assertEquals(1, journal.daily().runs)
            assertEquals(2, finished.sampleCount)
            assertFalse(journal.sample(context, start, first + 2 * MeasurementJournal.SAMPLE_INTERVAL_MS))
            assertTrue(journal.latestRunSummary().contains("실행 종료 · 검증 완료"))
            assertTrue(journal.exportText().contains("실행 중 계측 2회"))
        } finally { clean(context) }
    }
}
