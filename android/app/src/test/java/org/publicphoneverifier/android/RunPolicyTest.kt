package org.publicphoneverifier.android

import androidx.work.NetworkType
import android.content.Intent
import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class RunPolicyTest {
    @Test fun batteryPowerRequiresAPlugAndChargingOrFullState() {
        assertTrue(BatteryPowerState.isCharging(Intent().putExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING
        ).putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)))
        assertTrue(BatteryPowerState.isCharging(Intent().putExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_FULL
        ).putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)))
        assertFalse(BatteryPowerState.isCharging(Intent().putExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_FULL
        ).putExtra(BatteryManager.EXTRA_PLUGGED, 0)))
        assertFalse(BatteryPowerState.isCharging(null))
    }

    @Test fun runsRequireChargingUnmeteredWifiAndSafeBattery() {
        assertTrue(RunPolicy.mayRun(charging = true, wifi = true, unmetered = true, batteryLow = false))
        assertFalse(RunPolicy.mayRun(charging = false, wifi = true, unmetered = true, batteryLow = false))
        assertFalse(RunPolicy.mayRun(charging = true, wifi = false, unmetered = true, batteryLow = false))
        assertFalse(RunPolicy.mayRun(charging = true, wifi = true, unmetered = false, batteryLow = false))
        assertFalse(RunPolicy.mayRun(charging = true, wifi = true, unmetered = true, batteryLow = true))
    }

    @Test fun temperatureAndDeadlineGuardsStayStrict() {
        assertFalse(RunPolicy.mustStop(399))
        assertTrue(RunPolicy.mustStop(400))
        assertTrue(RunPolicy.mustStop(null))
        assertFalse(RunPolicy.timeLimitReached(1_000, 300_999))
        assertTrue(RunPolicy.timeLimitReached(1_000, 301_000))
    }

    @Test fun selectedProfileStartCreatesOneBoundedNonRecurringRequest() {
        val request = SelectedNodeWork.oneTimeRequest("profile-1", "generation-1")
        val constraints = request.workSpec.constraints
        assertEquals(0L, request.workSpec.intervalDuration)
        assertTrue(constraints.requiresCharging())
        assertTrue(constraints.requiresBatteryNotLow())
        assertEquals(NetworkType.UNMETERED, constraints.requiredNetworkType)
        assertEquals("profile-1", request.workSpec.input.getString(NodeWorker.INPUT_PROFILE_ID))
        assertEquals("generation-1", request.workSpec.input.getString(VerificationRunState.INPUT_GENERATION))
        assertTrue(request.tags.contains(VerificationRunState.workTag("generation-1")))
        val followUp = SelectedNodeWork.oneTimeRequest("profile-1", "generation-1", RunPolicy.MIN_INTERVAL_MINUTES)
        assertEquals(TimeUnit.MINUTES.toMillis(RunPolicy.MIN_INTERVAL_MINUTES), followUp.workSpec.initialDelay)
    }

    @Test fun manualGateRequiresChargerAndRejectsUnsafeNetworkOrBattery() {
        var enqueues = 0
        listOf(
            WifiReadiness(charging = false, wifi = false, unmetered = true, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = false, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = false)
        ).forEach { readiness ->
            assertEquals(ManualCheckGate.WAIT_MESSAGE, ManualCheckGate.request(readiness) { enqueues++ })
        }
        val result = ManualCheckGate.request(
            WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = true)
        ) { enqueues++ }
        assertEquals("확인 작업을 예약했습니다", result)
        assertEquals(1, enqueues)
    }
}
