package mobile1.lab.worker1

import mobile1.lab.ExperimentInput
import java.io.File
import java.nio.file.Files

/** Dependency-free JVM smoke test entry point for environments without Gradle/JUnit. */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: Worker1ProofSelfTestKt <fixtureRoot>" }
    val suite = BitcoinHeaderHashExperiment()
    val valid = suite.compare(ExperimentInput(args[0], trials = 1))
    check(valid.results.size == 4 && valid.exactOutcomeEquality)
    check(valid.results.all { it.acceptedChecks == 1L && it.rejectedChecks == 0L && it.errors.isEmpty() })
    check(valid.results.first { it.techniqueId == "existing-verifier" }.proofOperations == 4048L)
    check(valid.results.filter { it.techniqueId != "existing-verifier" }.all { it.proofOperations == 2023L })
    val mutated = suite.compare(ExperimentInput(args[0], trials = 1, failureMode = "tamper"))
    check(mutated.exactOutcomeEquality)
    check(mutated.results.all { it.acceptedChecks == 0L && it.rejectedChecks == 1L && it.errors.isEmpty() })
    val scenarioRows = mutableListOf("scenario,technique,accepted,rejected,outcome_digest")
    fun record(label: String, report: mobile1.lab.ExperimentReport) {
        for (result in report.results) scenarioRows += "$label,${result.techniqueId},${result.acceptedChecks},${result.rejectedChecks},${result.outcomeDigest}"
    }
    record("normal-mainnet", valid)
    record("checkpoint-hash-mutation", mutated)
    val source = File(args[0])
    val originalHeaders = File(source, "test-vectors/bitcoin/mainnet-headers-836640-838662.hex")
        .readLines().filter { it.isNotBlank() }
    val originalIndex = File(source, "test-vectors/bitcoin/index.json").readText()
    check(originalHeaders.size == 2023)

    fun derivedFixture(name: String, headers: List<String>, checkpointIndex: Int = 0, mutateIndex: String = originalIndex): File {
        val root = Files.createTempDirectory("worker1-$name-").toFile()
        val vectorDir = File(root, "test-vectors/bitcoin").apply { mkdirs() }
        File(vectorDir, "mainnet-headers-836640-838662.hex").writeText(headers.joinToString("\n", postfix = "\n"))
        val checkpointHash = headers[0].let { line ->
            // The actual mainnet header hash is checked by the production parser in the test run.
            bitcoin.BitcoinHeader.fromHex(line).hash
        }
        val height = 836640 + checkpointIndex
        val index = mutateIndex
            .replace(Regex("\\\"checkpointHeight\\\"\\s*:\\s*\\d+"), "\\\"checkpointHeight\\\": $height")
            .replace(Regex("\\\"checkpointHash\\\"\\s*:\\s*\\\"[0-9a-fA-F]{64}\\\""), "\\\"checkpointHash\\\": \\\"$checkpointHash\\\"")
        File(vectorDir, "index.json").writeText(index)
        return root
    }
    fun assertAll(root: File, accepted: Boolean, label: String) {
        val report = suite.compare(ExperimentInput(root.absolutePath, trials = 1))
        check(report.exactOutcomeEquality) { "$label: candidate result mismatch" }
        check(report.results.all { (it.acceptedChecks == 1L) == accepted && (it.rejectedChecks == 1L) != accepted }) {
            "$label: expected accepted=$accepted, got ${report.results.map { it.techniqueId + ":" + it.acceptedChecks + "/" + it.rejectedChecks }}"
        }
        record(label, report)
    }
    // A changed header invalidates the following link; the parser/hash itself remains valid.
    val changed = originalHeaders.toMutableList()
    val raw = bitcoin.BitcoinHeader.hexToBytes(changed[50]).also { it[79] = (it[79].toInt() xor 1).toByte() }
    changed[50] = raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    assertAll(derivedFixture("mutated", changed), accepted = false, label = "mutated-header")
    // Omit one interior header. The next header must fail the previous-hash link check.
    val missing = originalHeaders.toMutableList().also { it.removeAt(50) }
    assertAll(derivedFixture("missing", missing), accepted = false, label = "missing-header")
    // A foreign height substituted into the chain represents a reorg/fork splice.
    val forked = originalHeaders.toMutableList().also { it[50] = originalHeaders[100] }
    assertAll(derivedFixture("reorg", forked), accepted = false, label = "reorg-splice")
    // Verify two contiguous 500-header batches, trusting the prior batch's final root.
    val firstBatch = derivedFixture("restart-a", originalHeaders.take(500))
    val firstReport = suite.compare(ExperimentInput(firstBatch.absolutePath, trials = 1))
    check(firstReport.exactOutcomeEquality && firstReport.results.all { it.acceptedChecks == 1L })
    record("restart-batch-1", firstReport)
    val secondBatch = derivedFixture("restart-b", originalHeaders.slice(499..998), checkpointIndex = 499)
    val secondReport = suite.compare(ExperimentInput(secondBatch.absolutePath, trials = 1))
    check(secondReport.exactOutcomeEquality && secondReport.results.all { it.acceptedChecks == 1L })
    record("restart-batch-2", secondReport)
    args.getOrNull(1)?.let { File(it).writeText(scenarioRows.joinToString("\n", postfix = "\n")) }
    println("WORKER1_SELF_TESTS_PASSED valid=4/4 checkpoint-tamper=4/4 mutated=4/4 missing=4/4 reorg-splice=4/4 restart-batches=8/8")
}
