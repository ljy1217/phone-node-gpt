package mobile1.lab.supervisor

import com.google.gson.GsonBuilder
import mobile1.lab.ExperimentInput
import java.io.File

/** Args: fixtureRoot trials failureMode outDir */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: CombinedExperimentCli <fixtureRoot> [trials] [failureMode] [outDir]" }
    val fixtureRoot = args[0]
    val trials = args.getOrNull(1)?.toInt() ?: 1
    val failure = args.getOrNull(2) ?: "none"
    val outDir = File(args.getOrNull(3) ?: "results").apply { mkdirs() }
    val report = CombinedExperiment().compare(ExperimentInput(fixtureRoot, trials = trials, failureMode = failure))
    File(outDir, "combined-results.json").writeText(GsonBuilder().setPrettyPrinting().create().toJson(report) + "\n")
    File(outDir, "combined-results.csv").bufferedWriter().use { w ->
        w.appendLine("technique_id,checks,accepted,rejected,proof_operations,bytes_sent_mock,bytes_received_mock,cpu_time_nanos,wall_time_nanos,peak_heap_bytes,staleness_ms,outcome_digest,exact_outcome_equality,freshness_within_limit")
        val base = report.results.single { it.techniqueId == report.baselineTechniqueId }
        report.results.forEach { r ->
            w.appendLine(listOf(r.techniqueId, r.verificationChecks, r.acceptedChecks, r.rejectedChecks,
                r.proofOperations, r.bytesSent, r.bytesReceived, r.cpuTimeNanos ?: "", r.wallTimeNanos,
                r.peakHeapBytes ?: "", r.maxObservedStalenessMillis, r.outcomeDigest,
                r.outcomeDigest == base.outcomeDigest && r.acceptedChecks == base.acceptedChecks && r.rejectedChecks == base.rejectedChecks,
                r.maxObservedStalenessMillis <= report.input.maxFreshnessMillis).joinToString(","))
        }
    }
    println("exactOutcomeEquality=${report.exactOutcomeEquality}")
    println("freshnessWithinLimit=${report.freshnessWithinLimit}")
    println("liveNetwork=NOT_RUN")
    println("phoneBattery=NOT_MEASURED")
    println("json=${File(outDir, "combined-results.json").absolutePath}")
    println("csv=${File(outDir, "combined-results.csv").absolutePath}")
    check(report.exactOutcomeEquality) { "COMBINED_OUTCOME_DIVERGENCE" }
}
