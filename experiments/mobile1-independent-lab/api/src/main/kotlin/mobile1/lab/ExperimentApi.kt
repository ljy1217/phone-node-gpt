package mobile1.lab

/** Input for a deterministic, offline experiment. fixtureRoot points to the preserved baseline vectors. */
data class ExperimentInput(
    val fixtureRoot: String,
    val trials: Int = 100,
    val profileCount: Int = 1,
    val periodMillis: Long = 15 * 60 * 1000L,
    val maxFreshnessMillis: Long = 15 * 60 * 1000L,
    val networkDelayMillis: Long = 0,
    val failureMode: String = "none",
    val seed: Long = 1L
) {
    init {
        require(fixtureRoot.isNotBlank()) { "FIXTURE_ROOT_REQUIRED" }
        require(trials in 1..1_000_000) { "TRIALS_OUT_OF_RANGE" }
        require(profileCount in 1..64) { "PROFILE_COUNT_OUT_OF_RANGE" }
        require(periodMillis > 0 && maxFreshnessMillis > 0) { "TIMING_LIMIT_INVALID" }
        require(networkDelayMillis >= 0) { "NETWORK_DELAY_INVALID" }
        require(failureMode in setOf("none", "timeout", "429", "503", "source-mismatch", "tamper")) {
            "FAILURE_MODE_UNSUPPORTED"
        }
    }
}

data class Technique(
    val id: String,
    val name: String,
    val baseline: Boolean = false
) {
    init { require(id.isNotBlank() && name.isNotBlank()) { "TECHNIQUE_METADATA_REQUIRED" } }
}

/** Measurements must use null when a platform cannot provide a trustworthy value. */
data class TechniqueResult(
    val techniqueId: String,
    val verificationChecks: Long,
    val acceptedChecks: Long,
    val rejectedChecks: Long,
    val outcomeDigest: String,
    val proofOperations: Long,
    val logicalRequests: Long,
    val physicalAttempts: Long,
    val bytesSent: Long,
    val bytesReceived: Long,
    val cpuTimeNanos: Long?,
    val wallTimeNanos: Long,
    val peakHeapBytes: Long?,
    val maxObservedStalenessMillis: Long,
    val errors: List<String> = emptyList()
) {
    init {
        require(techniqueId.isNotBlank()) { "TECHNIQUE_ID_REQUIRED" }
        require(verificationChecks >= 0 && acceptedChecks >= 0 && rejectedChecks >= 0) { "CHECK_COUNT_INVALID" }
        require(acceptedChecks + rejectedChecks <= verificationChecks) { "CHECK_RESULT_COUNT_INVALID" }
        require(proofOperations >= 0 && logicalRequests >= 0 && physicalAttempts >= 0) { "OPERATION_COUNT_INVALID" }
        require(bytesSent >= 0 && bytesReceived >= 0 && wallTimeNanos >= 0) { "RESOURCE_COUNT_INVALID" }
        require(cpuTimeNanos == null || cpuTimeNanos >= 0) { "CPU_TIME_INVALID" }
        require(peakHeapBytes == null || peakHeapBytes >= 0) { "HEAP_SIZE_INVALID" }
        require(maxObservedStalenessMillis >= 0) { "STALENESS_INVALID" }
    }
}

data class ExperimentReport(
    val experimentId: String,
    val title: String,
    val baselineTechniqueId: String,
    val input: ExperimentInput,
    val results: List<TechniqueResult>,
    val exactOutcomeEquality: Boolean,
    val freshnessWithinLimit: Boolean,
    val measurementNotes: List<String>
) {
    init {
        require(experimentId.isNotBlank() && title.isNotBlank() && baselineTechniqueId.isNotBlank()) {
            "EXPERIMENT_METADATA_REQUIRED"
        }
        require(results.map { it.techniqueId }.distinct().size == results.size) { "TECHNIQUE_RESULT_DUPLICATE" }
        require(results.any { it.techniqueId == baselineTechniqueId }) { "BASELINE_RESULT_MISSING" }
    }
}

/** Each suite must include exactly one existing-method baseline plus at least three candidates. */
interface MobileExperiment {
    val id: String
    val title: String
    val techniques: List<Technique>

    fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult

    fun compare(input: ExperimentInput): ExperimentReport
}
