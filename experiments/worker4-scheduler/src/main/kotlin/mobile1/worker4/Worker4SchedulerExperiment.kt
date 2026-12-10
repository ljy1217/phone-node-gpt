package mobile1.worker4

import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import mobile1.lab.worker1.BitcoinHeaderHashExperiment
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Offline scheduler comparison. Every technique runs the existing Bitcoin proof verifier on the
 * same stored mainnet header fixture and deterministic check count, then applies the same scheduler model.
 */
class Worker4SchedulerExperiment : MobileExperiment {
    override val id = "worker4-scheduler"
    override val title = "Same-workload scheduler comparison (simulated Android deferrals)"

    override val techniques = listOf(
        Technique("per-profile-periodic", "One periodic worker per profile", baseline = true),
        Technique("fixed-window-batch", "Batch due profiles in fixed windows"),
        Technique("deadline-greedy-batch", "Greedy batch within bounded freshness slack"),
        Technique("bounded-deadline-batch", "Deadline batch with bounded batch size")
    )

    private data class Job(val index: Int, val profile: Int, val due: Long, val ready: Long, val proofBytes: Long)
    private data class Scheduled(val jobs: List<Job>, val start: Long, val finish: Long)

    override fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult {
        require(techniques.any { it.id == techniqueId }) { "TECHNIQUE_UNKNOWN:$techniqueId" }
        validateInput(input)
        require(input.failureMode in setOf("none", "tamper")) { "SCHEDULER_FAILURE_MODE_UNSUPPORTED:${input.failureMode}" }
        val jobs = makeJobs(input)
        val wallStart = System.nanoTime()
        val cpuStart = currentThreadCpuNanos()
        val heapSampler = HeapSampler().also { it.start() }
        val schedule = when (techniqueId) {
            "per-profile-periodic" -> jobs.map { Scheduled(listOf(it), it.ready, it.ready + simulatedWorkMs(it)) }
            "fixed-window-batch" -> fixedWindow(jobs, input)
            "deadline-greedy-batch" -> greedy(jobs, input)
            "bounded-deadline-batch" -> boundedDeadline(jobs, input)
            else -> error("TECHNIQUE_UNKNOWN:$techniqueId")
        }
        val workerInvocations = schedule.size.toLong()
        // Run the real mainnet proof verifier once per modeled worker invocation, for exactly the
        // checks in that invocation. Every scheduled check therefore has a real proof outcome.
        val actualVerifier = BitcoinHeaderHashExperiment()
        var accepted = 0L
        var rejected = 0L
        var proofOperations = 0L
        val outcomeByIndex = HashMap<Int, String>(jobs.size)
        val cryptoErrors = ArrayList<String>()
        schedule.forEach { invocation ->
            val crypto = actualVerifier.runTechnique(
                "existing-verifier", input.copy(trials = invocation.jobs.size, failureMode = input.failureMode)
            )
            require(crypto.verificationChecks == invocation.jobs.size.toLong()) { "CRYPTO_CHECK_COUNT_MISMATCH" }
            require(crypto.acceptedChecks + crypto.rejectedChecks == invocation.jobs.size.toLong()) { "CRYPTO_RESULT_COUNT_MISMATCH" }
            accepted += crypto.acceptedChecks
            rejected += crypto.rejectedChecks
            proofOperations = Math.addExact(proofOperations, crypto.proofOperations)
            cryptoErrors += crypto.errors
            val status = if (crypto.acceptedChecks == invocation.jobs.size.toLong()) "ACCEPTED" else "REJECTED"
            invocation.jobs.forEach { outcomeByIndex[it.index] = status }
        }
        require(outcomeByIndex.size == jobs.size) { "CRYPTO_OUTCOME_JOB_COUNT_MISMATCH" }
        val digest = sha256(jobs.sortedBy { it.index }.joinToString("|") { "${it.index}:${outcomeByIndex.getValue(it.index)}" })
        heapSampler.stop()
        val wallNanos = (System.nanoTime() - wallStart).coerceAtLeast(0)
        val cpuEnd = currentThreadCpuNanos()
        val cpuNanos = if (cpuStart != null && cpuEnd != null) (cpuEnd - cpuStart).coerceAtLeast(0) else null
        val maxStaleness = schedule.maxOfOrNull { s -> s.jobs.maxOf { (s.finish - it.due).coerceAtLeast(0) } } ?: 0L
        val errors = listOf(
            "worker_invocations=$workerInvocations",
            "crypto_verifier=BitcoinHeaderHashExperiment.existing-verifier; actual preserved mainnet header proof executed ${jobs.size} times in $workerInvocations modeled invocations",
            "crypto_proof_operations=$proofOperations; crypto accepted=$accepted; rejected=$rejected",
            "scheduler_model=simulated defer trace; no Android OS scheduling invoked",
            "network bytes are modeled evidence bytes only (${jobs.sumOf { it.proofBytes }}); no live network request was sent",
            "peak_heap_bytes is sampled JVM used heap, not process RSS"
        ) + cryptoErrors.distinct().map { "crypto_error=$it" }
        return TechniqueResult(
            techniqueId = techniqueId,
            verificationChecks = jobs.size.toLong(),
            acceptedChecks = accepted,
            rejectedChecks = rejected,
            outcomeDigest = digest,
            proofOperations = proofOperations,
            logicalRequests = jobs.size.toLong(),
            physicalAttempts = jobs.size.toLong(),
            bytesSent = jobs.size.toLong() * REQUEST_BYTES,
            bytesReceived = jobs.sumOf { it.proofBytes },
            cpuTimeNanos = cpuNanos,
            wallTimeNanos = wallNanos,
            peakHeapBytes = heapSampler.peakUsedBytes(),
            maxObservedStalenessMillis = maxStaleness,
            errors = errors
        )
    }

    override fun compare(input: ExperimentInput): ExperimentReport {
        validateInput(input)
        val results = techniques.map { runTechnique(it.id, input) }
        val base = results.single { it.techniqueId == "per-profile-periodic" }
        val same = results.all { result ->
            result.verificationChecks == base.verificationChecks &&
                result.acceptedChecks == base.acceptedChecks && result.rejectedChecks == base.rejectedChecks &&
                result.proofOperations == base.proofOperations && result.logicalRequests == base.logicalRequests &&
                result.outcomeDigest == base.outcomeDigest
        }
        val fresh = results.all { it.maxObservedStalenessMillis <= input.maxFreshnessMillis }
        return ExperimentReport(
            experimentId = id,
            title = title,
            baselineTechniqueId = base.techniqueId,
            input = input,
            results = results,
            exactOutcomeEquality = same,
            freshnessWithinLimit = fresh,
            measurementNotes = listOf(
                "fixtureRoot must point to the preserved Bitcoin mainnet header fixture; the shared Bitcoin verifier reads it for every scheduled check.",
                "All four strategies run the real preserved Bitcoin mainnet header verifier for every scheduled check, using identical fixtureRoot, check count, and failureMode.",
                "`none` verifies the stored mainnet chain proof. `tamper` alters the checkpoint and must be rejected by the actual verifier for every scheduler.",
                "All four strategies use the same profile count, due times, evidence byte sizes, failure seed, and deterministic OS defer model.",
                "Worker invocation count is reported in each result.errors as worker_invocations=N because TechniqueResult has no dedicated field.",
                "Each modeled worker invocation calls BitcoinHeaderHashExperiment's real verifier for its assigned check count. Proof operations and accepted/rejected counts are from those runs. Network bytes and deferral are modeled; no network request was sent.",
                "CPU, heap, and wall metrics are JVM measurements. No battery benefit, Android wakeup reduction, or production readiness is established.",
                "A scheduling candidate is useful only when it preserves exact outcomes/freshness and reduces worker_invocations versus baseline; counts are in each result.errors."
            )
        )
    }

    private fun validateInput(input: ExperimentInput) {
        require(input.trials.toLong() * input.profileCount <= MAX_JOBS) { "JOB_COUNT_TOO_LARGE" }
    }

    private fun makeJobs(input: ExperimentInput): List<Job> = buildList {
        repeat(input.trials) { trial ->
            repeat(input.profileCount) { profile ->
                val idx = trial * input.profileCount + profile
                val phase = input.periodMillis * profile / input.profileCount
                val due = trial * input.periodMillis + phase
                val defer = deferMillis(input.seed, trial, profile, input.maxFreshnessMillis)
                val ready = due + input.networkDelayMillis + defer
                add(Job(idx, profile, due, ready, EVIDENCE_BYTES))
            }
        }
    }

    private fun fixedWindow(jobs: List<Job>, input: ExperimentInput): List<Scheduled> {
        val width = maxOf(1L, minOf(input.periodMillis, input.maxFreshnessMillis / 2))
        return jobs.groupBy { it.ready / width }.toSortedMap().values.map { group ->
            val start = group.maxOf { it.ready }
            Scheduled(group, start, start + group.sumOf(::simulatedWorkMs))
        }
    }

    private fun greedy(jobs: List<Job>, input: ExperimentInput): List<Scheduled> {
        val slack = maxOf(0L, minOf(input.periodMillis / 3, input.maxFreshnessMillis / 4))
        val pending = jobs.sortedBy { it.ready }
        val out = ArrayList<Scheduled>()
        var i = 0
        while (i < pending.size) {
            val first = pending[i]
            val group = ArrayList<Job>()
            group += first
            i++
            while (i < pending.size && pending[i].ready - first.ready <= slack) group += pending[i++]
            val start = group.maxOf { it.ready }
            out += Scheduled(group, start, start + group.sumOf(::simulatedWorkMs))
        }
        return out
    }

    private fun boundedDeadline(jobs: List<Job>, input: ExperimentInput): List<Scheduled> {
        val slack = maxOf(1L, minOf(input.periodMillis / 2, input.maxFreshnessMillis / 3))
        val maxBatch = maxOf(1, (input.profileCount + 1) / 2)
        val sorted = jobs.sortedWith(compareBy<Job> { it.ready }.thenBy { it.due })
        val out = ArrayList<Scheduled>()
        var cursor = 0
        while (cursor < sorted.size) {
            val first = sorted[cursor]
            val group = ArrayList<Job>()
            group += first
            cursor++
            while (cursor < sorted.size && group.size < maxBatch &&
                sorted[cursor].ready - first.ready <= slack) group += sorted[cursor++]
            val start = group.maxOf { it.ready }
            out += Scheduled(group, start, start + group.sumOf(::simulatedWorkMs))
        }
        return out
    }

    private fun deferMillis(seed: Long, trial: Int, profile: Int, maxFreshness: Long): Long {
        // Stable pseudo-random defer model, capped at one third of the requested freshness interval.
        val cap = maxOf(1L, maxFreshness / 3)
        var x = seed xor (trial.toLong() * 0x9E3779B97F4A7C15UL.toLong()) xor profile.toLong()
        x = (x xor (x ushr 30)) * -4658895280553007687L
        x = (x xor (x ushr 27)) * -7723592293110705685L
        x = x xor (x ushr 31)
        return (x and Long.MAX_VALUE) % (cap + 1)
    }

    private fun simulatedWorkMs(job: Job): Long = 25L + job.profile % 5
    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private class HeapSampler {
        private val running = AtomicBoolean(false)
        private val peak = AtomicLong(0)
        private var sampler: Thread? = null
        fun start() {
            sample()
            running.set(true)
            sampler = Thread {
                while (running.get()) {
                    sample()
                    try { Thread.sleep(1) } catch (_: InterruptedException) { break }
                }
                sample()
            }.apply { name = "worker4-heap-sampler"; isDaemon = true; start() }
        }
        fun stop() {
            running.set(false)
            sampler?.interrupt()
            try { sampler?.join(100) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        fun peakUsedBytes(): Long? = peak.get().takeIf { it > 0 }
        private fun sample() = try {
            val runtime = Runtime.getRuntime()
            val used = runtime.totalMemory() - runtime.freeMemory()
            peak.accumulateAndGet(used) { before, now -> maxOf(before, now) }
        } catch (_: Throwable) { Unit }
    }
    /** Reflection keeps this source loadable on Android runtimes without java.lang.management. */
    private fun currentThreadCpuNanos(): Long? = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val beanClass = bean.javaClass
        val supported = beanClass.getMethod("isCurrentThreadCpuTimeSupported").invoke(bean) as Boolean
        if (supported) (beanClass.getMethod("getCurrentThreadCpuTime").invoke(bean) as Long).takeIf { it >= 0 } else null
    } catch (_: Throwable) { null }
    companion object {
        private const val MAX_JOBS = 1_000_000L
        private const val REQUEST_BYTES = 96L
        private const val EVIDENCE_BYTES = 65_536L
    }
}
