package mobile1.worker4

import mobile1.lab.ExperimentInput
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Worker4SchedulerExperimentTest {
    private val suite = Worker4SchedulerExperiment()

    @Test fun hasBaselineAndThreeIndependentCandidates() {
        assertEquals(4, suite.techniques.size)
        assertEquals(1, suite.techniques.count { it.baseline })
    }

    @Test fun comparesExactlySameChecksAndOutcomesForAllStrategies() {
        val report = suite.compare(input())
        assertTrue(report.exactOutcomeEquality)
        val baseline = report.results.single { it.techniqueId == report.baselineTechniqueId }
        assertEquals(3L, baseline.acceptedChecks)
        assertEquals(0L, baseline.rejectedChecks)
        assertEquals(3L * 4048L, baseline.proofOperations)
        val baselineInvocations = invocations(baseline)
        assertTrue(report.results.drop(1).any { invocations(it) < baselineInvocations })
        report.results.forEach { result ->
            assertEquals(baseline.verificationChecks, result.verificationChecks)
            assertEquals(baseline.acceptedChecks, result.acceptedChecks)
            assertEquals(baseline.rejectedChecks, result.rejectedChecks)
            assertEquals(baseline.proofOperations, result.proofOperations)
            assertEquals(baseline.logicalRequests, result.logicalRequests)
            assertEquals(baseline.bytesSent, result.bytesSent)
            assertEquals(baseline.bytesReceived, result.bytesReceived)
            assertEquals(baseline.outcomeDigest, result.outcomeDigest)
        }
    }

    @Test fun retryAndFailureSeedsPreserveSameVerificationResults() {
        listOf("none", "tamper").forEach { mode ->
            val report = suite.compare(input(failureMode = mode, seed = 91))
            assertTrue(report.exactOutcomeEquality, "mode=$mode")
            assertEquals(1, report.results.map { it.verificationChecks }.distinct().size)
            assertEquals(3L, report.results.first().verificationChecks)
            if (mode == "tamper") {
                assertEquals(0L, report.results.first().acceptedChecks)
                assertEquals(3L, report.results.first().rejectedChecks)
            }
        }
    }

    @Test fun freshnessFailureIsReportedAndNotSilentlyPassed() {
        val report = suite.compare(input(periodMillis = 900_000, maxFreshnessMillis = 1, networkDelayMillis = 10_000))
        assertFalse(report.freshnessWithinLimit)
        assertTrue(report.results.any { it.maxObservedStalenessMillis > 1 })
    }

    @Test fun deadlineCandidatesKeepFreshnessUnderBoundedDeferrals() {
        val report = suite.compare(input())
        assertTrue(report.results.all { it.maxObservedStalenessMillis <= report.input.maxFreshnessMillis })
    }

    private fun input(
        periodMillis: Long = 900_000,
        maxFreshnessMillis: Long = 900_000,
        networkDelayMillis: Long = 0,
        failureMode: String = "none",
        seed: Long = 17
    ) = ExperimentInput(fixtureRoot(), trials = 1, profileCount = 3,
        periodMillis = periodMillis, maxFreshnessMillis = maxFreshnessMillis,
        networkDelayMillis = networkDelayMillis, failureMode = failureMode, seed = seed)

    private fun fixtureRoot(): String = System.getProperty("mobile1.fixtureRoot")
        ?: File("../../모바일1").canonicalPath

    private fun invocations(result: mobile1.lab.TechniqueResult): Long = result.errors
        .single { it.startsWith("worker_invocations=") }.substringAfter('=').toLong()
}
