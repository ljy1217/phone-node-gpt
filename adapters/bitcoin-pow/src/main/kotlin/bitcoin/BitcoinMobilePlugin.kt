package bitcoin

import core.*
import java.net.URI

/** Connects the Bitcoin header verifier to the same bounded profile runtime used by Ethereum. */
class BitcoinMobilePlugin(
    private val confirmationDepth: Int = 6,
    private val maxHeadersPerRun: Int = 6,
    private val dataLimitBytes: Long = 2_000_000,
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
        SourcePolicy(minSuccessfulSources = 2, minConfiguredOperatorGroups = 2, minConfiguredNetworkGroups = 1)
    )

    init {
        require(confirmationDepth in 1..10_000)
        require(maxHeadersPerRun in 1..2016)
        require(dataLimitBytes in 1..2_000_000)
    }

    override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) = emptyList<EvidenceRequest>()

    override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
        PluginAssessment(ResultStatus.ERROR, reasons = listOf("BITCOIN_STAGED_WORKFLOW_REQUIRED"))

    override fun assessWithTransport(
        anchor: TrustAnchor,
        current: ChainCheckpoint,
        sources: List<SourceDescriptor>,
        exchange: EvidenceExchange,
        control: RunControl
    ): PluginAssessment = try {
        require(anchor.chain == CHAIN && current.chain == CHAIN) { "BITCOIN_CHAIN_NETWORK_MISMATCH" }
        require(anchor.payload.contentEquals(TRUST_FORMAT)) { "BITCOIN_TRUST_FORMAT_UNSUPPORTED" }
        val height = current.position.toLongOrNull() ?: error("BITCOIN_CHECKPOINT_HEIGHT_INVALID")
        require(height >= 0 && current.blockId.matches(Regex("[0-9a-fA-F]{64}"))) { "BITCOIN_CHECKPOINT_INVALID" }
        require(sources.size == 2) { "TWO_BITCOIN_SOURCES_REQUIRED" }
        val sourceById = sources.associateBy { source ->
            require(source.routeKind == ROUTE_KIND) { "BITCOIN_ESPLORA_ROUTE_KIND_REQUIRED" }
            source.identity.sourceId
        }
        require(sourceById.size == 2) { "DUPLICATE_BITCOIN_SOURCE_ID" }
        val sourceRoutes = sources.associate { source ->
            val uri = URI(source.route.trimEnd('/'))
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port == 443)) {
                "BITCOIN_SOURCE_URL_INVALID"
            }
            source.identity.sourceId to uri
        }
        require(sourceRoutes.values.map { it.host.lowercase() }.distinct().size == 2) { "BITCOIN_SOURCE_HOSTS_MUST_BE_DISTINCT" }

        val http = HttpGetTransport { url, timeoutSeconds, maxBytes ->
            control.checkActive()
            val target = URI(url).normalize()
            require(target.scheme.equals("https", true) && target.userInfo == null && target.fragment == null) {
                "BITCOIN_REQUEST_URL_INVALID"
            }
            val entry = sourceRoutes.entries.singleOrNull { (_, base) ->
                target.host.equals(base.host, true) && target.port == base.port &&
                    target.rawPath.startsWith(base.rawPath.trimEnd('/') + "/")
            } ?: error("BITCOIN_REQUEST_HOST_OR_PATH_NOT_CONFIGURED")
            val basePath = entry.value.rawPath.trimEnd('/')
            val operation = target.rawPath.removePrefix(basePath).removePrefix("/") +
                (target.rawQuery?.let { "?$it" } ?: "")
            require(operation.isNotBlank() && !operation.startsWith("/") && !operation.contains("..")) {
                "BITCOIN_REQUEST_OPERATION_INVALID"
            }
            val response = exchange.get(entry.key, operation, maxBytes.coerceAtLeast(1))
            control.checkActive()
            require(response.payloadBytesReceived <= Int.MAX_VALUE) { "BITCOIN_RESPONSE_SIZE_INVALID" }
            RpcResponse(response.statusCode ?: 200, response.body)
        }
        val config = BitcoinLiveConfig(
            sources = sourceRoutes.values.map { it.toASCIIString().trimEnd('/') },
            checkpointHeight = height,
            checkpointHash = current.blockId,
            confirmationDepth = confirmationDepth,
            maxHeadersPerRun = maxHeadersPerRun,
            dataLimitBytes = dataLimitBytes,
            timeoutSeconds = 10
        )
        val adapter = BitcoinLiveAdapter(config, http)
        val point = adapter.latestFinalized()
        control.checkActive()
        val fetched = adapter.fetchEvidence(point)
        val evidence = fetched.evidence ?: error(fetched.reasons.firstOrNull() ?: "BITCOIN_EVIDENCE_MISSING")
        val trust = TrustSnapshot(
            epoch = 0,
            members = emptyList(),
            checkpoint = FinalizedPoint(height, current.blockId.lowercase()),
            chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID
        )
        val assessment = BitcoinWorkHeadersEvidenceVerifier().assess(evidence, trust, SignatureVerifier { _, _, _, _ -> false })
        require(assessment.reasons.isEmpty() && assessment.acceptedWeight == 1L) {
            assessment.reasons.firstOrNull() ?: "BITCOIN_PROOF_NOT_ACCEPTED"
        }
        val checkpoint = assessment.checkpoint
        require(checkpoint.height > height && checkpoint.blockHash.matches(Regex("[0-9a-f]{64}"))) {
            "BITCOIN_CHECKPOINT_NOT_FORWARD"
        }
        PluginAssessment(
            ResultStatus.VERIFIED,
            ChainCheckpoint(CHAIN, checkpoint.height.toString(), checkpoint.blockHash),
            assessment.evidenceDigest,
            listOf("BITCOIN_PROOF_OF_WORK_HEADERS_AND_CONFIRMATION_DEPTH_VERIFIED")
        )
    } catch (limit: RunLimitException) {
        throw limit
    } catch (t: Exception) {
        val reason = (t.message ?: t.javaClass.simpleName).take(256)
        val status = if (reason.contains("MISMATCH") || reason.contains("DISAGREEMENT") || reason.contains("CONFLICT"))
            ResultStatus.MISMATCH else ResultStatus.UNVERIFIED
        PluginAssessment(status, reasons = listOf(reason))
    }

    companion object {
        val CHAIN = ChainRef("bitcoin-mainnet", "mainnet")
        const val ROUTE_KIND = "bitcoin-esplora"
        private val TRUST_FORMAT = "BTC-POW-HEADERS-V1".toByteArray(Charsets.US_ASCII)
        fun trustFormatPayload(): ByteArray = TRUST_FORMAT.copyOf()
    }
}
