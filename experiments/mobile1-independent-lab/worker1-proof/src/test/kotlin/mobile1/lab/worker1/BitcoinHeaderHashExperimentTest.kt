package mobile1.lab.worker1

import mobile1.lab.ExperimentInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BitcoinHeaderHashExperimentTest {
    private val fixtureRoot = System.getProperty("mobile1.fixtureRoot")
        ?: error("Set -Dmobile1.fixtureRoot to the preserved baseline fixture root")
    private val suite = BitcoinHeaderHashExperiment()

    @Test fun `baseline and three candidate implementations preserve accepted result`() {
        val report = suite.compare(ExperimentInput(fixtureRoot, trials = 1))
        assertEquals(4, report.results.size)
        assertTrue(report.exactOutcomeEquality)
        assertTrue(report.freshnessWithinLimit)
        assertTrue(report.results.all { it.acceptedChecks == 1L && it.rejectedChecks == 0L && it.errors.isEmpty() })
        assertEquals(2023L, report.results.first { it.techniqueId == "reuse-parsed-hash" }.proofOperations)
        assertEquals(4048L, report.results.first { it.techniqueId == "existing-verifier" }.proofOperations)
        assertTrue(report.results.all { it.logicalRequests == 0L && it.bytesReceived == 0L })
    }

    @Test fun `checkpoint mutation is rejected equally by every implementation`() {
        val report = suite.compare(ExperimentInput(fixtureRoot, trials = 1, failureMode = "tamper"))
        assertTrue(report.exactOutcomeEquality)
        assertTrue(report.results.all { it.acceptedChecks == 0L && it.rejectedChecks == 1L })
    }

    @Test fun `service suite exposes exactly one existing baseline and three alternatives`() {
        assertEquals(1, suite.techniques.count { it.baseline })
        assertEquals(4, suite.techniques.size)
        assertFalse(suite.techniques.map { it.id }.distinct().size != suite.techniques.size)
    }
}
