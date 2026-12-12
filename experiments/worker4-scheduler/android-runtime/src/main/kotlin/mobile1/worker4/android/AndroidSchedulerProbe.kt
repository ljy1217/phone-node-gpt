package mobile1.worker4.android

import android.content.Context
import android.os.BatteryManager
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.net.TrafficStats
import androidx.work.Data
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import mobile1.lab.ExperimentInput
import mobile1.lab.worker1.BitcoinHeaderHashExperiment
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * API-26+ host-app probe for measuring *actual WorkManager executions*.
 * Copy/integrate this source into an Android test host that already includes the worker1-proof
 * and api artifacts plus androidx.work:work-runtime-ktx. It deliberately never claims to read
 * physical wakeups: WorkManager invocations are observable, kernel wakeups are not.
 */
object AndroidSchedulerProbe {
    data class Job(val trial: Int, val profile: Int, val dueMs: Long, val checks: Int = 1)

    /** Enqueues one same-proof workload with the selected grouping policy. */
    fun enqueue(
        context: Context,
        runId: String = UUID.randomUUID().toString(),
        fixtureRoot: String,
        trials: Int,
        profiles: Int,
        periodMs: Long,
        freshnessMs: Long,
        strategy: String
    ): List<UUID> {
        require(trials > 0 && profiles > 0 && periodMs > 0 && freshnessMs > 0)
        val jobs = buildList {
            repeat(trials) { trial -> repeat(profiles) { profile ->
                val due = trial * periodMs + periodMs * profile / profiles
                add(Job(trial, profile, due))
            } }
        }
        val groups = group(jobs, periodMs, freshnessMs, profiles, strategy)
        val now = SystemClock.elapsedRealtime()
        val base = groups.minOfOrNull { group -> group.minOf { it.dueMs } } ?: 0L
        return groups.mapIndexed { index, group ->
            val due = group.maxOf { it.dueMs }
            val delay = (due - base).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<BitcoinProofWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(Data.Builder()
                    .putString(KEY_RUN, runId)
                    .putString(KEY_FIXTURE, fixtureRoot)
                    .putString(KEY_STRATEGY, strategy)
                    .putInt(KEY_JOBS, group.size)
                    .putInt(KEY_TRIALS, group.sumOf { it.checks })
                    .putLong(KEY_DUE, now + due - base)
                    .build())
                .addTag("mobile1-worker4-$runId-$strategy")
                .build()
            WorkManager.getInstance(context).enqueue(request)
            request.id
        }
    }

    private fun group(jobs: List<Job>, period: Long, freshness: Long, profiles: Int, strategy: String): List<List<Job>> {
        return when (strategy) {
            "per-profile-periodic" -> jobs.map(::listOf)
            "fixed-window-batch" -> {
                val width = maxOf(1L, minOf(period, freshness / 2))
                jobs.groupBy { it.dueMs / width }.toSortedMap().values.toList()
            }
            "deadline-greedy-batch" -> {
                val slack = maxOf(0L, minOf(period / 3, freshness / 4))
                val sorted = jobs.sortedBy { it.dueMs }
                val groups = ArrayList<List<Job>>()
                var cursor = 0
                while (cursor < sorted.size) {
                    val first = sorted[cursor].dueMs
                    val group = ArrayList<Job>()
                    while (cursor < sorted.size && sorted[cursor].dueMs - first <= slack) group += sorted[cursor++]
                    groups += group
                }
                groups
            }
            "bounded-deadline-batch" -> {
                val slack = maxOf(1L, minOf(period / 2, freshness / 3))
                val bound = maxOf(1, (profiles + 1) / 2)
                val sorted = jobs.sortedBy { it.dueMs }
                val groups = ArrayList<List<Job>>()
                var cursor = 0
                while (cursor < sorted.size) {
                    val first = sorted[cursor].dueMs
                    val group = ArrayList<Job>()
                    while (cursor < sorted.size && group.size < bound && sorted[cursor].dueMs - first <= slack)
                        group += sorted[cursor++]
                    groups += group
                }
                groups
            }
            else -> error("UNKNOWN_STRATEGY:$strategy")
        }
    }
}

/** Executes the preserved mainnet Bitcoin proof verifier; no checks are skipped or cached. */
class BitcoinProofWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val startElapsed = SystemClock.elapsedRealtime()
        val startCpu = Process.getElapsedCpuTime()
        val startRx = TrafficStats.getUidRxBytes(Process.myUid())
        val startTx = TrafficStats.getUidTxBytes(Process.myUid())
        val startPssKb = Debug.getPss()
        val battery = applicationContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val startChargeUah = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        return try {
            val checks = inputData.getInt(KEY_TRIALS, 0)
            require(checks > 0) { "EMPTY_PROOF_WORKLOAD" }
            val input = ExperimentInput(
                fixtureRoot = inputData.getString(KEY_FIXTURE) ?: error("FIXTURE_ROOT_MISSING"),
                trials = checks,
                profileCount = 1,
                periodMillis = 1,
                maxFreshnessMillis = 1,
                networkDelayMillis = 0,
                failureMode = "none",
                seed = 17L
            )
            val proof = BitcoinHeaderHashExperiment().runTechnique("existing-verifier", input)
            val endElapsed = SystemClock.elapsedRealtime()
            val endCpu = Process.getElapsedCpuTime()
            val endRx = TrafficStats.getUidRxBytes(Process.myUid())
            val endTx = TrafficStats.getUidTxBytes(Process.myUid())
            val endPssKb = Debug.getPss()
            val endChargeUah = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            val metrics = Data.Builder()
                .putString(KEY_RUN, inputData.getString(KEY_RUN))
                .putString(KEY_STRATEGY, inputData.getString(KEY_STRATEGY))
                .putInt("verification_checks", proof.verificationChecks.toInt())
                .putInt("accepted_checks", proof.acceptedChecks.toInt())
                .putInt("rejected_checks", proof.rejectedChecks.toInt())
                .putLong("proof_operations", proof.proofOperations)
                .putLong("elapsed_ms", endElapsed - startElapsed)
                .putLong("due_latency_ms", (endElapsed - inputData.getLong(KEY_DUE, endElapsed)).coerceAtLeast(0))
                .putLong("process_cpu_ms", endCpu - startCpu)
                .putInt("pss_delta_kb", endPssKb - startPssKb)
                .putLong("uid_rx_delta_bytes", deltaCounter(startRx, endRx))
                .putLong("uid_tx_delta_bytes", deltaCounter(startTx, endTx))
                .putInt("charge_counter_start_uah", startChargeUah)
                .putInt("charge_counter_end_uah", endChargeUah)
                .putInt("workmanager_attempt", runAttemptCount)
                .build()
            if (proof.acceptedChecks == checks.toLong() && proof.rejectedChecks == 0L) Result.success(metrics)
            else Result.failure(metrics)
        } catch (t: Throwable) {
            Result.failure(Data.Builder().putString("error", t.message ?: t.javaClass.simpleName).build())
        }
    }

    private fun deltaCounter(a: Long, b: Long): Long =
        if (a < 0 || b < 0) -1L else (b - a).coerceAtLeast(0L)
}

private const val KEY_RUN = "run_id"
private const val KEY_FIXTURE = "fixture_root"
private const val KEY_STRATEGY = "strategy"
private const val KEY_JOBS = "scheduled_jobs"
private const val KEY_TRIALS = "proof_trials"
private const val KEY_DUE = "due_elapsed_ms"
