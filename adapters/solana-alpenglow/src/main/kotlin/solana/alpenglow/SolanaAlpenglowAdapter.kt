package solana.alpenglow

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import core.*
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.min

/** HTTP status and text response shape intentionally stays small and easy to replace in tests. */
data class RpcResponse(
    val status: Int,
    val body: ByteArray,
    /** Body bytes consumed across all physical attempts, including retry error bodies. */
    val responseBytesReceived: Long = body.size.toLong(),
    /** Request body bytes sent across attempts; URL/application metadata is budgeted by the adapter. */
    val requestBytesSent: Long = 0L,
    val attempts: Int = 1
)

fun interface HttpGetTransport {
    fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse
}

class HttpBodyTooLargeException(val maximum: Long) : IOException("HTTP_BODY_TOO_LARGE:$maximum")
class HttpStatusException(val status: Int) : IOException("HTTP_STATUS:$status")
private const val MAX_HTTP_ATTEMPTS = 4L

/** Android-safe GET transport: HttpURLConnection only, redirects disabled, manual bounded reads. */
class UrlGetTransport(
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) }
) : RpcJsonTransport {
    override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = request(url, "GET", null, timeoutSeconds, maxBytes)

    override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse =
        request(url, "POST", jsonBody.toByteArray(Charsets.UTF_8), timeoutSeconds, maxBytes)

    private fun request(url: String, method: String, body: ByteArray?, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
        require(timeoutSeconds in 1..300) { "INVALID_TIMEOUT_SECONDS" }
        require(maxBytes in 1..Int.MAX_VALUE.toLong()) { "INVALID_RESPONSE_LIMIT" }
        val uri = URI(url)
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "HTTPS_URL_REQUIRED"
        }
        val deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds)
        var retry = 0
        var totalReceived = 0L
        var totalSentBody = 0L
        var attempts = 0
        while (true) {
            checkActive(deadlineNanos)
            val response = requestOnce(url, method, body, timeoutSeconds, maxBytes - totalReceived, deadlineNanos)
            attempts++
            totalReceived = Math.addExact(totalReceived, response.responseBytesReceived)
            totalSentBody = Math.addExact(totalSentBody, response.requestBytesSent)
            if (totalReceived > maxBytes) throw HttpBodyTooLargeException(maxBytes)
            if ((response.status == 429 || response.status == 503) && retry < MAX_HTTP_ATTEMPTS - 1) {
                val delayMillis = 1_000L shl retry
                retry++
                val remainingMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remainingMillis <= delayMillis) throw java.net.SocketTimeoutException("HTTP_TOTAL_DEADLINE_EXCEEDED")
                try { sleepMillis(delayMillis) } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("HTTP_RETRY_INTERRUPTED", e)
                }
                continue
            }
            return RpcResponse(response.status, response.body, totalReceived, totalSentBody, attempts)
        }
    }

    private fun requestOnce(url: String, method: String, body: ByteArray?, timeoutSeconds: Long, maxBytes: Long,
                            deadlineNanos: Long): RpcResponse {
        checkActive(deadlineNanos)
        val connection = openConnection(URL(url))
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        val timeoutMillis = min(Int.MAX_VALUE.toLong(), timeoutSeconds * 1_000L).toInt()
        connection.connectTimeout = min(timeoutMillis, remainingTimeoutMillis(deadlineNanos))
        connection.requestMethod = method
        connection.setRequestProperty("Accept", "application/json")
        if (body != null) { connection.doOutput = true; connection.setRequestProperty("Content-Type", "application/json") }
        connection.setRequestProperty("User-Agent", "SolanaAlpenglowAdapter/1.0")
        try {
            if (body != null) connection.outputStream.use { it.write(body) }
            connection.connect()
            checkActive(deadlineNanos)
            connection.readTimeout = min(timeoutMillis, remainingTimeoutMillis(deadlineNanos))
            val status = connection.responseCode
            val contentLength = connection.getHeaderFieldLong("Content-Length", -1L)
            if (contentLength > maxBytes) throw HttpBodyTooLargeException(maxBytes)
            val input = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = if (input == null) ByteArray(0) else input.use { readBounded(it, maxBytes, deadlineNanos, connection, timeoutMillis) }
            return RpcResponse(status, bytes, bytes.size.toLong(), body?.size?.toLong() ?: 0L)
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Long, deadlineNanos: Long,
                            connection: HttpURLConnection, configuredTimeoutMillis: Int): ByteArray {
        val out = ByteArrayOutputStream(min(maxBytes, 16_384L).toInt())
        val buffer = ByteArray(8_192)
        var total = 0L
        while (true) {
            checkActive(deadlineNanos)
            connection.readTimeout = min(configuredTimeoutMillis, remainingTimeoutMillis(deadlineNanos))
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - total + 1).toInt())
            checkActive(deadlineNanos)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) throw HttpBodyTooLargeException(maxBytes)
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun remainingTimeoutMillis(deadlineNanos: Long): Int {
        checkActive(deadlineNanos)
        val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remaining <= 0) throw java.net.SocketTimeoutException("HTTP_TOTAL_DEADLINE_EXCEEDED")
        return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
    }

    private fun checkActive(deadlineNanos: Long) {
        if (Thread.currentThread().isInterrupted) throw IOException("HTTP_REQUEST_CANCELLED")
        if (System.nanoTime() >= deadlineNanos) throw java.net.SocketTimeoutException("HTTP_TOTAL_DEADLINE_EXCEEDED")
    }
}

data class SolanaAlpenglowConfig(
    /** Two distinct HTTPS certificate API hosts. Pipe bases end in /solana-data/alpenglow. */
    val certificateSources: List<String>,
    /** At least two HTTPS sources: one JSON-RPC endpoint and one independent rank-map feed. */
    val rankMapSources: List<String>,
    val expectedCluster: String = "mainnet-beta",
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

class SolanaAlpenglowAdapter(
    private val config: SolanaAlpenglowConfig,
    private val http: HttpGetTransport = UrlGetTransport(),
    private val certificateProviders: List<CertificateProvider> = listOf(PipeCertificateProvider()),
    private val rankMapProviders: List<RankMapProvider> = listOf(PipeVotersRankMapProvider(), SolanaRpcRankMapProvider())
) : ChainAdapter {
    override val adapterId = "solana-alpenglow"
    private val chainIdentifier: String =
        if (config.expectedCluster == "devnet") SOLANA_DEVNET_CHAIN_ID else SOLANA_CHAIN_ID
    val evidenceVerifier = SolanaAlpenglowEvidenceVerifier()
    private val lock = Any()
    private var cachedTip: CachedTip? = null
    private var pendingSourceFailure: String? = null
    private var usedBytes = 0L
    private var lastUsage = DataUsage(0, config.dataLimitBytes)

    override fun currentEpoch(): Long = synchronized(lock) {
        failPendingSourceFailure()
        try { loadTip().certificate.epoch } catch (e: CrossSourceMismatch) { throw EvidenceMismatchException(e.reason) }
    }

    override fun latestFinalized(): FinalizedPoint = synchronized(lock) {
        failPendingSourceFailure()
        try { loadTip().point } catch (e: CrossSourceMismatch) { throw EvidenceMismatchException(e.reason) }
    }

    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch = synchronized(lock) {
        val reasons = mutableListOf<String>()
        var rpcSetHash = ""
        try {
            val tip = loadTip()
            if (tip.point != point) return@synchronized EvidenceFetch(null, usage(), listOf("CERTIFICATE_TIP_MISMATCH"), tip.fingerprints)
            val cert = tip.certificate
            if (cert.cluster != null && cert.cluster != config.expectedCluster) return@synchronized EvidenceFetch(null, usage(), listOf("CERTIFICATE_CLUSTER_MISMATCH"), tip.fingerprints)
            if (cert.kind !in setOf("fast-finalization", "finalization", "slow-finalization", "slow-finalisation")) {
                return@synchronized EvidenceFetch(null, usage(), listOf("UNVERIFIED_UNKNOWN_CERTIFICATE_KIND:${cert.kind}"), tip.fingerprints)
            }
            val mapResult = loadCrossCheckedRankMap(cert.epoch, cert.slot)
            rpcSetHash = fingerprintHash((tip.fingerprints + mapResult.fingerprints).distinct())
            val trust = trustSnapshot(mapResult.rankMap)
            val proof = buildProof(cert, mapResult.rankMap)
            val signatures = proof.signers.map { signer ->
                ProofSignature(proof.algorithm, signer.blsPublicKey, proof.message, proof.signature)
            }
            val evidence = FinalityEvidence.CommitteeSignatures(
                checkpoint = point,
                signatures = signatures,
                committeeHash = trust.canonicalHash(),
                rpcSetHash = rpcSetHash,
                chainIdentifier = chainIdentifier
            )
            EvidenceFetch(evidence, usage(), listOf("WARN:TRUST_LEVEL_MULTI_SOURCE_COMPARISON_ONLY"), tip.fingerprints + mapResult.fingerprints)
        } catch (e: CrossSourceMismatch) {
            EvidenceFetch(null, usage(), listOf(e.reason), lastSourceFingerprints)
        } catch (e: UnsupportedCertificate) {
            EvidenceFetch(null, usage(), listOf("UNVERIFIED_CERTIFICATE_KIND:${e.message}"), lastSourceFingerprints)
        } catch (e: Exception) {
            val reason = when (e) {
                is HttpBodyTooLargeException -> "DATA_LIMIT_EXCEEDED"
                is HttpStatusException -> "HTTP_STATUS_${e.status}"
                is DataLimitExceededException -> "DATA_LIMIT_EXCEEDED"
                else -> "EVIDENCE_FETCH_FAILED:${e.javaClass.simpleName}:${e.message ?: "unknown"}"
            }
            EvidenceFetch(null, usage(), listOf(reason), lastSourceFingerprints)
        } finally {
            // A verification run must refresh its tip and rank map on the next invocation.
            cachedTip = null
            lastUsage = usage()
        }
    }

    override fun refreshTrust(current: TrustSnapshot): TrustSnapshot = synchronized(lock) {
        if (!current.chainIdentifier.isNullOrBlank() && current.chainIdentifier != chainIdentifier)
            throw EvidenceMismatchException("CHAIN_IDENTIFIER_MISMATCH")
        pendingSourceFailure = null
        try {
            val tip = loadTip()
            val map = loadCrossCheckedRankMap(tip.certificate.epoch, tip.certificate.slot).rankMap
            val trust = trustSnapshot(map)
            cachedTip = null
            lastUsage = usage()
            trust
        } catch (e: CrossSourceMismatch) {
            // Certificate/index disagreement must reach the core verification result as
            // an unverified mismatch. Rank-map disagreement remains a refresh failure.
            if (e.reason != "CERTIFICATE_INDEX_CERTIFICATE_MISMATCH") throw e
            pendingSourceFailure = e.reason
            cachedTip = null
            current
        }
    }

    override fun dataUsage(): DataUsage = synchronized(lock) { lastUsage }

    private var lastSourceFingerprints: List<String> = emptyList()

    private fun loadTip(): CachedTip {
        cachedTip?.let { return it }
        usedBytes = 0L
        // A certificate tip and its proof must agree across every configured host.
        // A single responder or silent fallback cannot produce a candidate checkpoint.
        val pointers = config.certificateSources.map { source ->
            val provider = certificateProviders.firstOrNull { it.supports(source) }
                ?: throw IllegalArgumentException("NO_CERTIFICATE_PROVIDER_FOR_SOURCE")
            val pointer = provider.latestFinalized(source) { url -> fetchText(url) }
            source to (provider to pointer)
        }
        val firstPointer = pointers.first().second.second
        if (pointers.any { (_, providerAndPointer) ->
                val other = providerAndPointer.second
                other.slot != firstPointer.slot || !other.blockId.equals(firstPointer.blockId, true) ||
                    (other.cluster != null && firstPointer.cluster != null && other.cluster != firstPointer.cluster)
            }) throw CrossSourceMismatch("CERTIFICATE_SOURCE_MISMATCH")
        val observations = pointers.map { (source, providerAndPointer) ->
            val provider = providerAndPointer.first
            val pointer = providerAndPointer.second
            if (pointer.cluster != null && pointer.cluster != config.expectedCluster)
                throw CrossSourceMismatch("CERTIFICATE_CLUSTER_MISMATCH")
            val certificate = provider.fetch(source, pointer.slot) { url -> fetchText(url) }
            if (certificate.cluster != null && certificate.cluster != config.expectedCluster)
                throw CrossSourceMismatch("CERTIFICATE_CLUSTER_MISMATCH")
            if (certificate.slot != pointer.slot || !certificate.blockId.equals(pointer.blockId, true))
                throw CrossSourceMismatch("CERTIFICATE_INDEX_CERTIFICATE_MISMATCH")
            source to certificate
        }
        val chosen = observations.first()
        val certificate = chosen.second
        if (observations.any { !sameCertificate(certificate, it.second) })
            throw CrossSourceMismatch("CERTIFICATE_SOURCE_MISMATCH")
        val point = FinalizedPoint(certificate.slot, certificate.blockId)
        val tip = CachedTip(chosen.first, point, certificate, observations.map { fingerprint(it.first) }.distinct().sorted())
        lastSourceFingerprints = tip.fingerprints
        cachedTip = tip
        return tip
    }

    private fun sameCertificate(a: AlpenglowCertificate, b: AlpenglowCertificate): Boolean {
        if (a.cluster != b.cluster || a.slot != b.slot || a.epoch != b.epoch ||
            !a.blockId.equals(b.blockId, true) || a.shredVersion != b.shredVersion ||
            a.kind != b.kind || a.footerSlot != b.footerSlot) return false
        fun aggregates(c: AlpenglowCertificate) = c.aggregates.map {
            "${it.votes}|${it.signature.hex()}|${it.bitmap.hex()}"
        }.sorted()
        return aggregates(a) == aggregates(b)
    }

    private fun loadCrossCheckedRankMap(epoch: Long, slot: Long): RankMapResult {
        if (config.rankMapSources.map { URI(it).host.lowercase() }.distinct().size < 2)
            throw CrossSourceMismatch("RANK_MAP_SOURCES_NOT_INDEPENDENT")
        val maps = config.rankMapSources.map { source ->
            val provider = rankMapProviders.firstOrNull { it.supports(source) }
                ?: throw IllegalArgumentException("NO_RANKMAP_PROVIDER_FOR_SOURCE")
            source to provider.fetch(source, epoch, slot) { url, body -> fetchText(url, body) }
        }
        if (maps.any { (_, map) -> map.cluster != null && map.cluster != config.expectedCluster })
            throw CrossSourceMismatch("RANK_MAP_CLUSTER_MISMATCH")
        val first = maps.first().second
        val summedStake = first.members.fold(BigInteger.ZERO) { acc, member -> acc + BigInteger.valueOf(member.stake) }
        if (first.epoch != epoch || first.members.size != first.members.map { it.rank }.distinct().size ||
            first.members.map { it.rank }.sorted() != first.members.indices.toList() ||
            first.members.any { it.stake < 0 || it.blsPublicKey.size != 48 || it.votePubkey.isBlank() || it.nodePubkey.isBlank() } ||
            summedStake != BigInteger.valueOf(first.totalStake))
            throw CrossSourceMismatch("RANK_MAP_SHAPE_MISMATCH")
        if (maps.any { !sameRankMap(first, it.second) }) throw CrossSourceMismatch("RANK_MAP_SOURCE_MISMATCH")
        return RankMapResult(first, maps.map { fingerprint(it.first) })
    }

    private fun fetchText(url: String, requestBody: String? = null): String {
        val remaining = config.dataLimitBytes - usedBytes
        if (remaining <= 0) throw DataLimitExceededException()
        val urlBytesPerAttempt = url.toByteArray(Charsets.UTF_8).size.toLong()
        val bodyBytesPerAttempt = requestBody?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
        // Reserve request data for all retry slots before allowing any response body bytes.
        val retryRequestReserve = Math.multiplyExact(urlBytesPerAttempt + bodyBytesPerAttempt, MAX_HTTP_ATTEMPTS)
        val responseBudget = min(config.maxResponseBytes, remaining - retryRequestReserve)
        if (responseBudget <= 0) throw DataLimitExceededException()
        val response = if (requestBody == null) http.get(url, config.timeoutSeconds, responseBudget)
            else (http as? RpcJsonTransport)?.post(url, requestBody, config.timeoutSeconds, responseBudget)
                ?: throw IllegalArgumentException("RANK_MAP_RPC_TRANSPORT_MUST_SUPPORT_POST")
        val attempts = response.attempts.toLong().coerceIn(1L, MAX_HTTP_ATTEMPTS)
        val sentBytes = Math.addExact(
            Math.multiplyExact(urlBytesPerAttempt, attempts),
            maxOf(response.requestBytesSent, Math.multiplyExact(bodyBytesPerAttempt, attempts))
        )
        val receivedBytes = maxOf(response.responseBytesReceived, response.body.size.toLong())
        usedBytes = Math.addExact(usedBytes, Math.addExact(sentBytes, receivedBytes))
        if (usedBytes > config.dataLimitBytes) throw DataLimitExceededException()
        lastUsage = DataUsage(usedBytes, config.dataLimitBytes)
        if (response.status !in 200..299) throw HttpStatusException(response.status)
        return response.body.toString(Charsets.UTF_8)
    }

    private fun usage() = DataUsage(usedBytes, config.dataLimitBytes)

    private fun failPendingSourceFailure() {
        val failure = pendingSourceFailure ?: return
        pendingSourceFailure = null
        throw EvidenceMismatchException(failure)
    }

    private fun trustSnapshot(map: RankMap): TrustSnapshot = TrustSnapshot(
        epoch = map.epoch,
        members = map.members.sortedBy { it.rank }.map { TrustMember(it.rank.toString(), it.blsPublicKey.hex(), it.stake) },
        checkpoint = null,
        chainIdentifier = chainIdentifier
    )

    private fun buildProof(cert: AlpenglowCertificate, map: RankMap): AggregateProof {
        val bitmapProofs = cert.aggregates.map { aggregate -> decodeBitmap(aggregate.bitmap, map.members.size) to aggregate }
        val normalizedKind = cert.kind.lowercase().replace('_', '-')
        if (normalizedKind == "fast-finalization") {
            val selected = bitmapProofs.firstOrNull { normalizeVote(it.second.votes) == "notarize" }
                ?: throw UnsupportedCertificate("FAST_NOTAR_AGGREGATE_MISSING")
            val message = notarMessage(cert.slot, base58Decode(cert.blockId), cert.shredVersion)
            val signerMembers = selected.first.map { map.members[it] }
            return AggregateProof("BLS12-381-AGG:NOTAR", message, selected.second.signature, signerMembers)
        }
        if (normalizedKind in setOf("finalization", "slow-finalization", "slow-finalisation")) {
            val selected = bitmapProofs.firstOrNull { normalizeVote(it.second.votes) == "finalize" }
                ?: throw UnsupportedCertificate("SLOW_FINALIZE_AGGREGATE_MISSING")
            val message = slotMessage(cert.slot, 2, cert.shredVersion)
            val signerMembers = selected.first.map { map.members[it] }
            return AggregateProof("BLS12-381-AGG:FINALIZE", message, selected.second.signature, signerMembers)
        }
        throw UnsupportedCertificate("UNKNOWN_CERTIFICATE_KIND")
    }

    companion object {
        const val SOLANA_CHAIN_ID = "solana:mainnet-beta"
        const val SOLANA_DEVNET_CHAIN_ID = "solana:devnet"
    }
}

private data class CachedTip(val source: String, val point: FinalizedPoint, val certificate: AlpenglowCertificate, val fingerprints: List<String>)
private data class RankMapResult(val rankMap: RankMap, val fingerprints: List<String>)
private data class AggregateProof(val algorithm: String, val message: ByteArray, val signature: ByteArray,
                                  val signers: List<RankMember>)
private class CrossSourceMismatch(val reason: String) : RuntimeException(reason)
private class UnsupportedCertificate(reason: String) : RuntimeException(reason)

/** Strict custom verification on top of the chain-neutral EvidenceVerifier port. */
class SolanaAlpenglowEvidenceVerifier : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence): Boolean = evidence is FinalityEvidence.CommitteeSignatures &&
        evidence.chainIdentifier in setOf(SolanaAlpenglowAdapter.SOLANA_CHAIN_ID, SolanaAlpenglowAdapter.SOLANA_DEVNET_CHAIN_ID)

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment = try {
        assessStrict(evidence, trust)
    } catch (e: EvidenceMismatchException) {
        throw e
    } catch (e: Exception) {
        throw EvidenceMismatchException("CERTIFICATE_VERIFICATION_MISMATCH:${e.message ?: e.javaClass.simpleName}")
    }

    private fun assessStrict(evidence: FinalityEvidence, trust: TrustSnapshot): EvidenceAssessment {
        require(evidence is FinalityEvidence.CommitteeSignatures) { "COMMITTEE_EVIDENCE_REQUIRED" }
        require(trust.chainIdentifier == evidence.chainIdentifier) { "CHAIN_IDENTIFIER_MISMATCH" }
        require(evidence.committeeHash == trust.canonicalHash()) { "RANK_MAP_TRUST_SNAPSHOT_MISMATCH" }
        require(evidence.signatures.isNotEmpty()) { "CERTIFICATE_EMPTY" }
        val ranked = trust.members.mapNotNull { member ->
            member.subject.toIntOrNull()?.let { it to member }
        }.sortedBy { it.first }
        require(ranked.size == trust.members.size && ranked.map { it.first } == ranked.indices.toList()) { "RANK_MAP_SHAPE_INVALID" }
        val byKey = LinkedHashMap<String, Pair<Int, TrustMember>>()
        ranked.forEach { (rank, member) -> byKey.putIfAbsent(member.authorityKeyHex.lowercase(), rank to member) }
        val total = ranked.fold(BigInteger.ZERO) { acc, row -> acc + BigInteger.valueOf(row.second.stakeUnits) }
        require(total > BigInteger.ZERO && ranked.all { it.second.stakeUnits >= 0 }) { "INVALID_RANK_MAP_STAKE" }
        val groups = evidence.signatures.groupBy { it.algorithm }
        val fast = groups["BLS12-381-AGG:NOTAR"]
        if (fast != null && groups.keys == setOf("BLS12-381-AGG:NOTAR")) {
            val state = verifyAggregate(fast, byKey, evidence.checkpoint, expectedTag = 1, requireBlockId = true)
            require(stakeMeetsThreshold(state.stake, total, 4, 5)) { "FAST_FINALIZATION_BELOW_80_PERCENT" }
            val digest = evidenceDigest("multi-source-comparison-only", fast, evidence.committeeHash, evidence.rpcSetHash)
            return EvidenceAssessment(evidence.checkpoint, digest, state.stake.longValueExact(), total.longValueExact(), 4, 5)
        }
        val finalize = groups["BLS12-381-AGG:FINALIZE"]
        if (finalize != null && groups.keys == setOf("BLS12-381-AGG:FINALIZE")) {
            val state = verifyAggregate(finalize, byKey, evidence.checkpoint, expectedTag = 2, requireBlockId = false)
            require(stakeMeetsThreshold(state.stake, total, 3, 5)) { "SLOW_FINALIZATION_BELOW_60_PERCENT" }
            val digest = evidenceDigest("multi-source-comparison-only", finalize, evidence.committeeHash, evidence.rpcSetHash)
            return EvidenceAssessment(evidence.checkpoint, digest, state.stake.longValueExact(), total.longValueExact(), 3, 5)
        }
        throw IllegalArgumentException("UNSUPPORTED_CERTIFICATE_KIND")
    }

    private data class AggregateState(val stake: BigInteger)

    private fun verifyAggregate(signatures: List<ProofSignature>, byKey: Map<String, Pair<Int, TrustMember>>,
                                point: FinalizedPoint, expectedTag: Int, requireBlockId: Boolean): AggregateState {
        require(signatures.isNotEmpty()) { "CERTIFICATE_EMPTY" }
        val message = signatures.first().message
        val signature = signatures.first().signature
        require(signatures.all { it.message.contentEquals(message) && it.signature.contentEquals(signature) }) { "AGGREGATE_COMPONENT_MISMATCH" }
        val payload = decodeVotePayload(message, expectedTag, point, requireBlockId)
        val signerKeys = signatures.map { it.publicKey }
        require(signerKeys.all { it.size == 48 }) { "BLS_PUBLIC_KEY_LENGTH_INVALID" }
        val uniqueKeys = signatures.map { it.publicKey.hex().lowercase() }.distinct()
        require(uniqueKeys.all { it in byKey }) { "UNTRUSTED_BLS_SIGNER" }
        val curve = BLS12_381G1.createCurve()
        val pks = signerKeys.map { bytes ->
            val pointKey = BLS12_381Serialization.decompressG1(bytes, curve)
            require(pointKey.multiply(BLS12_381G1.ORDER).isInfinity) { "BLS_PUBLIC_KEY_NOT_IN_SUBGROUP" }
            pointKey
        }.toTypedArray()
        require(signature.size == 96) { "BLS_SIGNATURE_LENGTH_INVALID" }
        val aggregate = BLS12_381Serialization.decompressG2(signature)
        require(BLS12_381ProofOfPossession.fastAggregateVerify(pks, payload, aggregate)) { "BLS_AGGREGATE_SIGNATURE_INVALID" }
        // Repeated public keys are deliberately counted once. For BLS verification each set bitmap rank
        // remains in pks (matching the aggregate), but a shared key gets only its first rank's stake.
        val signerRanks = signatures.mapNotNull { signature ->
            byKey[signature.publicKey.hex().lowercase()]?.let { (rank, member) ->
                RankMember(rank, "", "", signature.publicKey, member.stakeUnits)
            }
        }
        return AggregateState(acceptedUniqueKeyStake(signerRanks))
    }

    private fun decodeVotePayload(bytes: ByteArray, expectedTag: Int, point: FinalizedPoint, requireBlockId: Boolean): ByteArray {
        val expectedLength = if (requireBlockId) 43 else 11
        require(bytes.size == expectedLength) { "VOTE_PAYLOAD_LENGTH_INVALID" }
        require((bytes[0].toInt() and 255) == expectedTag) { "VOTE_PAYLOAD_TAG_MISMATCH" }
        val slot = ByteBuffer.wrap(bytes, 1, 8).order(ByteOrder.LITTLE_ENDIAN).long
        require(slot == point.height) { "VOTE_PAYLOAD_SLOT_MISMATCH" }
        if (requireBlockId) {
            val blockId = base58Decode(point.blockHash)
            require(blockId.size == 32 && bytes.copyOfRange(9, 41).contentEquals(blockId)) { "VOTE_PAYLOAD_BLOCK_ID_MISMATCH" }
        }
        return bytes
    }
}

private fun evidenceDigest(label: String, values: List<ProofSignature>, committeeHash: String, rpcHash: String): String {
    val raw = values.flatMap { listOf(it.algorithm.toByteArray(), it.publicKey, it.message, it.signature) }
        .fold(ByteArray(0)) { a, b -> a + b }
    return "trust=$label;sha256=" + sha256(raw + committeeHash.toByteArray() + rpcHash.toByteArray())
}
private fun evidenceDigest(label: String, value: ProofSignature, committeeHash: String, rpcHash: String) =
    evidenceDigest(label, listOf(value), committeeHash, rpcHash)

private fun sameRankMap(a: RankMap, b: RankMap): Boolean = a.epoch == b.epoch && a.totalStake == b.totalStake &&
    a.members.size == b.members.size && a.members.zip(b.members).all { (x, y) ->
        x.rank == y.rank && x.votePubkey == y.votePubkey && x.nodePubkey == y.nodePubkey &&
            x.stake == y.stake && x.blsPublicKey.contentEquals(y.blsPublicKey)
    }

private fun decodeBitmap(bitmap: ByteArray, expectedRanks: Int): List<Int> {
    require(bitmap.size >= 3) { "BITMAP_TOO_SHORT" }
    val version = bitmap[0].toInt() and 255
    require(version == 0) { "BITMAP_VERSION_UNSUPPORTED:$version" }
    val count = (bitmap[1].toInt() and 255) or ((bitmap[2].toInt() and 255) shl 8)
    require(count == expectedRanks) { "BITMAP_RANK_COUNT_MISMATCH" }
    val neededBytes = (count + 7) / 8
    require(bitmap.size == 3 + neededBytes) { "BITMAP_LENGTH_MISMATCH" }
    if (count % 8 != 0 && neededBytes > 0) {
        val usedMask = (1 shl (count % 8)) - 1
        require((bitmap.last().toInt() and 255) and usedMask.inv() == 0) { "BITMAP_PADDING_BITS_SET" }
    }
    return (0 until count).filter { rank -> ((bitmap[3 + rank / 8].toInt() and 255) ushr (rank % 8) and 1) == 1 }
}

/** Rank normalization is exposed to make duplicate-rank handling directly testable. */
fun uniqueSignerRanks(ranks: Iterable<Int>, rankCount: Int): List<Int> {
    require(rankCount >= 0)
    return ranks.onEach { require(it in 0 until rankCount) { "SIGNER_RANK_OUT_OF_RANGE" } }.distinct().sorted()
}

internal fun acceptedUniqueKeyStake(signers: List<RankMember>): BigInteger {
    val firstByKey = LinkedHashMap<String, Long>()
    signers.forEach { firstByKey.putIfAbsent(it.blsPublicKey.hex().lowercase(), it.stake) }
    return firstByKey.values.fold(BigInteger.ZERO) { sum, stake -> sum + BigInteger.valueOf(stake) }
}

internal fun stakeMeetsThreshold(signed: BigInteger, total: BigInteger, numerator: Int, denominator: Int): Boolean {
    require(signed >= BigInteger.ZERO && total > BigInteger.ZERO && numerator > 0 && denominator > 0)
    return signed * BigInteger.valueOf(denominator.toLong()) >= total * BigInteger.valueOf(numerator.toLong())
}

private fun rankMemberByRank(map: RankMap, ranks: Iterable<Int>): List<RankMember> {
    val unique = uniqueSignerRanks(ranks, map.members.size)
    return unique.map { map.members[it] }
}

private fun normalizeVote(value: String): String = value.lowercase().replace('-', '_').replace(' ', '_')
    .removeSuffix("_vote").removeSuffix("_cert")

private fun notarMessage(slot: Long, blockId: ByteArray, shredVersion: Int): ByteArray {
    require(blockId.size == 32 && shredVersion in 0..65535)
    return byteArrayOf(1) + le64(slot) + blockId + le16(shredVersion)
}
private fun slotMessage(slot: Long, tag: Int, shredVersion: Int): ByteArray {
    require(tag in 0..255 && shredVersion in 0..65535)
    return byteArrayOf(tag.toByte()) + le64(slot) + le16(shredVersion)
}
private fun le64(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
private fun le16(v: Int) = byteArrayOf((v and 255).toByte(), ((v ushr 8) and 255).toByte())

private fun fingerprint(url: String): String = sha256(url.toByteArray(Charsets.UTF_8))
private fun fingerprintHash(values: List<String>): String = sha256(values.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
private fun hexBytes(text: String): ByteArray {
    val value = text.removePrefix("0x")
    require(value.length % 2 == 0) { "HEX_LENGTH_INVALID" }
    return ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
private fun base58Decode(value: String): ByteArray {
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    var number = BigInteger.ZERO
    for (ch in value) number = number.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(alphabet.indexOf(ch).also { require(it >= 0) { "BASE58_INVALID" } }.toLong()))
    val raw = number.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
    val zeros = value.takeWhile { it == '1' }.length
    return ByteArray(zeros) + raw
}
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private fun JsonObject.string(name: String): String = get(name)?.takeUnless { it.isJsonNull }?.asString ?: error("JSON_FIELD_MISSING:$name")
private fun JsonObject.stringOrNull(name: String): String? = get(name)?.takeUnless { it.isJsonNull }?.asString
private fun JsonObject.long(name: String): Long = get(name)?.takeUnless { it.isJsonNull }?.asLong ?: error("JSON_FIELD_MISSING:$name")
private fun JsonObject.longOrNull(name: String): Long? = get(name)?.takeUnless { it.isJsonNull }?.asLong
private fun JsonObject.int(name: String): Int = get(name)?.takeUnless { it.isJsonNull }?.asInt ?: error("JSON_FIELD_MISSING:$name")
private fun JsonObject.intOrNull(name: String): Int? = get(name)?.takeUnless { it.isJsonNull }?.asInt

/** Kept as an extension to allow explicit JSON-RPC POST test doubles without broadening GET transport. */
private fun HttpGetTransport.getPostNotSupported(request: String, url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
    if (this is RpcJsonTransport) return this.post(url, request, timeoutSeconds, maxBytes)
    throw IllegalArgumentException("RANKMAP_RPC_TRANSPORT_MUST_SUPPORT_POST")
}

interface RpcJsonTransport : HttpGetTransport {
    fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse
}
