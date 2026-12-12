package org.publicphoneverifier.android

import core.ChainCheckpoint
import core.IdentityAssurance
import core.RunBudget
import core.SourceDescriptor
import core.SourceIdentity
import core.TrustAnchor
import ethereum.EthereumMobilePlugin
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Explicit app registry for public Beacon API operators; user-provided labels are never trusted. */
internal object EthereumProfileFactory {
    data class Provider(val host: String, val operatorId: String, val sourceId: String)

    private val providers = mapOf(
        "ethereum-beacon-api.publicnode.com" to Provider(
            "ethereum-beacon-api.publicnode.com", "publicnode", "ethereum-publicnode-mainnet"
        ),
        "lodestar-mainnet.chainsafe.io" to Provider(
            "lodestar-mainnet.chainsafe.io", "chainsafe", "ethereum-chainsafe-mainnet"
        ),
    )

    fun create(settings: EthereumSettings): MobileNodeProfile {
        require(settings.endpoints.size == 2 && settings.operators.size == 2) { "TWO_BEACON_SOURCES_REQUIRED" }
        require(settings.checkpointSlot >= 0) { "ETHEREUM_CHECKPOINT_SLOT_REQUIRED_FOR_RUNTIME" }
        require(settings.checkpointPeriod >= 0) { "ETHEREUM_CHECKPOINT_PERIOD_INVALID" }
        val root = settings.checkpointRoot.removePrefix("0x").lowercase()
        require(root.matches(Regex("[0-9a-f]{64}"))) { "ETHEREUM_CHECKPOINT_ROOT_INVALID" }
        val resolved = settings.endpoints.zip(settings.operators).map { (endpoint, declaredOperator) ->
            val uri = URI(endpoint.trim().trimEnd('/'))
            require(uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null &&
                uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port == 443) &&
                (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")) { "ETHEREUM_REVIEWED_BEACON_ENDPOINT_REQUIRED" }
            val provider = providers[uri.host?.lowercase()] ?: error("ETHEREUM_BEACON_OPERATOR_NOT_IN_APP_REGISTRY")
            require(declaredOperator.trim().equals(provider.operatorId, ignoreCase = true)) {
                "ETHEREUM_OPERATOR_LABEL_DOES_NOT_MATCH_ENDPOINT"
            }
            provider
        }
        require(resolved.map { it.operatorId }.distinct().size == 2) { "TWO_DISTINCT_BEACON_OPERATORS_REQUIRED" }

        val chain = EthereumMobilePlugin.CHAIN
        val checkpoint = ChainCheckpoint(chain, settings.checkpointSlot.toString(), root)
        val periodPayload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(settings.checkpointPeriod).array()
        val sources = settings.endpoints.zip(resolved).map { (endpoint, provider) ->
            SourceDescriptor(
                SourceIdentity(provider.sourceId, provider.operatorId, "ethereum-mainnet", IdentityAssurance.CONFIGURED_REGISTRY),
                endpoint.trim().trimEnd('/'), "beacon-api"
            )
        }
        val budget = RunBudget(
            maxRequests = 48,
            maxAttempts = 96,
            maxResponseBytes = 20L * 1024 * 1024,
            maxTotalReceivedBytes = 20L * 1024 * 1024,
            maxTotalSentBytes = 0,
            deadlineMillis = 300_000,
        )
        return MobileNodeProfile(
            NodeProfileStore.profileId(chain),
            TrustAnchor(chain, checkpoint, "user-confirmed-ethereum-finalized-root", periodPayload),
            checkpoint, sources, budget, trustConfirmed = false
        )
    }
}
