package mobile1.lab.app

import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ServiceLoader

class LabUiModelTest {
    @Test fun formatsUnavailableMeasurementsExplicitly() {
        assertEquals("측정 불가", LabUiModel.metric(null))
        assertEquals("1,234", LabUiModel.metric(1234))
        assertEquals("2.00 ms", LabUiModel.duration(2_000_000))
        assertEquals("측정 불가", LabUiModel.duration(null))
        assertEquals("10 / 20 B", LabUiModel.bytes(10, 20))
    }

    @Test fun sortsAndRejectsDuplicateSuites() {
        val ordered = LabUiModel.registeredSuites(listOf(FakeSuite("b"), FakeSuite("a")))
        assertEquals(listOf("a", "b"), ordered.map { it.id })
        runCatching { LabUiModel.registeredSuites(listOf(FakeSuite("a"), FakeSuite("a"))) }
            .onSuccess { throw AssertionError("duplicate suite ids must be rejected") }
    }

    @Test fun everyWorkerSuiteIsDiscoverableAndHasABaselinePlusThreeCandidates() {
        val suites = LabUiModel.registeredSuites(ServiceLoader.load(MobileExperiment::class.java).toList())
        assertEquals("Four worker suites and the supervisor combined suite should register", 5, suites.size)
        assertEquals(5, suites.map { it.id }.distinct().size)
        suites.forEach { suite ->
            assertTrue("${suite.id} needs at least four comparison techniques", suite.techniques.size >= 4)
            assertEquals("${suite.id} needs exactly one baseline", 1, suite.techniques.count { it.baseline })
        }
    }

    private class FakeSuite(override val id: String) : MobileExperiment {
        override val title = id
        override val techniques = listOf(Technique("base", "base", true), Technique("x", "x"), Technique("y", "y"), Technique("z", "z"))
        override fun runTechnique(techniqueId: String, input: ExperimentInput) = TechniqueResult(
            techniqueId, 1, 1, 0, "digest", 1, 0, 0, 0, 0, null, 1, null, 0
        )
        override fun compare(input: ExperimentInput) = ExperimentReport(id, title, "base", input,
            listOf(runTechnique("base", input)), true, true, emptyList())
    }
}
