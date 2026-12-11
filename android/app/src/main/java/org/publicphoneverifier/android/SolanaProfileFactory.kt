package org.publicphoneverifier.android

import core.ChainCheckpoint
import core.IdentityAssurance
import core.RunBudget
import core.SourceDescriptor
import core.SourceIdentity
import core.TrustAnchor
import solana.alpenglow.SolanaMobilePlugin
import java.net.URI
import java.math.BigInteger

internal data class SolanaSettings(
    val certificateSources: List<String>,
    val rankMapSources: List<String>,
    val checkpointSlot: Long,
    val checkpointBlockId: String,
    val trustedEpoch: Long,
    val trustedRankMapHash: String
)

/** Builds a mainnet profile only from explicit source routes and a separately pinned rank-map hash. */
internal object SolanaProfileFactory {
    fun create(settings: SolanaSettings): MobileNodeProfile {
        require(settings.certificateSources.size == 2 && settings.rankMapSources.size == 2) { "FOUR_SOLANA_SOURCES_REQUIRED" }
        require(settings.checkpointSlot >= 0 && settings.trustedEpoch >= 0) { "SOLANA_CHECKPOINT_OR_EPOCH_INVALID" }
        val blockId = settings.checkpointBlockId.trim()
        require(decodedBase58Length(blockId) == 32) { "SOLANA_CHECKPOINT_BLOCK_ID_INVALID" }
        require(settings.trustedRankMapHash.matches(Regex("[0-9a-fA-F]{64}"))) { "SOLANA_RANKMAP_HASH_INVALID" }
        val certs = settings.certificateSources.map { normalize(it, certificate = true) }
        val maps = settings.rankMapSources.map { normalize(it, certificate = false) }
        require(certs.map { URI(it).host.lowercase() }.distinct().size == 2) { "TWO_DISTINCT_SOLANA_CERTIFICATE_HOSTS_REQUIRED" }
        require(maps.map { URI(it).host.lowercase() }.distinct().size == 2) { "TWO_DISTINCT_SOLANA_RANKMAP_HOSTS_REQUIRED" }
        require(maps.any { it.contains("mainnet-beta", true) }) { "SOLANA_MAINNET_RANKMAP_SOURCE_REQUIRED" }

        val chain = SolanaMobilePlugin.CHAIN
        val checkpoint = ChainCheckpoint(chain, settings.checkpointSlot.toString(), blockId)
        val sources = certs.mapIndexed { index, route -> source("solana-cert-$index", route, SolanaMobilePlugin.CERTIFICATE_ROUTE) } +
            maps.mapIndexed { index, route -> source("solana-rankmap-$index", route, SolanaMobilePlugin.RANKMAP_ROUTE) }
        val budget = RunBudget(
            maxRequests = 32,
            maxAttempts = 64,
            maxResponseBytes = 512_000,
            maxTotalReceivedBytes = 1_800_000,
            maxTotalSentBytes = 64_000,
            deadlineMillis = 180_000
        )
        return MobileNodeProfile(
            NodeProfileStore.profileId(chain),
            TrustAnchor(chain, checkpoint, "user-pinned-solana-rankmap-v1",
                SolanaMobilePlugin.trustPinPayload(settings.trustedEpoch, settings.trustedRankMapHash.lowercase())),
            checkpoint, sources, budget, trustConfirmed = false
        )
    }

    private fun source(id: String, route: String, kind: String): SourceDescriptor {
        val host = URI(route).host.lowercase()
        return SourceDescriptor(
            SourceIdentity(id, host, "solana-mainnet-beta", IdentityAssurance.USER_DECLARED), route, kind
        )
    }

    private fun normalize(raw: String, certificate: Boolean): String {
        val uri = URI(raw.trim().trimEnd('/'))
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port == 443)) { "SOLANA_SOURCE_HTTPS_URL_REQUIRED" }
        val path = uri.rawPath.orEmpty()
        if (certificate) require(path.contains("alpenglow", true)) { "SOLANA_CERTIFICATE_FEED_PATH_REQUIRED" }
        else require(path.contains("alpenglow", true) || uri.host.contains("mainnet-beta", true)) {
            "SOLANA_RANKMAP_SOURCE_KIND_UNRECOGNIZED"
        }
        return uri.toASCIIString()
    }

    private fun decodedBase58Length(value: String): Int = runCatching {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger.ZERO
        value.forEach { char ->
            val digit = alphabet.indexOf(char)
            require(digit >= 0)
            number = number.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(digit.toLong()))
        }
        val bytes = number.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.size - 1 else it.size }
        value.takeWhile { it == '1' }.length + bytes
    }.getOrDefault(-1)
}
