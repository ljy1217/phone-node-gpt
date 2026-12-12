package solana.alpenglow

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI

data class SolanaAlpenglowConfig(
    /** Two distinct HTTPS certificate API hosts. Pipe bases end in /solana-data/alpenglow. */
    val certificateSources: List<String>,
    /** At least two HTTPS sources: one JSON-RPC endpoint and one independent rank-map feed. */
    val rankMapSources: List<String>,
    val expectedCluster: String = "mainnet-beta",
    /** Explicit out-of-band trust root; source agreement alone never authenticates a validator set. */
    val trustedRankMapAnchor: RankMapTrustAnchor? = null,
    val timeoutSeconds: Long = 10,
    val maxResponseBytes: Long = 512_000,
    val dataLimitBytes: Long = 2_000_000
) {
    init {
        require(certificateSources.size >= 2) { "TWO_CERTIFICATE_SOURCES_REQUIRED" }
        require(certificateSources.map { URI(it).host.lowercase() }.distinct().size == certificateSources.size) {
            "CERTIFICATE_SOURCE_HOSTS_MUST_BE_DISTINCT"
        }
        require(rankMapSources.size >= 2) { "TWO_RANK_MAP_SOURCES_REQUIRED" }
        require(certificateSources.all(::isHttpsAddress)) { "CERTIFICATE_SOURCE_MUST_BE_HTTPS" }
        require(rankMapSources.all(::isHttpsAddress)) { "RANK_MAP_SOURCE_MUST_BE_HTTPS" }
        require(timeoutSeconds in 1..300 && maxResponseBytes > 0 && dataLimitBytes > 0)
        require(expectedCluster == "mainnet-beta" || expectedCluster == "devnet") { "UNSUPPORTED_CLUSTER" }
        require(rankMapSources.any { addressDeclaresCluster(it, expectedCluster) }) {
            "RANK_MAP_SOURCE_DOES_NOT_IDENTIFY_EXPECTED_CLUSTER:$expectedCluster"
        }
        require((certificateSources + rankMapSources).none { source ->
            val declared = declaredCluster(source)
            declared != null && declared != expectedCluster
        }) { "SOURCE_CLUSTER_MISMATCH:$expectedCluster" }
    }
}

data class RankMapTrustAnchor(val epoch: Long, val chainIdentifier: String, val commitmentHash: String) {
    init {
        require(epoch >= 0) { "RANK_MAP_ANCHOR_EPOCH_INVALID" }
        require(chainIdentifier in setOf(SolanaAlpenglowAdapter.SOLANA_CHAIN_ID, SolanaAlpenglowAdapter.SOLANA_DEVNET_CHAIN_ID)) {
            "RANK_MAP_ANCHOR_CHAIN_INVALID"
        }
        require(commitmentHash.matches(Regex("[0-9a-f]{64}"))) { "RANK_MAP_ANCHOR_HASH_INVALID" }
    }
}

/** Cluster identity comes from the caller's expectedCluster plus an explicit source URL label.
 * Pipe feeds may omit cluster metadata in their JSON payload, so absence is not treated as a
 * different network and no synthetic response field is created.
 */
private fun declaredCluster(value: String): String? = runCatching {
    val uri = URI(value)
    val address = "${uri.host.orEmpty()}/${uri.path.orEmpty()}".lowercase()
    when {
        address.contains("mainnet-beta") -> "mainnet-beta"
        address.contains("devnet") -> "devnet"
        else -> null
    }
}.getOrNull()

private fun addressDeclaresCluster(value: String, expected: String) = declaredCluster(value) == expected

private fun isHttpsAddress(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null
}.getOrDefault(false)

data class CertificatePointer(val slot: Long, val blockId: String, val cluster: String? = null)
data class CertificateAggregate(val votes: String, val signature: ByteArray, val bitmap: ByteArray)
data class AlpenglowCertificate(
    val cluster: String?,
    val slot: Long,
    val epoch: Long,
    val blockId: String,
    val shredVersion: Int,
    val kind: String,
    val footerSlot: Long,
    val aggregates: List<CertificateAggregate>,
    val reportedSignerRanks: List<Int> = emptyList()
)

/** A provider owns only its wire format; the HTTP layer remains injectable and bounded. */
interface CertificateProvider {
    fun supports(source: String): Boolean
    fun latestFinalized(source: String, get: (String) -> String): CertificatePointer
    fun fetch(source: String, slot: Long, get: (String) -> String): AlpenglowCertificate
}

/** Pipe feed format reader. Another provider can be added for getAgBlockFooterCert without core changes. */
class PipeCertificateProvider : CertificateProvider {
    override fun supports(source: String): Boolean = runCatching {
        val uri = URI(source)
        uri.host.contains("pipe.network", ignoreCase = true) || uri.path.contains("/alpenglow")
    }.getOrDefault(false)

    override fun latestFinalized(source: String, get: (String) -> String): CertificatePointer {
        val root = JsonParser.parseString(get(join(source, "index.json"))).asJsonObject
        val cluster = root.stringOrNull("cluster")
        require(cluster == null || cluster == "mainnet-beta" || cluster == "devnet") { "UNEXPECTED_CLUSTER:$cluster" }
        val finalized = root.getAsJsonObject("newest_finalized") ?: throw IllegalArgumentException("PIPE_FINALIZED_TIP_MISSING")
        return CertificatePointer(finalized.long("slot"), finalized.string("block_id"), cluster)
    }

    override fun fetch(source: String, slot: Long, get: (String) -> String): AlpenglowCertificate {
        val root = JsonParser.parseString(get(join(source, "$slot.json?signers=1"))).asJsonObject
        val block = root.getAsJsonObject("block") ?: throw IllegalArgumentException("PIPE_BLOCK_MISSING")
        val final = root.getAsJsonObject("finalization") ?: throw IllegalArgumentException("PIPE_FINALIZATION_MISSING")
        val footerSlot = final.longOrNull("carried_by") ?: root.longOrNull("slot") ?: slot
        val aggregates = parseAggregates(final.get("aggregates"))
        // Some feeds attach the slow-path notarization aggregate beside finalization.
        val notar = root.getAsJsonObject("notarization")
        if (notar != null) {
            val notarAggregates = parseAggregates(notar.get("aggregates"))
            aggregates += notarAggregates
            if (notar.has("aggregate")) aggregates += parseAggregates(notar.get("aggregate"))
            if (notar.has("signature") && notar.has("bitmap")) {
                aggregates += CertificateAggregate(
                    notar.stringOrNull("votes") ?: "notarize",
                    hexBytes(notar.string("signature")), hexBytes(notar.string("bitmap"))
                )
            }
        }
        val kind = final.stringOrNull("kind") ?: "unknown"
        val certBlockId = final.stringOrNull("block_id") ?: block.string("block_id")
        val signerRanks = final.getAsJsonArray("aggregates")?.flatMap { a ->
            a.asJsonObject.getAsJsonArray("signer_list")?.mapNotNull { s -> s.asJsonObject.intOrNull("rank") } ?: emptyList()
        } ?: emptyList()
        return AlpenglowCertificate(
            cluster = root.stringOrNull("cluster"),
            slot = root.long("slot"), epoch = root.long("epoch"), blockId = certBlockId,
            shredVersion = block.intOrNull("shred_version") ?: throw IllegalArgumentException("SHRED_VERSION_MISSING"),
            kind = kind, footerSlot = footerSlot, aggregates = aggregates,
            reportedSignerRanks = signerRanks
        )
    }

    private fun parseAggregates(value: JsonElement?): MutableList<CertificateAggregate> {
        if (value == null || value.isJsonNull) return mutableListOf()
        val list = if (value.isJsonArray) value.asJsonArray.toList() else listOf(value)
        return list.mapNotNull { item ->
            if (!item.isJsonObject) return@mapNotNull null
            val obj = item.asJsonObject
            if (!obj.has("signature") || !obj.has("bitmap")) return@mapNotNull null
            CertificateAggregate(
                votes = obj.stringOrNull("votes") ?: obj.stringOrNull("kind") ?: "unknown",
                signature = hexBytes(obj.string("signature")), bitmap = hexBytes(obj.string("bitmap"))
            )
        }.toMutableList()
    }

    private fun join(base: String, path: String): String = base.trimEnd('/') + "/" + path
}

data class RankMember(val rank: Int, val votePubkey: String, val nodePubkey: String,
                     val blsPublicKey: ByteArray, val stake: Long)
data class RankMap(val epoch: Long, val totalStake: Long, val members: List<RankMember>, val cluster: String? = null)

interface RankMapProvider {
    fun supports(source: String): Boolean
    fun fetch(source: String, epoch: Long, slot: Long, request: (String, String?) -> String): RankMap
}

/** Independent snapshot feed included in the supplied evidence archive. */
class PipeVotersRankMapProvider : RankMapProvider {
    override fun supports(source: String): Boolean = runCatching {
        val uri = URI(source)
        uri.host.contains("pipe.network", true) || uri.path.contains("/alpenglow")
    }.getOrDefault(false)

    override fun fetch(source: String, epoch: Long, slot: Long, fetchText: (String, String?) -> String): RankMap {
        val url = source.trimEnd('/') + "/voters/$epoch.json"
        val root = JsonParser.parseString(fetchText(url, null)).asJsonObject
        val cluster = root.stringOrNull("cluster")
        require(cluster == null || cluster == "mainnet-beta" || cluster == "devnet") { "RANKMAP_CLUSTER_MISMATCH" }
        val rows = root.getAsJsonArray("accounts").map { item ->
            val obj = item.asJsonObject
            RankMember(obj.int("rank"), obj.string("vote"), obj.string("node"), hexBytes(obj.string("bls")), obj.long("stake"))
        }
        return RankMap(root.long("epoch"), root.long("total_stake"), rows, cluster)
    }
}

/** Current official getVatActiveSetRankMap reader. The RPC response itself is not a state proof. */
class SolanaRpcRankMapProvider : RankMapProvider {
    override fun supports(source: String): Boolean = !PipeVotersRankMapProvider().supports(source)

    override fun fetch(source: String, epoch: Long, slot: Long, fetchText: (String, String?) -> String): RankMap {
        val requestBody = """{"jsonrpc":"2.0","id":1,"method":"getVatActiveSetRankMap","params":[$slot,{}]}"""
        val root = JsonParser.parseString(fetchText(source, requestBody)).asJsonObject
        val result = root.getAsJsonObject("result") ?: throw IllegalArgumentException("RANKMAP_RPC_RESULT_MISSING")
        val value = result.get("value")
        require(value != null && !value.isJsonNull) { "RANKMAP_EPOCH_NOT_AVAILABLE" }
        val map = value.asJsonObject
        val rows = map.getAsJsonArray("validators").map { item ->
            val obj = item.asJsonObject
            RankMember(obj.int("rank"), obj.string("votePubkey"), obj.string("nodePubkey"),
                base58Decode(obj.string("blsPubkeyCompressed")), obj.long("stake"))
        }
        val cluster = map.get("cluster")?.takeUnless { it.isJsonNull }?.asString
        require(cluster == null || cluster == "mainnet-beta" || cluster == "devnet") { "RANKMAP_CLUSTER_MISMATCH" }
        return RankMap(map.long("epoch"), map.long("totalStake"), rows, cluster)
    }
}

