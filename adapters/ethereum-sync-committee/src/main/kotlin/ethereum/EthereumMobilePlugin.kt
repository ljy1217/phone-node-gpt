package ethereum

import core.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Ethereum light-client workflow connected to MobileVerifier's bounded evidence gateway. */
class EthereumMobilePlugin(
    private val maxTotalResponseBytes: Long = HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()
) : EvidenceWorkflowPlugin {
    override val descriptor = ChainDescriptor(
        CHAIN,
        CheckpointComparator { previous, candidate ->
            if (previous.chain != CHAIN || candidate.chain != CHAIN) CheckpointOrder.INCOMPARABLE
            else {
                val a = previous.position.toLongOrNull()
                val b = candidate.position.toLongOrNull()
                if (a == null || b == null) CheckpointOrder.INCOMPARABLE
                else when { b < a -> CheckpointOrder.BEFORE; b > a -> CheckpointOrder.AFTER; else -> CheckpointOrder.EQUAL }
            }
        },
        SourcePolicy(minSuccessfulSources = 2, minConfiguredOperatorGroups = 2, minConfiguredNetworkGroups = 2)
    )

    init { require(maxTotalResponseBytes in 1..HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()) }

    /** The staged workflow generates requests from the prior response; there is no safe static plan. */
    override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>): List<EvidenceRequest> = emptyList()

    override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
        PluginAssessment(ResultStatus.ERROR, reasons = listOf("ETHEREUM_STAGED_WORKFLOW_REQUIRED"))

    override fun assessWithTransport(
        anchor: TrustAnchor,
        current: ChainCheckpoint,
        sources: List<SourceDescriptor>,
        exchange: EvidenceExchange,
        control: RunControl
    ): PluginAssessment = try {
        require(anchor.chain == CHAIN && current.chain == CHAIN) { "ETHEREUM_CHAIN_NETWORK_MISMATCH" }
        require(anchor.checkpoint.blockId == current.blockId || current.position.toLong() >= anchor.checkpoint.position.toLong()) {
            "ETHEREUM_CURRENT_BEFORE_TRUST_ANCHOR"
        }
        require(sources.size >= 2) { "TWO_BEACON_SOURCES_REQUIRED" }
        val apiSources = sources.map { source ->
            require(source.routeKind == "beacon-api") { "ETHEREUM_BEACON_ROUTE_KIND_REQUIRED" }
            val operator = source.identity.operatorId ?: error("ETHEREUM_OPERATOR_ID_REQUIRED")
            BeaconApiSource(source.route, operator)
        }
        val anchorSlot = anchor.checkpoint.position.toLongOrNull() ?: error("ETHEREUM_ANCHOR_SLOT_INVALID")
        val currentSlot = current.position.toLongOrNull() ?: error("ETHEREUM_CURRENT_SLOT_INVALID")
        require(anchorSlot >= 0 && currentSlot >= anchorSlot) { "ETHEREUM_CHECKPOINT_SLOT_INVALID" }
        require(anchor.checkpoint.blockId.equals(current.blockId, true) || currentSlot > anchorSlot) {
            "ETHEREUM_CURRENT_CHECKPOINT_CONFLICT"
        }
        val anchorPeriod = anchor.payload.toLongPayload("ETHEREUM_ANCHOR_PERIOD_INVALID")
        require(EthereumLightClientConfig(apiSources, decodeRoot(anchor.checkpoint.blockId), anchorPeriod)
            .periodAt(anchorSlot) == anchorPeriod) { "ETHEREUM_ANCHOR_PERIOD_SLOT_MISMATCH" }
        val config = EthereumLightClientConfig(
            apiSources,
            decodeRoot(anchor.checkpoint.blockId),
            anchorPeriod,
            maxTotalResponseBytes = maxTotalResponseBytes
        )
        val sourceByHost = sources.associateBy { URI(it.route).host.lowercase() }
        val beaconTransport = BeaconHttpTransport { url, beaconControl, maxBytes ->
            beaconControl.check()
            control.checkActive()
            val target = URI(url)
            require(target.scheme.equals("https", true) && target.userInfo == null && target.fragment == null) {
                "ETHEREUM_REQUEST_URL_INVALID"
            }
            val source = sourceByHost[target.host.lowercase()] ?: error("ETHEREUM_REQUEST_HOST_NOT_CONFIGURED")
            val base = URI(source.route.trimEnd('/') + "/")
            require(target.port == base.port && target.rawPath.startsWith(base.rawPath)) { "ETHEREUM_REQUEST_ROUTE_ESCAPE" }
            val path = target.rawPath.removePrefix(base.rawPath)
            val operation = path + (target.rawQuery?.let { "?$it" } ?: "")
            val response = exchange.get(source.identity.sourceId, operation,
                minOf(maxBytes.toLong(), config.maxTotalResponseBytes))
            beaconControl.check()
            control.checkActive()
            BeaconHttpResponse(response.statusCode ?: 200, response.body, response.payloadBytesReceived.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        val candidate = EthereumLiveLightClient(config, beaconTransport).sync()
        control.checkActive()
        val root = candidate.finalizedRoot.removePrefix("0x").lowercase()
        require(root.matches(Regex("[0-9a-f]{64}")) && candidate.slot > currentSlot) { "ETHEREUM_FINALITY_NOT_FORWARD" }
        val next = ChainCheckpoint(CHAIN, candidate.slot.toString(), root,
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(candidate.period).array())
        PluginAssessment(ResultStatus.VERIFIED, next, candidate.evidenceDigest, listOf("ETHEREUM_BLS_FINALITY_AND_TWO_SOURCE_ROOTS_VERIFIED"))
    } catch (limit: RunLimitException) {
        throw limit
    } catch (t: Exception) {
        val detail = t.message ?: t.javaClass.simpleName
        val status = if (detail.contains("MISMATCH") || detail.contains("CONFLICT")) ResultStatus.MISMATCH else ResultStatus.UNVERIFIED
        PluginAssessment(status, reasons = listOf(detail.take(256)))
    }

    private fun ByteArray.toLongPayload(error: String): Long {
        require(size == 8) { error }
        return ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN).long.also { require(it >= 0) { error } }
    }

    private fun decodeRoot(value: String): ByteArray {
        val hex = value.removePrefix("0x")
        require(hex.matches(Regex("[0-9a-fA-F]{64}"))) { "ETHEREUM_CHECKPOINT_ROOT_INVALID" }
        return hexBytes(hex)
    }

    companion object { val CHAIN = ChainRef("ethereum-mainnet", "mainnet") }
}
