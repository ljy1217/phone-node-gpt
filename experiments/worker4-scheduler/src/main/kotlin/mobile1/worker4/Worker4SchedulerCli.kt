package mobile1.worker4

import com.google.gson.GsonBuilder
import mobile1.lab.ExperimentInput
import java.io.File

/** Single-command offline runner. Args: fixtureRoot trials profiles periodMs freshnessMs deferMs failureMode seed outDir */
fun main(args: Array<String>) {
    val input = ExperimentInput(
        fixtureRoot = args.getOrNull(0) ?: ".",
        trials = args.getOrNull(1)?.toInt() ?: 1,
        profileCount = args.getOrNull(2)?.toInt() ?: 3,
        periodMillis = args.getOrNull(3)?.toLong() ?: 15 * 60 * 1000L,
        maxFreshnessMillis = args.getOrNull(4)?.toLong() ?: 15 * 60 * 1000L,
        networkDelayMillis = args.getOrNull(5)?.toLong() ?: 0L,
        failureMode = args.getOrNull(6) ?: "none",
        seed = args.getOrNull(7)?.toLong() ?: 17L
    )
    val out = File(args.getOrNull(8) ?: "raw-results").apply { mkdirs() }
    val report = Worker4SchedulerExperiment().compare(input)
    val gson = GsonBuilder().setPrettyPrinting().create()
    File(out, "results.json").writeText(gson.toJson(report) + "\n")
    File(out, "results.csv").bufferedWriter().use { writer ->
        writer.appendLine("technique_id,worker_invocations,verification_checks,accepted_checks,rejected_checks,proof_operations,logical_requests,physical_attempts,bytes_sent,bytes_received,cpu_time_nanos,wall_time_nanos,peak_heap_bytes,max_staleness_ms,outcome_digest,exact_outcome_equality,freshness_within_limit,candidate_pass")
        val base = report.results.single { it.techniqueId == report.baselineTechniqueId }
        report.results.forEach { result ->
            val equal = result.outcomeDigest == base.outcomeDigest && result.verificationChecks == base.verificationChecks &&
                result.acceptedChecks == base.acceptedChecks && result.rejectedChecks == base.rejectedChecks
            val fresh = result.maxObservedStalenessMillis <= input.maxFreshnessMillis
            val invocations = result.errors.firstOrNull { it.startsWith("worker_invocations=") }
                ?.substringAfter('=')?.toLongOrNull()
            val baselineInvocations = base.errors.firstOrNull { it.startsWith("worker_invocations=") }
                ?.substringAfter('=')?.toLongOrNull()
            val reducesInvocations = result.techniqueId == report.baselineTechniqueId ||
                (invocations != null && baselineInvocations != null && invocations < baselineInvocations)
            val pass = equal && fresh && reducesInvocations
            writer.appendLine(listOf(
                result.techniqueId, invocations ?: "", result.verificationChecks, result.acceptedChecks, result.rejectedChecks,
                result.proofOperations, result.logicalRequests, result.physicalAttempts, result.bytesSent,
                result.bytesReceived, result.cpuTimeNanos ?: "", result.wallTimeNanos,
                result.peakHeapBytes ?: "", result.maxObservedStalenessMillis, result.outcomeDigest,
                equal, fresh, pass
            ).joinToString(","))
        }
    }
    println("report=${File(out, "results.json").absolutePath}")
    println("csv=${File(out, "results.csv").absolutePath}")
    println("exactOutcomeEquality=${report.exactOutcomeEquality}")
    println("freshnessWithinLimit=${report.freshnessWithinLimit}")
    println("batteryBenefit=NOT_MEASURED")
}
