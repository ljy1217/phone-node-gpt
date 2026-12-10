package mobile1.lab.supervisor

import mobile1.lab.ExperimentInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CombinedExperimentTest {
    private val suite = CombinedExperiment()
    private val root = System.getProperty("mobile1.fixtureRoot") ?: error("Set -Dmobile1.fixtureRoot")

    @Test fun hasBaselinePlusThreeCombinedCandidates() {
        assertEquals(4, suite.techniques.size)
        assertEquals(1, suite.techniques.count { it.baseline })
    }

    @Test fun selectedCombinationPreservesBothSuiteOutcomes() {
        val report = suite.compare(ExperimentInput(root, trials = 1))
        assertTrue(report.exactOutcomeEquality)
        val baseline = report.results.first()
        assertTrue(report.results.all { it.outcomeDigest == baseline.outcomeDigest })
        assertTrue(report.results.all { it.acceptedChecks == baseline.acceptedChecks && it.rejectedChecks == baseline.rejectedChecks })
        val buffer = report.results.single { it.techniqueId == "buffer-reuse+gzip-sequential" }
        assertTrue(buffer.proofOperations < baseline.proofOperations)
        assertTrue(buffer.bytesReceived < baseline.bytesReceived)
    }

    @Test fun proofTamperAndTransportMismatchFailClosed() {
        for (failure in listOf("tamper", "source-mismatch")) {
            val report = suite.compare(ExperimentInput(root, trials = 1, failureMode = failure))
            assertTrue(report.exactOutcomeEquality)
            assertTrue(report.results.all { it.rejectedChecks > 0 }, "failure=$failure")
        }
    }
}
