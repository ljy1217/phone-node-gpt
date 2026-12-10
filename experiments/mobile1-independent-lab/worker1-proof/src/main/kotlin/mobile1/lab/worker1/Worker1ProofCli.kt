package mobile1.lab.worker1

import mobile1.lab.ExperimentInput
import java.io.File

/** CLI: Worker1ProofCliKt <fixtureRoot> [trials] [failureMode] [csvOutput] */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: Worker1ProofCliKt <fixtureRoot> [trials] [failureMode] [csvOutput]" }
    val root = args[0]
    val trials = args.getOrNull(1)?.toInt() ?: 3
    val failure = args.getOrNull(2) ?: "none"
    val input = ExperimentInput(root, trials = trials, failureMode = failure)
    val suite = BitcoinHeaderHashExperiment()
    val report = suite.compare(input)
    val fixtureBytes = suite.fixtureBytes(input)
    val header = "experiment_id,technique_id,baseline,trials,accepted,rejected,proof_operations,logical_requests,physical_attempts,bytes_sent,network_bytes_received,fixture_input_bytes,cpu_time_nanos,wall_time_nanos,peak_heap_bytes,outcome_digest,errors"
    val rows = report.results.map { r ->
        listOf(report.experimentId, r.techniqueId, suite.techniques.first { it.id == r.techniqueId }.baseline,
            input.trials, r.acceptedChecks, r.rejectedChecks, r.proofOperations, r.logicalRequests, r.physicalAttempts,
            r.bytesSent, r.bytesReceived, fixtureBytes, r.cpuTimeNanos ?: "", r.wallTimeNanos,
            r.peakHeapBytes ?: "", r.outcomeDigest, r.errors.joinToString(";")).joinToString(",") { csv(it.toString()) }
    }
    val csv = (listOf(header) + rows).joinToString("\n") + "\n"
    if (args.size >= 4) File(args[3]).writeText(csv, Charsets.UTF_8)
    print(csv)
    check(report.exactOutcomeEquality) { "WORKER1_OUTCOME_MISMATCH" }
    check(report.results.all { it.errors.isEmpty() }) { "WORKER1_VALID_FIXTURE_OR_MUTATION_FAILURE" }
}

private fun csv(value: String): String = "\"${value.replace("\"", "\"\"")}\""
