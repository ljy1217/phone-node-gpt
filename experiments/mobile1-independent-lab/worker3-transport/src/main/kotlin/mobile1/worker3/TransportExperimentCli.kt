package mobile1.worker3

import mobile1.lab.ExperimentInput
import java.io.File

/** JVM/Android-compatible entry point; values are deterministic simulated transport inputs. */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: worker3-transport <fixtureRoot> [trials] [failureMode] [outputDir] [networkDelayMillis] [seed]" }
    val root = args[0]
    val trials = args.getOrNull(1)?.toInt() ?: 1
    val failure = args.getOrNull(2) ?: "none"
    val outDir = File(args.getOrNull(3) ?: "build/results").apply { mkdirs() }
    val delay = args.getOrNull(4)?.toLong() ?: 0L
    val seed = args.getOrNull(5)?.toLong() ?: 1L
    val report = EthereumTransportExperiment().compare(ExperimentInput(root, trials = trials, failureMode = failure,
        networkDelayMillis = delay, seed = seed))
    val json = buildString {
        appendLine("{")
        appendLine("  \"experimentId\": \"${report.experimentId}\",")
        appendLine("  \"networkModel\": \"SIMULATED\",")
        appendLine("  \"exactOutcomeEquality\": ${report.exactOutcomeEquality},")
        appendLine("  \"freshnessWithinLimit\": ${report.freshnessWithinLimit},")
        appendLine("  \"results\": [")
        report.results.forEachIndexed { index, r ->
            val retries = (r.physicalAttempts - r.logicalRequests).coerceAtLeast(0)
            append("    {\"techniqueId\":\"${r.techniqueId}\",\"checks\":${r.verificationChecks},\"accepted\":${r.acceptedChecks},\"rejected\":${r.rejectedChecks},\"outcomeDigest\":\"${r.outcomeDigest}\",\"logicalRequests\":${r.logicalRequests},\"physicalAttempts\":${r.physicalAttempts},\"retryCount\":$retries,\"bytesSentMock\":${r.bytesSent},\"bytesReceivedMock\":${r.bytesReceived},\"cpuTimeNanos\":${r.cpuTimeNanos ?: "null"},\"wallTimeNanos\":${r.wallTimeNanos},\"peakHeapBytes\":${r.peakHeapBytes ?: "null"},\"stalenessMillis\":${r.maxObservedStalenessMillis}}")
            appendLine(if (index == report.results.lastIndex) "" else ",")
        }
        appendLine("  ],")
        appendLine("  \"notes\": [${report.measurementNotes.joinToString(",") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }}]")
        appendLine("}")
    }
    val csv = buildString {
        appendLine("technique_id,checks,accepted,rejected,outcome_digest,logical_requests,physical_attempts,retry_count,bytes_sent_mock,bytes_received_mock,cpu_time_ns,wall_time_ns,peak_heap_bytes,staleness_ms")
        report.results.forEach { r -> appendLine("${r.techniqueId},${r.verificationChecks},${r.acceptedChecks},${r.rejectedChecks},${r.outcomeDigest},${r.logicalRequests},${r.physicalAttempts},${(r.physicalAttempts - r.logicalRequests).coerceAtLeast(0)},${r.bytesSent},${r.bytesReceived},${r.cpuTimeNanos ?: ""},${r.wallTimeNanos},${r.peakHeapBytes ?: ""},${r.maxObservedStalenessMillis}") }
    }
    File(outDir, "worker3-transport-results.json").writeText(json)
    File(outDir, "worker3-transport-results.csv").writeText(csv)
    print(json)
    check(report.exactOutcomeEquality) { "TECHNIQUE_OUTCOME_DIVERGENCE" }
}
