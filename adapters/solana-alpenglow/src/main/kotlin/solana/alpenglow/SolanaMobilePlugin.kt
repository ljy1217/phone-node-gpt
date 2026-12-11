package solana.alpenglow

import com.google.gson.JsonParser
import core.*
import java.net.URI

/** Runs the existing Alpenglow verifier through MobileVerifier's bounded Android evidence gateway. */
class SolanaMobilePlugin : EvidenceWorkflowPlugin {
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
        // Cryptographic source comparison and rank-map pinning happen inside this plugin.
        SourcePolicy(minSuccessfulSources = 2)
    )

    override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) = emptyList<EvidenceRequest>()

    override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
        PluginAssessment(ResultStatus.ERROR, reasons = listOf("SOLANA_STAGED_WORKFLOW_REQUIRED"))

    override fun assessWithTransport(
        anchor: TrustAnchor,
        current: ChainCheckpoint,
        sources: List<SourceDescriptor>,
        exchange: EvidenceExchange,
        control: RunControl
    ): PluginAssessment = try {
        require(anchor.chain == CHAIN && current.chain == CHAIN) { "SOLANA_CHAIN_NETWORK_MISMATCH" }
        val height = current.position.toLongOrNull() ?: error("SOLANA_CHECKPOINT_SLOT_INVALID")
        require(height >= 0 && current.blockId.matches(Regex("[1-9A-HJ-NP-Za-km-z]{32,44}"))) {
            "SOLANA_CHECKPOINT_INVALID"
        }
        require(sources.size == 4) { "FOUR_SOLANA_EVIDENCE_SOURCES_REQUIRED" }
        val certificateSources = sources.filter { it.routeKind == CERTIFICATE_ROUTE }
        val rankMapSources = sources.filter { it.routeKind == RANKMAP_ROUTE }
        require(certificateSources.size == 2 && rankMapSources.size == 2) { "SOLANA_SOURCE_ROLES_INVALID" }
        val routes = sources.associate { source ->
            val uri = URI(source.route.trim().trimEnd('/'))
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port == 443)) {
                "SOLANA_SOURCE_URL_INVALID"
            }
            source.identity.sourceId to uri
        }
        require(certificateSources.map { routes.getValue(it.identity.sourceId).host.lowercase() }.distinct().size == 2) {
            "TWO_DISTINCT_SOLANA_CERTIFICATE_HOSTS_REQUIRED"
        }
        require(rankMapSources.map { routes.getValue(it.identity.sourceId).host.lowercase() }.distinct().size == 2) {
            "TWO_DISTINCT_SOLANA_RANKMAP_HOSTS_REQUIRED"
        }
        val trustPin = parseTrustPin(anchor.payload)
        val cluster = when (CHAIN.networkId) { "mainnet-beta" -> "mainnet-beta"; "devnet" -> "devnet"; else -> error("SOLANA_CLUSTER_UNSUPPORTED") }
        val adapterConfig = SolanaAlpenglowConfig(
            certificateSources = certificateSources.map { it.route.trimEnd('/') },
            rankMapSources = rankMapSources.map { it.route.trimEnd('/') },
            expectedCluster = cluster,
            trustedRankMapAnchor = trustPin,
            timeoutSeconds = 10,
            maxResponseBytes = 512_000,
            dataLimitBytes = minOf(2_000_000L, 1_800_000L)
        )
        val sourcesByHost = sources.groupBy { routes.getValue(it.identity.sourceId).host.lowercase() }
        val transport = object : RpcJsonTransport {
                override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = dispatch(url, null, maxBytes)
                override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = dispatch(url, jsonBody, maxBytes)

                private fun dispatch(url: String, body: String?, maxBytes: Long): RpcResponse {
                    control.checkActive()
                    val target = URI(url).normalize()
                    require(target.scheme.equals("https", true) && target.userInfo == null && target.fragment == null) {
                        "SOLANA_REQUEST_URL_INVALID"
                    }
                    val candidates = sourcesByHost[target.host.lowercase()] ?: error("SOLANA_REQUEST_HOST_NOT_CONFIGURED")
                    val source = candidates.singleOrNull { candidate ->
                        val candidateBase = routes.getValue(candidate.identity.sourceId)
                        val prefix = candidateBase.rawPath.trimEnd('/')
                        candidateBase.port == target.port && (target.rawPath.startsWith("$prefix/") || target.rawPath == prefix) &&
                            when {
                                body != null -> candidate.routeKind == RANKMAP_ROUTE
                                target.rawPath.removePrefix(prefix).startsWith("/voters/") -> candidate.routeKind == RANKMAP_ROUTE
                                else -> candidate.routeKind == CERTIFICATE_ROUTE
                            }
                    } ?: error("SOLANA_REQUEST_ROUTE_NOT_CONFIGURED")
                    val base = routes.getValue(source.identity.sourceId)
                    val prefix = base.rawPath.trimEnd('/')
                    val relative = target.rawPath.removePrefix(prefix).removePrefix("/")
                    val operation = if (relative.isBlank()) "." else relative + (target.rawQuery?.let { "?$it" } ?: "")
                    val response = if (body == null) exchange.get(source.identity.sourceId, operation, maxBytes)
                        else exchange.post(source.identity.sourceId, operation, body.toByteArray(Charsets.UTF_8), maxBytes)
                    control.checkActive()
                    return RpcResponse(response.statusCode ?: 200, response.body,
                        response.payloadBytesReceived, response.payloadBytesSent, response.attempts)
                }
        }
        val adapter = SolanaAlpenglowAdapter(adapterConfig, transport)
        val trust = adapter.refreshTrust(TrustSnapshot(trustPin.epoch, emptyList(), chainIdentifier = trustPin.chainIdentifier))
        control.checkActive()
        val point = adapter.latestFinalized()
        require(point.height > height) { "SOLANA_FINALIZED_SLOT_NOT_FORWARD" }
        val fetched = adapter.fetchEvidence(point)
        val evidence = fetched.evidence as? FinalityEvidence.CommitteeSignatures
            ?: error(fetched.reasons.firstOrNull() ?: "SOLANA_EVIDENCE_MISSING")
        val verified = adapter.evidenceVerifier.assess(evidence, trust, SignatureVerifier { _, _, _, _ -> false })
        val blockHash = evidence.checkpoint.blockHash
        require(verified.checkpoint == evidence.checkpoint && verified.evidenceDigest.isNotBlank() &&
            verified.acceptedWeight > 0 && verified.totalWeight >= verified.acceptedWeight) { "SOLANA_PROOF_NOT_ACCEPTED" }
        PluginAssessment(ResultStatus.VERIFIED,
            ChainCheckpoint(CHAIN, point.height.toString(), blockHash), verified.evidenceDigest,
            listOf("SOLANA_ALPENGLOW_FAST_FINALIZATION_VERIFIED", "TRUST_MAP_USER_PINNED_SOURCE_COMPARISON_ONLY"))
    } catch (limit: RunLimitException) {
        throw limit
    } catch (t: Exception) {
        val reason = (t.message ?: t.javaClass.simpleName).take(256)
        val status = if (reason.contains("MISMATCH") || reason.contains("CONFLICT")) ResultStatus.MISMATCH else ResultStatus.UNVERIFIED
        PluginAssessment(status, reasons = listOf(reason))
    }

    private fun parseTrustPin(payload: ByteArray): RankMapTrustAnchor {
        require(payload.size in 1..1024) { "SOLANA_TRUST_PIN_SIZE_INVALID" }
        val json = JsonParser.parseString(payload.toString(Charsets.UTF_8)).asJsonObject
        require(json.get("format")?.asString == TRUST_FORMAT) { "SOLANA_TRUST_PIN_FORMAT_INVALID" }
        val pin = RankMapTrustAnchor(json.get("epoch").asLong, json.get("chainIdentifier").asString,
            json.get("commitmentHash").asString.lowercase())
        require(pin.chainIdentifier == CHAIN_ID) { "SOLANA_TRUST_PIN_CHAIN_MISMATCH" }
        return pin
    }

    companion object {
        val CHAIN = ChainRef("solana-mainnet", "mainnet-beta")
        const val CHAIN_ID = "solana:mainnet-beta"
        const val CERTIFICATE_ROUTE = "solana-alpenglow-certificate"
        const val RANKMAP_ROUTE = "solana-alpenglow-rankmap"
        const val TRUST_FORMAT = "solana-alpenglow-rankmap-pin-v1"

        fun trustPinPayload(epoch: Long, commitmentHash: String): ByteArray {
            require(epoch >= 0 && commitmentHash.matches(Regex("[0-9a-f]{64}"))) { "SOLANA_TRUST_PIN_INVALID" }
            return "{\"format\":\"$TRUST_FORMAT\",\"epoch\":$epoch,\"chainIdentifier\":\"$CHAIN_ID\",\"commitmentHash\":\"$commitmentHash\"}"
                .toByteArray(Charsets.UTF_8)
        }
    }
}
