package org.publicphoneverifier.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

internal object PeriodicNodeWork {
    private const val NAME = "public-node-check-v1"
    fun schedule(context: Context) {
        val request = periodicRequest()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    internal fun periodicRequest(): PeriodicWorkRequest = PeriodicWorkRequestBuilder<NodeWorker>(RunPolicy.MIN_INTERVAL_MINUTES, TimeUnit.MINUTES)
        .setConstraints(safeConstraints()).build()

    fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
}

internal object NowNodeWork {
    private const val NAME = "bitcoin-one-time-check-v2"
    private const val LEGACY_CHARGE_GATED_NAME = "bitcoin-one-time-check-v1"
    fun schedule(context: Context) {
        val manager = WorkManager.getInstance(context)
        // Drop an older request that still has a charging constraint so it cannot run later as a duplicate.
        manager.cancelUniqueWork(LEGACY_CHARGE_GATED_NAME)
        manager.enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, oneTimeRequest())
    }

    internal fun oneTimeRequest(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<NodeWorker>()
        .setConstraints(safeConstraints()).build()
}

private fun safeConstraints(): Constraints = Constraints.Builder()
    // WorkManager has no Wi-Fi-only constraint. Runtime checks below still require Wi-Fi.
    .setRequiredNetworkType(NetworkType.UNMETERED)
    .setRequiresBatteryNotLow(true)
    .build()
