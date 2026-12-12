package mobile1.lab.supervisor

import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import mobile1.lab.worker1.BitcoinHeaderHashExperiment
import mobile1.worker3.EthereumTransportExperiment
import java.security.MessageDigest

/** Supervisor experiment joining a real Bitcoin proof workload with the Ethereum wire model. */
class CombinedExperiment : MobileExperiment {
    override val id = "supervisor-combined"
    override val title = "Bitcoin proof hash reuse + Ethereum evidence transport combination"
    override val techniques = listOf(
        Technique("existing+plain", "Existing Bitcoin verifier + plain sequential transport", true),
        Technique("buffer-reuse+gzip-sequential", "Reusable Bitcoin digest buffer + gzip sequential transport"),
        Technique("buffer-reuse+parallel-transport", "Reusable Bitcoin digest buffer + bounded two-source transport"),
        Technique("parallel-proof+gzip", "Bounded Bitcoin hash workers + gzip sequential transport")
    )

    private val bitcoin = BitcoinHeaderHashExperiment()
    private val ethereumTransport = EthereumTransportExperiment()

    override fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult {
        val parts = mapping(techniqueId)
        val bitcoinFailure = if (input.failureMode == "tamper") "tamper" else "none"
        val proof = bitcoin.runTechnique(parts.first, input.copy(failureMode = bitcoinFailure))
        val transport = ethereumTransport.runTechnique(parts.second, input)
        val combinedDigest = sha256("${proof.outcomeDigest}|${transport.outcomeDigest}".toByteArray())
        val proofCpu = proof.cpuTimeNanos
        val transportCpu = transport.cpuTimeNanos
        val cpu = if (proofCpu != null && transportCpu != null) Math.addExact(proofCpu, transportCpu) else null
        return TechniqueResult(
            techniqueId = techniqueId,
            verificationChecks = Math.addExact(proof.verificationChecks, transport.verificationChecks),
            acceptedChecks = Math.addExact(proof.acceptedChecks, transport.acceptedChecks),
            rejectedChecks = Math.addExact(proof.rejectedChecks, transport.rejectedChecks),
            outcomeDigest = combinedDigest,
            proofOperations = Math.addExact(proof.proofOperations, transport.proofOperations),
            logicalRequests = transport.logicalRequests,
            physicalAttempts = transport.physicalAttempts,
            bytesSent = transport.bytesSent,
            bytesReceived = transport.bytesReceived,
            cpuTimeNanos = cpu,
            wallTimeNanos = Math.addExact(proof.wallTimeNanos, transport.wallTimeNanos),
            peakHeapBytes = listOfNotNull(proof.peakHeapBytes, transport.peakHeapBytes).maxOrNull(),
            maxObservedStalenessMillis = transport.maxObservedStalenessMillis,
            errors = listOf(
                "bitcoin_fixture_result=${proof.acceptedChecks}/${proof.verificationChecks} accepted; proof_operations=${proof.proofOperations}",
                "transport_fixture_result=${transport.acceptedChecks}/${transport.verificationChecks} accepted; mock_received_bytes=${transport.bytesReceived}",
                "combination=executed both suites sequentially over their preserved, distinct fixtures; this is not production integration"
            ) + proof.errors + transport.errors
        )
    }

    override fun compare(input: ExperimentInput): ExperimentReport {
        require(input.failureMode in setOf("none", "timeout", "429", "503", "source-mismatch", "tamper"))
        val results = techniques.map { runTechnique(it.id, input) }
        val base = results.single { it.techniqueId == "existing+plain" }
        val equal = results.all {
            it.verificationChecks == base.verificationChecks && it.acceptedChecks == base.acceptedChecks &&
                it.rejectedChecks == base.rejectedChecks && it.outcomeDigest == base.outcomeDigest
        }
        val fresh = results.all { it.maxObservedStalenessMillis <= input.maxFreshnessMillis }
        return ExperimentReport(
            experimentId = id,
            title = title,
            baselineTechniqueId = base.techniqueId,
            input = input,
            results = results,
            exactOutcomeEquality = equal,
            freshnessWithinLimit = fresh,
            measurementNotes = listOf(
                "Bitcoin side runs the preserved Bitcoin mainnet proof; Ethereum side compares canonical fixture bodies from three preserved mainnet updates.",
                "The combination joins two independent offline suites. It does not implement production cross-chain verification or perform live HTTP/BLS on the transport side.",
                "Bitcoin proof-operation and host wall-time metrics are measured; Ethereum transport byte counts are simulated gzip/plain mock bytes.",
                "No actual network transfer, Android runtime, thermal, or battery measurement was performed. Nothing is recommended for production adoption based on this combined run alone."
            )
        )
    }

    private fun mapping(id: String): Pair<String, String> = when (id) {
        "existing+plain" -> "existing-verifier" to "plain-sequential"
        "buffer-reuse+gzip-sequential" -> "reuse-digest-buffer" to "gzip-sequential"
        "buffer-reuse+parallel-transport" -> "reuse-digest-buffer" to "plain-parallel"
        "parallel-proof+gzip" -> "bounded-parallel-hash" to "gzip-sequential"
        else -> error("COMBINED_TECHNIQUE_UNKNOWN:$id")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
