package mobile1.lab.app

import mobile1.lab.ExperimentReport
import org.json.JSONArray
import org.json.JSONObject

object ExperimentJson {
    fun encode(report: ExperimentReport): String = JSONObject().apply {
        put("experimentId", report.experimentId)
        put("title", report.title)
        put("baselineTechniqueId", report.baselineTechniqueId)
        put("input", JSONObject().apply {
            put("fixtureRoot", report.input.fixtureRoot)
            put("trials", report.input.trials)
            put("profileCount", report.input.profileCount)
            put("periodMillis", report.input.periodMillis)
            put("maxFreshnessMillis", report.input.maxFreshnessMillis)
            put("networkDelayMillis", report.input.networkDelayMillis)
            put("failureMode", report.input.failureMode)
            put("seed", report.input.seed)
        })
        put("exactOutcomeEquality", report.exactOutcomeEquality)
        put("freshnessWithinLimit", report.freshnessWithinLimit)
        put("measurementNotes", JSONArray(report.measurementNotes))
        put("results", JSONArray().apply {
            report.results.forEach { r -> put(JSONObject().apply {
                put("techniqueId", r.techniqueId)
                put("verificationChecks", r.verificationChecks)
                put("acceptedChecks", r.acceptedChecks)
                put("rejectedChecks", r.rejectedChecks)
                put("outcomeDigest", r.outcomeDigest)
                put("proofOperations", r.proofOperations)
                put("logicalRequests", r.logicalRequests)
                put("physicalAttempts", r.physicalAttempts)
                put("bytesSent", r.bytesSent)
                put("bytesReceived", r.bytesReceived)
                put("cpuTimeNanos", r.cpuTimeNanos ?: JSONObject.NULL)
                put("wallTimeNanos", r.wallTimeNanos)
                put("peakHeapBytes", r.peakHeapBytes ?: JSONObject.NULL)
                put("maxObservedStalenessMillis", r.maxObservedStalenessMillis)
                put("errors", JSONArray(r.errors))
            }) }
        })
    }.toString(2)
}
