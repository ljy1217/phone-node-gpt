package core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Canonical chain and network namespace used by every runtime request and checkpoint. */
data class ChainRef(val chainId: String, val networkId: String) {
    init {
        require(isIdentifier(chainId)) { "CHAIN_ID_INVALID" }
        require(isIdentifier(networkId)) { "NETWORK_ID_INVALID" }
    }

    companion object {
        private fun isIdentifier(value: String): Boolean =
            value.isNotBlank() && value == value.trim() && value.length <= 128 &&
                value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._:/-" }
    }
}

/** Opaque protocol checkpoint. Ordering is always supplied by the chain plugin. */
class ChainCheckpoint(
    val chain: ChainRef,
    val position: String,
    val blockId: String,
    proofContext: ByteArray = byteArrayOf()
) {
    private val context = proofContext.copyOf()
    val proofContext: ByteArray get() = context.copyOf()

    init {
        require(position.isNotBlank() && position.length <= 512) { "CHECKPOINT_POSITION_INVALID" }
        require(blockId.isNotBlank() && blockId.length <= 512) { "CHECKPOINT_BLOCK_ID_INVALID" }
        require(context.size <= MAX_CHECKPOINT_CONTEXT_BYTES) { "CHECKPOINT_CONTEXT_TOO_LARGE" }
    }

    override fun equals(other: Any?): Boolean = other is ChainCheckpoint && chain == other.chain &&
        position == other.position && blockId == other.blockId && context.contentEquals(other.context)

    override fun hashCode(): Int = (((chain.hashCode() * 31 + position.hashCode()) * 31 + blockId.hashCode()) * 31) + context.contentHashCode()

    companion object { const val MAX_CHECKPOINT_CONTEXT_BYTES = 64 * 1024 }
}

/** User- or release-configured starting trust data. It is never trusted merely because it parsed. */
class TrustAnchor(
    val chain: ChainRef,
    val checkpoint: ChainCheckpoint,
    val anchorId: String,
    payload: ByteArray
) {
    private val anchorPayload = payload.copyOf()
    val payload: ByteArray get() = anchorPayload.copyOf()

    init {
        require(checkpoint.chain == chain) { "TRUST_ANCHOR_CHAIN_MISMATCH" }
        require(anchorId.isNotBlank() && anchorId.length <= 256) { "TRUST_ANCHOR_ID_INVALID" }
        require(anchorPayload.isNotEmpty() && anchorPayload.size <= MAX_ANCHOR_PAYLOAD_BYTES) { "TRUST_ANCHOR_PAYLOAD_INVALID" }
    }

    companion object { const val MAX_ANCHOR_PAYLOAD_BYTES = 1024 * 1024 }
}

enum class CheckpointOrder { BEFORE, EQUAL, AFTER, INCOMPARABLE }
fun interface CheckpointComparator {
    fun compare(previous: ChainCheckpoint, candidate: ChainCheckpoint): CheckpointOrder
}

/** Per-run limits. deadlineMillis is a duration from RunControl construction, based on monotonic time. */
data class RunBudget(
    val maxRequests: Int,
    val maxAttempts: Int,
    val maxResponseBytes: Long,
    val maxTotalReceivedBytes: Long,
    val maxTotalSentBytes: Long,
    val deadlineMillis: Long
) {
    init {
        require(maxRequests in 1..10_000) { "RUN_REQUEST_LIMIT_INVALID" }
        require(maxAttempts >= maxRequests && maxAttempts <= 20_000) { "RUN_ATTEMPT_LIMIT_INVALID" }
        require(maxResponseBytes in 1..(64L * 1024 * 1024)) { "RUN_RESPONSE_LIMIT_INVALID" }
        require(maxTotalReceivedBytes >= maxResponseBytes && maxTotalReceivedBytes <= 256L * 1024 * 1024) { "RUN_RECEIVE_LIMIT_INVALID" }
        require(maxTotalSentBytes in 0..64L * 1024 * 1024) { "RUN_SEND_LIMIT_INVALID" }
        require(deadlineMillis in 1..86_400_000) { "RUN_DEADLINE_INVALID" }
    }
}

data class RunUsage(val requests: Int, val attempts: Int, val receivedBytes: Long, val sentBytes: Long)

data class RunSafetySample(
    val batteryNotLow: Boolean,
    val batteryTemperatureTenthsC: Int,
    val charging: Boolean = false
)

interface RunControl {
    fun checkActive()
    /** Counts one logical EvidenceRequest, before any network dispatch. */
    fun reserveRequest()
    /** Counts each physical attempt and its request payload bytes before dispatch. */
    fun reserveAttempt(sentBytes: Long)
    /** Must be called incrementally for every response-body byte, including error and retry bodies. */
    fun recordReceived(bytes: Long)
    fun remainingMillis(): Long
    fun cancel(reason: String = "RUN_CANCELLED")
    fun usage(): RunUsage
}

class RunLimitException(val reason: String) : RuntimeException(reason)

/** Default bounded ledger. Network transports must call it before/while transferring bytes. */
class BoundedRunControl(private val budget: RunBudget) : RunControl {
    private val deadlineNanos: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget.deadlineMillis)
    private var requestCount = 0
    private var attemptCount = 0
    private var receivedCount = 0L
    private var sentCount = 0L
    @Volatile private var cancelledReason: String? = null

    @Synchronized override fun checkActive() {
        cancelledReason?.let { throw RunLimitException(it) }
        if (System.nanoTime() >= deadlineNanos) throw RunLimitException("RUN_DEADLINE_EXCEEDED")
    }

    @Synchronized override fun reserveRequest() {
        checkActive()
        if (requestCount >= budget.maxRequests) throw RunLimitException("RUN_REQUEST_LIMIT_EXCEEDED")
        requestCount++
    }

    @Synchronized override fun reserveAttempt(sentBytes: Long) {
        checkActive()
        require(sentBytes >= 0) { "RUN_SENT_BYTES_INVALID" }
        if (attemptCount >= budget.maxAttempts) throw RunLimitException("RUN_ATTEMPT_LIMIT_EXCEEDED")
        if (sentBytes > budget.maxTotalSentBytes - sentCount) throw RunLimitException("RUN_SEND_LIMIT_EXCEEDED")
        attemptCount++
        sentCount += sentBytes
    }

    @Synchronized override fun recordReceived(bytes: Long) {
        checkActive()
        require(bytes >= 0) { "RUN_RECEIVED_BYTES_INVALID" }
        if (bytes > budget.maxTotalReceivedBytes - receivedCount) throw RunLimitException("RUN_RECEIVE_LIMIT_EXCEEDED")
        receivedCount += bytes
    }

    override fun remainingMillis(): Long {
        checkActive()
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remaining <= 0) throw RunLimitException("RUN_DEADLINE_EXCEEDED")
        return remaining
    }

    @Synchronized override fun cancel(reason: String) {
        if (cancelledReason == null) cancelledReason = reason.ifBlank { "RUN_CANCELLED" }
    }

    @Synchronized override fun usage() = RunUsage(requestCount, attemptCount, receivedCount, sentCount)
}

/** Adds a platform-supplied safety sample to each transport checkpoint. */
class GuardedRunControl(
    private val delegate: RunControl,
    private val maxBatteryTemperatureTenthsC: Int = 400,
    private val sample: () -> RunSafetySample
) : RunControl {
    init { require(maxBatteryTemperatureTenthsC in 1..1000) { "RUN_TEMPERATURE_LIMIT_INVALID" } }
    override fun checkActive() {
        delegate.checkActive()
        val current = sample()
        if (!current.charging) delegate.cancel("CHARGER_DISCONNECTED")
        if (!current.batteryNotLow) delegate.cancel("BATTERY_LOW")
        if (current.batteryTemperatureTenthsC >= maxBatteryTemperatureTenthsC) delegate.cancel("BATTERY_TEMPERATURE_LIMIT")
        delegate.checkActive()
    }
    override fun reserveRequest() { checkActive(); delegate.reserveRequest() }
    override fun reserveAttempt(sentBytes: Long) { checkActive(); delegate.reserveAttempt(sentBytes) }
    override fun recordReceived(bytes: Long) { checkActive(); delegate.recordReceived(bytes) }
    override fun remainingMillis(): Long { checkActive(); return delegate.remainingMillis() }
    override fun cancel(reason: String) = delegate.cancel(reason)
    override fun usage(): RunUsage = delegate.usage()
}

/** CONFIGURED_REGISTRY is a profile/configuration claim, not cryptographic proof by itself. */
enum class IdentityAssurance { UNKNOWN, USER_DECLARED, CONFIGURED_REGISTRY }
data class SourceIdentity(
    val sourceId: String,
    val operatorId: String? = null,
    val networkGroup: String? = null,
    val assurance: IdentityAssurance = IdentityAssurance.UNKNOWN
) {
    init {
        require(sourceId.isNotBlank() && sourceId.length <= 128) { "SOURCE_ID_INVALID" }
        require(operatorId == null || (operatorId.isNotBlank() && operatorId.length <= 128)) { "SOURCE_OPERATOR_ID_INVALID" }
        require(networkGroup == null || (networkGroup.isNotBlank() && networkGroup.length <= 128)) { "SOURCE_NETWORK_GROUP_INVALID" }
    }
}

/** route is interpreted and validated by the registered transport; never log it raw. */
data class SourceDescriptor(val identity: SourceIdentity, val route: String, val routeKind: String) {
    init {
        require(route.isNotBlank() && route.length <= 2048) { "SOURCE_ROUTE_INVALID" }
        require(routeKind.isNotBlank() && routeKind.length <= 64) { "SOURCE_ROUTE_KIND_INVALID" }
    }
}

/** operation is a route-relative protocol key, not an arbitrary replacement URL. */
class EvidenceRequest(
    val chain: ChainRef,
    val sourceId: String,
    val operation: String,
    val method: String = "GET",
    payload: ByteArray? = null,
    val maxResponseBytes: Long
) {
    private val requestPayload = payload?.copyOf()
    val payload: ByteArray? get() = requestPayload?.copyOf()

    init {
        require(sourceId.isNotBlank() && sourceId.length <= 128) { "REQUEST_SOURCE_ID_INVALID" }
        require(operation.isNotBlank() && operation.length <= 2048 && !operation.startsWith("//") &&
            !operation.contains("\\") && !Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(operation)) { "REQUEST_OPERATION_INVALID" }
        require(method.matches(Regex("[A-Z]{1,12}"))) { "REQUEST_METHOD_INVALID" }
        require(maxResponseBytes in 1..(64L * 1024 * 1024)) { "REQUEST_RESPONSE_LIMIT_INVALID" }
        require((requestPayload?.size ?: 0) <= MAX_REQUEST_PAYLOAD_BYTES) { "REQUEST_PAYLOAD_TOO_LARGE" }
    }

    companion object { const val MAX_REQUEST_PAYLOAD_BYTES = 4 * 1024 * 1024 }
}

/** Transport response only. It cannot claim that chain evidence is verified. */
class EvidenceResponse(
    val chain: ChainRef,
    val sourceId: String,
    val statusCode: Int? = null,
    body: ByteArray,
    val payloadBytesReceived: Long,
    val payloadBytesSent: Long,
    val attempts: Int,
    val contentType: String? = null
) {
    private val responseBody = body.copyOf()
    val body: ByteArray get() = responseBody.copyOf()
    val bodySize: Int get() = responseBody.size

    init {
        require(sourceId.isNotBlank() && sourceId.length <= 128) { "RESPONSE_SOURCE_ID_INVALID" }
        require(statusCode == null || statusCode in 100..599) { "RESPONSE_STATUS_INVALID" }
        require(payloadBytesReceived >= responseBody.size && payloadBytesSent >= 0) { "RESPONSE_BYTE_COUNT_INVALID" }
        require(attempts >= 1) { "RESPONSE_ATTEMPT_COUNT_INVALID" }
        require(contentType == null || contentType.length <= 256) { "RESPONSE_CONTENT_TYPE_INVALID" }
    }
}

interface EvidenceTransport {
    /** Implementations validate route security and call RunControl for every attempt and streamed byte. */
    fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl): EvidenceResponse
}

/** Optional source corroboration policy, kept distinct from proof cryptography. */
data class SourcePolicy(
    val minSuccessfulSources: Int = 1,
    val minConfiguredOperatorGroups: Int = 0,
    val minConfiguredNetworkGroups: Int = 0
) {
    init {
        require(minSuccessfulSources in 1..32) { "SOURCE_POLICY_SOURCE_COUNT_INVALID" }
        require(minConfiguredOperatorGroups in 0..32) { "SOURCE_POLICY_OPERATOR_COUNT_INVALID" }
        require(minConfiguredNetworkGroups in 0..32) { "SOURCE_POLICY_NETWORK_COUNT_INVALID" }
    }
}

data class ChainDescriptor(
    val chain: ChainRef,
    val checkpointComparator: CheckpointComparator,
    /** Explicit per-chain policy; a single source is allowed only when this policy says so. */
    val sourcePolicy: SourcePolicy
)
data class PluginAssessment(
    val status: ResultStatus,
    val candidate: ChainCheckpoint? = null,
    val evidenceDigest: String? = null,
    val reasons: List<String> = emptyList()
)

interface ChainPlugin {
    val descriptor: ChainDescriptor
    fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>): List<EvidenceRequest>
    /** Only this chain-specific plugin interprets proofs. Transport status is not proof validity. */
    fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl): PluginAssessment
}

/** Optional staged workflow for protocols whose next request depends on verified prior evidence. */
interface EvidenceWorkflowPlugin : ChainPlugin {
    fun assessWithTransport(
        anchor: TrustAnchor,
        current: ChainCheckpoint,
        sources: List<SourceDescriptor>,
        exchange: EvidenceExchange,
        control: RunControl
    ): PluginAssessment
}

/** Single request gateway supplied by MobileVerifier; every call is recorded and bounded. */
fun interface EvidenceExchange {
    fun get(sourceId: String, operation: String, maxResponseBytes: Long): EvidenceResponse

    /** Optional bounded JSON POST for protocols whose proof data is only exposed by RPC. */
    fun post(sourceId: String, operation: String, payload: ByteArray, maxResponseBytes: Long): EvidenceResponse =
        throw UnsupportedOperationException("EVIDENCE_POST_UNSUPPORTED")
}

data class MobileVerificationRequest(
    val anchor: TrustAnchor,
    val current: ChainCheckpoint,
    val sources: List<SourceDescriptor>,
    val budget: RunBudget
)

data class MobileVerificationResult(
    val status: ResultStatus,
    val reasons: List<String>,
    val candidateUpdate: VerifiedCheckpointUpdate?,
    val receivedBytes: Long,
    val sentBytes: Long,
    val requestCount: Int,
    /** Plugin's cryptographic result, separate from final source-policy acceptance. */
    val proofStatus: ResultStatus? = null,
    /** Core-issued, canonical record exists only for final VERIFIED. */
    val verifiedRecord: VerifiedRunRecord? = null
)

/** Opaque approval token. Constructor/factory are core-internal; Android cannot mint it. */
class VerifiedCheckpointUpdate private constructor(
    val chain: ChainRef,
    val previous: ChainCheckpoint,
    val candidate: ChainCheckpoint,
    val evidenceDigest: String
) {
    companion object {
        internal fun issue(chain: ChainRef, previous: ChainCheckpoint, candidate: ChainCheckpoint, evidenceDigest: String) =
            VerifiedCheckpointUpdate(chain, previous, candidate, evidenceDigest)
    }
}

/** Immutable record that only MobileVerifier can issue after final VERIFIED acceptance. */
class VerifiedRunRecord private constructor(
    val chain: ChainRef,
    val trustAnchorId: String,
    val trustAnchorHash: String,
    val previousCheckpoint: ChainCheckpoint,
    val verifiedCheckpoint: ChainCheckpoint,
    val evidenceDigest: String,
    val sourceProvenanceDigest: String,
    val receivedBytes: Long,
    val sentBytes: Long,
    val requestCount: Int,
    val attemptCount: Int
) {
    val status: ResultStatus = ResultStatus.VERIFIED

    /** Versioned length-prefixed UTF-8/binary encoding; raw routes/secrets and proof context are excluded. */
    fun canonicalBytes(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(FORMAT_VERSION)
            writeText(out, status.name)
            writeText(out, chain.chainId)
            writeText(out, chain.networkId)
            writeText(out, trustAnchorId)
            writeText(out, trustAnchorHash)
            writeCheckpoint(out, previousCheckpoint)
            writeCheckpoint(out, verifiedCheckpoint)
            writeText(out, evidenceDigest)
            writeText(out, sourceProvenanceDigest)
            out.writeLong(receivedBytes)
            out.writeLong(sentBytes)
            out.writeInt(requestCount)
            out.writeInt(attemptCount)
        }
        val bytes = buffer.toByteArray()
        check(bytes.size <= MAX_CANONICAL_BYTES) { "VERIFIED_RECORD_CANONICAL_SIZE_EXCEEDED" }
        return bytes
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_CANONICAL_BYTES = 16 * 1024

        internal fun issue(
            chain: ChainRef, trustAnchorId: String, trustAnchorHash: String,
            previous: ChainCheckpoint, candidate: ChainCheckpoint, evidenceDigest: String,
            sourceProvenanceDigest: String, usage: RunUsage
        ): VerifiedRunRecord {
            require(previous.chain == chain && candidate.chain == chain) { "VERIFIED_RECORD_CHAIN_MISMATCH" }
            require(trustAnchorId.isNotBlank() && trustAnchorId.length <= 256) { "VERIFIED_RECORD_ANCHOR_ID_INVALID" }
            require(trustAnchorHash.matches(Regex("[0-9a-f]{64}"))) { "VERIFIED_RECORD_ANCHOR_HASH_INVALID" }
            require(evidenceDigest.isNotBlank() && evidenceDigest.length <= 512) { "VERIFIED_RECORD_EVIDENCE_DIGEST_INVALID" }
            require(sourceProvenanceDigest.matches(Regex("[0-9a-f]{64}"))) { "VERIFIED_RECORD_SOURCE_DIGEST_INVALID" }
            require(usage.receivedBytes >= 0 && usage.sentBytes >= 0 && usage.requests >= 0 && usage.attempts >= 0) { "VERIFIED_RECORD_USAGE_INVALID" }
            return VerifiedRunRecord(chain, trustAnchorId, trustAnchorHash, previous, candidate,
                evidenceDigest, sourceProvenanceDigest, usage.receivedBytes, usage.sentBytes, usage.requests, usage.attempts)
        }

        private fun writeCheckpoint(out: DataOutputStream, checkpoint: ChainCheckpoint) {
            writeText(out, checkpoint.chain.chainId)
            writeText(out, checkpoint.chain.networkId)
            writeText(out, checkpoint.position)
            writeText(out, checkpoint.blockId)
            writeText(out, sha256(checkpoint.proofContext))
        }

        private fun writeText(out: DataOutputStream, value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size <= 4096) { "VERIFIED_RECORD_FIELD_TOO_LARGE" }
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }
}

class MobileVerifier(
    private val plugins: Map<ChainRef, ChainPlugin>,
    private val transport: EvidenceTransport,
    private val controlFactory: (RunBudget) -> RunControl = { BoundedRunControl(it) }
) {
    fun verify(request: MobileVerificationRequest): MobileVerificationResult {
        val control = try { controlFactory(request.budget) } catch (e: Exception) {
            return MobileVerificationResult(ResultStatus.ERROR, listOf("RUN_CONTROL_INVALID"), null, 0, 0, 0)
        }
        fun result(status: ResultStatus, reasons: List<String>, token: VerifiedCheckpointUpdate? = null,
                   proofStatus: ResultStatus? = null, verifiedRecord: VerifiedRunRecord? = null): MobileVerificationResult {
            val u = runCatching { control.usage() }.getOrDefault(RunUsage(0, 0, 0, 0))
            return MobileVerificationResult(status, reasons, token, u.receivedBytes, u.sentBytes, u.requests, proofStatus, verifiedRecord)
        }
        return try {
            control.checkActive()
            val chain = request.anchor.chain
            if (request.current.chain != chain || request.anchor.checkpoint.chain != chain)
                return result(ResultStatus.MISMATCH, listOf("CHAIN_NETWORK_MISMATCH"))
            if (request.sources.isEmpty() || request.sources.size > MAX_SOURCES_PER_RUN ||
                request.sources.map { it.identity.sourceId }.distinct().size != request.sources.size)
                return result(ResultStatus.UNVERIFIED, listOf("SOURCES_MISSING_OR_DUPLICATE"))
            val plugin = plugins[chain] ?: return result(ResultStatus.UNVERIFIED, listOf("CHAIN_PLUGIN_UNAVAILABLE"))
            if (plugin.descriptor.chain != chain) return result(ResultStatus.MISMATCH, listOf("PLUGIN_CHAIN_NETWORK_MISMATCH"))

            val anchorOrder = plugin.descriptor.checkpointComparator.compare(request.anchor.checkpoint, request.current)
            if (anchorOrder == CheckpointOrder.BEFORE) return result(ResultStatus.MISMATCH, listOf("CURRENT_CHECKPOINT_BEFORE_TRUST_ANCHOR"))
            if (anchorOrder == CheckpointOrder.INCOMPARABLE) return result(ResultStatus.UNVERIFIED, listOf("TRUST_ANCHOR_ORDER_UNAVAILABLE"))
            if (anchorOrder == CheckpointOrder.EQUAL && request.anchor.checkpoint.blockId != request.current.blockId)
                return result(ResultStatus.MISMATCH, listOf("CURRENT_CHECKPOINT_TRUST_ANCHOR_CONFLICT"))

            val sourceMap = request.sources.associateBy { it.identity.sourceId }
            val planned = ArrayList<EvidenceRequest>()
            val responses = ArrayList<EvidenceResponse>()
            var responseReceived = 0L
            var responseSent = 0L
            var responseAttempts = 0
            val transportFailures = ArrayList<String>()
            fun perform(evidenceRequest: EvidenceRequest): EvidenceResponse? {
                if (evidenceRequest.chain != chain || evidenceRequest.sourceId !in sourceMap ||
                    evidenceRequest.maxResponseBytes > request.budget.maxResponseBytes)
                    throw RunLimitException("REQUEST_CHAIN_SOURCE_OR_LIMIT_MISMATCH")
                if (planned.size >= request.budget.maxRequests) throw RunLimitException("PLANNED_REQUEST_LIMIT_EXCEEDED")
                planned += evidenceRequest
                control.checkActive()
                control.reserveRequest()
                val source = sourceMap.getValue(evidenceRequest.sourceId)
                val response = try {
                    transport.exchange(source, evidenceRequest, control)
                } catch (e: RunLimitException) {
                    throw e
                } catch (e: Exception) {
                    control.checkActive()
                    transportFailures += "SOURCE_UNAVAILABLE:${evidenceRequest.sourceId}"
                    return null
                }
                control.checkActive()
                if (response.chain != evidenceRequest.chain || response.sourceId != evidenceRequest.sourceId)
                    throw RunLimitException("RESPONSE_CHAIN_OR_SOURCE_MISMATCH")
                if (response.bodySize.toLong() > evidenceRequest.maxResponseBytes)
                    throw RunLimitException("RESPONSE_LIMIT_EXCEEDED")
                if (response.payloadBytesReceived < response.bodySize || response.payloadBytesSent < (evidenceRequest.payload?.size ?: 0) ||
                    response.attempts !in 1..request.budget.maxAttempts)
                    throw RunLimitException("TRANSPORT_ACCOUNTING_INVALID")
                responseReceived = safeAdd(responseReceived, response.payloadBytesReceived)
                responseSent = safeAdd(responseSent, response.payloadBytesSent)
                responseAttempts += response.attempts
                if (responseReceived > request.budget.maxTotalReceivedBytes || responseSent > request.budget.maxTotalSentBytes || responseAttempts > request.budget.maxAttempts)
                    throw RunLimitException("RUN_BUDGET_EXCEEDED")
                if (response.statusCode != null && response.statusCode !in 200..299) {
                    transportFailures += "TRANSPORT_STATUS_UNAVAILABLE:${response.statusCode}"
                } else {
                    responses += response
                }
                return response.takeIf { it.statusCode == null || it.statusCode in 200..299 }
            }
            val assessment = if (plugin is EvidenceWorkflowPlugin) {
                val exchange = object : EvidenceExchange {
                    override fun get(sourceId: String, operation: String, maxResponseBytes: Long): EvidenceResponse {
                        require(maxResponseBytes in 1..request.budget.maxResponseBytes) { "REQUEST_RESPONSE_LIMIT_INVALID" }
                        return perform(EvidenceRequest(chain, sourceId, operation, maxResponseBytes = maxResponseBytes))
                            ?: throw IllegalStateException("EVIDENCE_SOURCE_UNAVAILABLE")
                    }

                    override fun post(sourceId: String, operation: String, payload: ByteArray, maxResponseBytes: Long): EvidenceResponse {
                        require(maxResponseBytes in 1..request.budget.maxResponseBytes) { "REQUEST_RESPONSE_LIMIT_INVALID" }
                        return perform(EvidenceRequest(chain, sourceId, operation, method = "POST", payload = payload,
                            maxResponseBytes = maxResponseBytes)) ?: throw IllegalStateException("EVIDENCE_SOURCE_UNAVAILABLE")
                    }
                }
                plugin.assessWithTransport(request.anchor, request.current, request.sources, exchange, control)
            } else {
                val requests = plugin.requests(request.anchor, request.current, request.sources)
                if (requests.isEmpty()) return result(ResultStatus.UNVERIFIED, listOf("NO_EVIDENCE_REQUESTS"))
                if (requests.size > request.budget.maxRequests) return result(ResultStatus.ERROR, listOf("PLANNED_REQUEST_LIMIT_EXCEEDED"))
                for (evidenceRequest in requests) perform(evidenceRequest)
                plugin.assess(request.anchor, request.current, responses, control)
            }
            if (planned.isEmpty()) return result(ResultStatus.UNVERIFIED, listOf("NO_EVIDENCE_REQUESTS"))
            control.checkActive()
            val used = control.usage()
            if (used.requests != planned.size || used.attempts < responseAttempts ||
                used.receivedBytes < responseReceived || used.sentBytes < responseSent ||
                used.requests > request.budget.maxRequests || used.attempts > request.budget.maxAttempts ||
                used.receivedBytes > request.budget.maxTotalReceivedBytes || used.sentBytes > request.budget.maxTotalSentBytes)
                return result(ResultStatus.ERROR, listOf("RUN_LEDGER_RESPONSE_ACCOUNTING_MISMATCH"))

            control.checkActive()
            control.checkActive()
            if (assessment.status != ResultStatus.VERIFIED)
                return result(assessment.status, assessment.reasons.ifEmpty { listOf("EVIDENCE_NOT_VERIFIED") }, proofStatus = assessment.status)
            val candidate = assessment.candidate ?: return result(ResultStatus.ERROR, listOf("VERIFIED_WITHOUT_CHECKPOINT"))
            val digest = assessment.evidenceDigest?.takeIf { it.isNotBlank() }
                ?: return result(ResultStatus.ERROR, listOf("VERIFIED_WITHOUT_EVIDENCE_DIGEST"))
            if (candidate.chain != chain) return result(ResultStatus.MISMATCH, listOf("CANDIDATE_CHAIN_NETWORK_MISMATCH"))

            val policy = plugin.descriptor.sourcePolicy
            val successfulSourceIds = responses.map { it.sourceId }.distinct()
            val successfulSources = successfulSourceIds.mapNotNull(sourceMap::get)
            val configuredOperators = successfulSources.asSequence()
                .filter { it.identity.assurance == IdentityAssurance.CONFIGURED_REGISTRY }
                .mapNotNull { it.identity.operatorId }.distinct().count()
            val configuredNetworks = successfulSources.asSequence()
                .filter { it.identity.assurance == IdentityAssurance.CONFIGURED_REGISTRY }
                .mapNotNull { it.identity.networkGroup }.distinct().count()
            val sourcePolicyFailures = buildList {
                if (successfulSourceIds.size < policy.minSuccessfulSources) add("SOURCE_POLICY_SUCCESSFUL_SOURCE_COUNT_UNMET")
                if (configuredOperators < policy.minConfiguredOperatorGroups) add("SOURCE_POLICY_CONFIGURED_OPERATOR_GROUPS_UNMET")
                if (configuredNetworks < policy.minConfiguredNetworkGroups) add("SOURCE_POLICY_CONFIGURED_NETWORK_GROUPS_UNMET")
            }
            if (sourcePolicyFailures.isNotEmpty())
                return result(ResultStatus.UNVERIFIED, sourcePolicyFailures + transportFailures, proofStatus = ResultStatus.VERIFIED)

            val sourceDigest = sourceProvenanceDigest(planned, sourceMap, responses)
            val runUsage = control.usage()
            val verifiedRecord = VerifiedRunRecord.issue(
                chain = chain,
                trustAnchorId = request.anchor.anchorId,
                trustAnchorHash = sha256(request.anchor.payload),
                previous = request.current,
                candidate = candidate,
                evidenceDigest = digest,
                sourceProvenanceDigest = sourceDigest,
                usage = runUsage
            )

            when (plugin.descriptor.checkpointComparator.compare(request.current, candidate)) {
                CheckpointOrder.AFTER -> result(ResultStatus.VERIFIED, assessment.reasons + transportFailures.map { "WARN:$it" },
                    VerifiedCheckpointUpdate.issue(chain, request.current, candidate, digest), ResultStatus.VERIFIED, verifiedRecord)
                CheckpointOrder.EQUAL -> if (candidate.blockId == request.current.blockId)
                    result(ResultStatus.VERIFIED, assessment.reasons + transportFailures.map { "WARN:$it" } + "CHECKPOINT_ALREADY_CURRENT",
                        proofStatus = ResultStatus.VERIFIED, verifiedRecord = verifiedRecord)
                else result(ResultStatus.MISMATCH, listOf("EQUAL_POSITION_BLOCK_ID_MISMATCH"), proofStatus = ResultStatus.VERIFIED)
                CheckpointOrder.BEFORE -> result(ResultStatus.MISMATCH, listOf("CHECKPOINT_ROLLBACK_REJECTED"), proofStatus = ResultStatus.VERIFIED)
                CheckpointOrder.INCOMPARABLE -> result(ResultStatus.UNVERIFIED, listOf("CHECKPOINT_ORDER_UNAVAILABLE"), proofStatus = ResultStatus.VERIFIED)
            }
        } catch (e: RunLimitException) {
            val status = when {
                e.reason.contains("MISMATCH") || e.reason.contains("CONFLICT") -> ResultStatus.MISMATCH
                e.reason.startsWith("RUN_") && e.reason.contains("LIMIT") -> ResultStatus.ERROR
                else -> ResultStatus.UNVERIFIED
            }
            result(status, listOf(e.reason))
        } catch (e: Exception) {
            result(ResultStatus.UNVERIFIED, listOf("VERIFICATION_UNAVAILABLE:${e.javaClass.simpleName}"))
        }
    }

    private fun safeAdd(a: Long, b: Long): Long {
        if (b < 0 || a > Long.MAX_VALUE - b) throw RunLimitException("RUN_BYTE_ACCOUNTING_OVERFLOW")
        return a + b
    }

    private fun sourceProvenanceDigest(
        planned: List<EvidenceRequest>,
        sources: Map<String, SourceDescriptor>,
        responses: List<EvidenceResponse>
    ): String {
        val responseCounts = responses.groupingBy { it.sourceId }.eachCount()
        val requestCounts = planned.groupingBy { it.sourceId }.eachCount()
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(1)
            val usedIds = requestCounts.keys.sorted()
            out.writeInt(usedIds.size)
            usedIds.forEach { id ->
                val descriptor = sources.getValue(id)
                writeProvenanceText(out, id)
                writeProvenanceNullable(out, descriptor.identity.operatorId)
                writeProvenanceNullable(out, descriptor.identity.networkGroup)
                writeProvenanceText(out, descriptor.identity.assurance.name)
                writeProvenanceText(out, descriptor.routeKind)
                out.writeInt(requestCounts.getValue(id))
                out.writeInt(responseCounts[id] ?: 0)
            }
        }
        return sha256(buffer.toByteArray())
    }

    private fun writeProvenanceText(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= 4096) { "SOURCE_PROVENANCE_FIELD_TOO_LARGE" }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun writeProvenanceNullable(out: DataOutputStream, value: String?) {
        out.writeBoolean(value != null)
        if (value != null) writeProvenanceText(out, value)
    }

    companion object { const val MAX_SOURCES_PER_RUN = 32 }
}
