package org.publicphoneverifier.android

import bitcoin.BitcoinMobilePlugin
import core.ChainCheckpoint
import core.IdentityAssurance
import core.RunBudget
import core.SourceDescriptor
import core.SourceIdentity
import core.TrustAnchor
import java.net.URI

/** Creates the reviewed two-source Bitcoin mainnet profile used by the profile runtime. */
internal object BitcoinProfileFactory {
    private data class Provider(val host: String, val operator: String, val sourceId: String)

    private val providers = mapOf(
        "mempool.space" to Provider("mempool.space", "mempool.space", "bitcoin-mempool-mainnet"),
        "blockstream.info" to Provider("blockstream.info", "blockstream.info", "bitcoin-blockstream-mainnet")
    )

    fun create(settings: BitcoinSettings): MobileNodeProfile {
        require(settings.sources.size == 2) { "TWO_BITCOIN_SOURCES_REQUIRED" }
        val resolved = settings.sources.map { raw ->
            val uri = URI(raw.trim().trimEnd('/'))
            require(uri.scheme.equals("https", true) && uri.userInfo == null && uri.query == null &&
                uri.fragment == null && (uri.port == -1 || uri.port == 443) && uri.rawPath == "/api") {
                "BITCOIN_REVIEWED_ESPLORA_ENDPOINT_REQUIRED"
            }
            val provider = providers[uri.host?.lowercase()] ?: error("BITCOIN_ESPLORA_PROVIDER_NOT_IN_APP_REGISTRY")
            provider to "https://${provider.host}/api"
        }
        require(resolved.map { it.first.host }.distinct().size == 2) { "TWO_DISTINCT_BITCOIN_PROVIDERS_REQUIRED" }
        val chain = BitcoinMobilePlugin.CHAIN
        val checkpoint = ChainCheckpoint(chain, settings.checkpoint.height.toString(), settings.checkpoint.hash.lowercase())
        val sources = resolved.map { (provider, route) ->
            SourceDescriptor(
                SourceIdentity(provider.sourceId, provider.operator, "bitcoin-mainnet", IdentityAssurance.CONFIGURED_REGISTRY),
                route,
                BitcoinMobilePlugin.ROUTE_KIND
            )
        }
        val budget = RunBudget(
            maxRequests = 256,
            maxAttempts = 512,
            maxResponseBytes = 2_000_000,
            maxTotalReceivedBytes = 2_000_000,
            maxTotalSentBytes = 0,
            deadlineMillis = 300_000
        )
        return MobileNodeProfile(
            NodeProfileStore.profileId(chain),
            TrustAnchor(chain, checkpoint, "user-confirmed-bitcoin-pow-checkpoint-v1", BitcoinMobilePlugin.trustFormatPayload()),
            checkpoint,
            sources,
            budget,
            trustConfirmed = false
        )
    }
}
