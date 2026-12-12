package mobile1.lab.app

import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import java.util.Locale

/** Small, Android-free presentation helpers, also exercised by local unit tests. */
object LabUiModel {
    fun registeredSuites(suites: Iterable<MobileExperiment>): List<MobileExperiment> =
        suites.sortedBy { it.id }.also { rows ->
            require(rows.map { it.id }.distinct().size == rows.size) { "DUPLICATE_EXPERIMENT_ID" }
        }

    fun techniqueLabel(technique: Technique): String =
        "${if (technique.baseline) "기존 기준" else "실험"} · ${technique.name}"

    fun metric(value: Long?): String = value?.let(::number) ?: "측정 불가"

    fun bytes(sent: Long, received: Long): String = "${number(sent)} / ${number(received)} B"

    fun duration(nanos: Long?): String = nanos?.let { String.format(Locale.US, "%.2f ms", it / 1_000_000.0) } ?: "측정 불가"

    fun count(value: Long): String = number(value)

    fun summary(report: ExperimentReport): String = buildString {
        append("정확성 결과 동일: ").append(if (report.exactOutcomeEquality) "예" else "아니오")
        append("\n신선도 제한 충족: ").append(if (report.freshnessWithinLimit) "예" else "아니오")
        report.measurementNotes.forEach { append("\n참고: ").append(it) }
    }

    fun resultText(result: TechniqueResult): String = buildString {
        append("검증 시도 / 승인 / 거부: ").append(number(result.verificationChecks)).append(" / ")
            .append(number(result.acceptedChecks)).append(" / ").append(number(result.rejectedChecks))
        append("\n증명 연산: ").append(number(result.proofOperations))
        append("\n요청 논리 / 전송 시도: ").append(number(result.logicalRequests)).append(" / ")
            .append(number(result.physicalAttempts))
        append("\n전송 / 수신: ").append(bytes(result.bytesSent, result.bytesReceived))
        append("\nCPU 시간: ").append(result.cpuTimeNanos?.let { String.format(Locale.US, "%.2f µs", it / 1_000.0) } ?: "측정 불가")
        append("\n벽시계 시간: ").append(duration(result.wallTimeNanos))
        append("\n최대 메모리: ").append(metric(result.peakHeapBytes).let { if (it == "측정 불가") it else "$it B" })
        append("\n최대 오래된 증거: ").append(number(result.maxObservedStalenessMillis)).append(" ms")
        if (result.errors.isNotEmpty()) append("\n오류: ").append(result.errors.joinToString(", "))
    }

    fun reportTable(report: ExperimentReport, suite: MobileExperiment): String {
        val byId = report.results.associateBy { it.techniqueId }
        return buildString {
            append(suite.title).append(" · ").append(suite.id).append("\n")
            append(summary(report)).append("\n\n")
            suite.techniques.forEach { technique ->
                val result = byId[technique.id] ?: return@forEach
                append("━━ ").append(techniqueLabel(technique)).append(" ━━\n")
                append(resultText(result)).append("\n\n")
            }
        }.trim()
    }

    private fun number(value: Long): String = String.format(Locale.US, "%,d", value)
}
