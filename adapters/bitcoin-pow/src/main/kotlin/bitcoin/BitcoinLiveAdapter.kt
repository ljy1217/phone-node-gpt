package bitcoin

import core.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

class BitcoinLiveConfig(
    sources: List<String>,
    val checkpointHeight: Long,
    checkpointHash: String,
    val confirmationDepth: Int = 6,
    val maxHeadersPerRun: Int = 2016,
    val dataLimitBytes: Long = 2_000_000,
    val timeoutSeconds: Long = 10
) {
    val sources: List<String> = sources.map { normalizeSource(it) }
    val checkpointHash: String = checkpointHash.lowercase(Locale.ROOT)

    init {
        require(this.sources.size in 2..3) { "TWO_OR_THREE_ESPLORA_SOURCES_REQUIRED" }
        require(this.sources.distinct().size == this.sources.size) { "DUPLICATE_ESPLORA_SOURCE" }
        require(this.sources.map { URI(it).host.lowercase(Locale.ROOT) }.distinct().size == this.sources.size) { "ESPLORA_HOSTS_MUST_BE_DISTINCT" }
        require(checkpointHeight >= 0) { "CHECKPOINT_HEIGHT_INVALID" }
        require(this.checkpointHash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        require(confirmationDepth in 1..10_000) { "CONFIRMATION_DEPTH_INVALID" }
        require(maxHeadersPerRun in 1..2016) { "MAX_HEADERS_PER_RUN_INVALID" }
        require(dataLimitBytes in 1..2_000_000L) { "DATA_LIMIT_INVALID" }
        require(timeoutSeconds in 1..60) { "TIMEOUT_INVALID" }
    }

    companion object {
        private fun normalizeSource(source: String): String {
            val value = source.trim().trimEnd('/')
            val uri = runCatching { URI(value) }.getOrElse { throw IllegalArgumentException("SOURCE_URL_INVALID") }
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank()) { "HTTPS_SOURCE_REQUIRED" }
            require(uri.userInfo == null && uri.query == null && uri.fragment == null) { "SOURCE_URL_COMPONENT_NOT_ALLOWED" }
            require(uri.path.isNullOrEmpty() || uri.path == "/api" || uri.path.endsWith("/api")) { "ESPLORA_API_BASE_REQUIRED" }
            return value
        }
    }
}

class RpcResponse(val status: Int, body: ByteArray) {
    private val immutableBody = body.copyOf()
    val body: ByteArray get() = immutableBody.copyOf()
    val bodySize: Int get() = immutableBody.size
}

fun interface HttpGetTransport {
    fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse
}

/** HTTPS GET implementation with redirect following disabled and a strict response cap. */
object UrlGetTransport : HttpGetTransport {
    private val sharedRequests = SharedRequestManager<RpcResponse>(maxConcurrentRequests = 32, maxInFlightBytes = 8L * 1024 * 1024)

    override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
        require(maxBytes >= 0 && maxBytes < Int.MAX_VALUE) { "RESPONSE_LIMIT_INVALID" }
        val uri = URI(url)
        require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null) { "HTTPS_URL_REQUIRED" }
        val normalizedUrl = uri.normalize().toASCIIString()
        val key = RequestKey("bitcoin", "mainnet", "${uri.host.lowercase(Locale.ROOT)}:${uri.port}", "GET",
            uri.path.substringAfterLast('/').ifBlank { uri.path }, "$normalizedUrl|max=$maxBytes")
        val connectionRef = AtomicReference<HttpURLConnection?>()
        val cancelled = AtomicBoolean(false)
        val lease = sharedRequests.acquire(key, cancelUnderlying = {
            cancelled.set(true)
            connectionRef.getAndSet(null)?.disconnect()
        })
        try {
            return lease.execute(
                checkActive = { checkNotCancelled() },
                remainingMillis = { timeoutSeconds * 1_000L }
            ) {
                getUnshared(normalizedUrl, timeoutSeconds, maxBytes, lease::reserveBytes, connectionRef, cancelled)
            }
        } finally {
            lease.close()
            sharedRequests.clear()
        }
    }

    private fun getUnshared(
        url: String,
        timeoutSeconds: Long,
        maxBytes: Long,
        reserveSharedBytes: (Long) -> Unit,
        connectionRef: AtomicReference<HttpURLConnection?>,
        cancelled: AtomicBoolean
    ): RpcResponse {
        val connection = URL(url).openConnection() as? HttpsURLConnection ?: error("HTTPS_CONNECTION_REQUIRED")
        connectionRef.set(connection)
        if (cancelled.get()) { connection.disconnect(); throw java.io.InterruptedIOException("RUN_CANCELLED") }
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.useCaches = false
        connection.connectTimeout = Math.toIntExact(timeoutSeconds * 1000)
        connection.readTimeout = Math.toIntExact(timeoutSeconds * 1000)
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "text/plain")
        connection.setRequestProperty("User-Agent", "PublicPhoneVerifier/BitcoinHeaders")
        return try {
            checkNotCancelled()
            val status = connection.responseCode
            checkNotCancelled()
            val declaredLength = connection.getHeaderFieldLong("Content-Length", -1L)
            if (declaredLength > maxBytes) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE:$declaredLength")
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = if (stream == null) ByteArray(0) else stream.use { readBounded(it, maxBytes, reserveSharedBytes) }
            RpcResponse(status, body)
        } finally {
            connectionRef.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    internal fun readBounded(stream: InputStream, maxBytes: Long, reserveSharedBytes: (Long) -> Unit = {}): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192).toInt())
        val buffer = ByteArray(8192)
        var remaining = maxBytes + 1
        while (remaining > 0) {
            checkNotCancelled()
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            checkNotCancelled()
            if (read < 0) break
            if (read.toLong() > maxBytes - out.size()) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE")
            reserveSharedBytes(read.toLong())
            out.write(buffer, 0, read)
            remaining -= read
        }
        val result = out.toByteArray()
        if (result.size.toLong() > maxBytes) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE")
        return result
    }

    private fun checkNotCancelled() {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("RUN_CANCELLED")
    }
}

private data class PlannedPoint(val point: FinalizedPoint, val tipHeights: List<Long>, val endpointIndexes: List<Int>)

/** Reads Esplora block-height/header endpoints from 2–3 independent HTTPS sources. */
class BitcoinLiveAdapter(
    private val config: BitcoinLiveConfig,
    private val http: HttpGetTransport = UrlGetTransport,
    private val retrySleeper: (Long) -> Unit = { Thread.sleep(it) },
) : ChainAdapter {
    override val adapterId: String = "bitcoin-pow-mainnet-v1"
    private var usedBytes: Long = 0
    private val usedSources = linkedSetOf<String>()
    private var plan: PlannedPoint? = null

    @Synchronized override fun latestFinalized(): FinalizedPoint {
        resetRun()
        val tips = mutableMapOf<Int, Long>()
        config.sources.indices.forEach { index ->
            runCatching { tips[index] = get(config.sources[index], "/blocks/tip/height").trim().toLong() }
        }
        require(tips.size >= 2) { "TWO_TIP_SOURCES_REQUIRED" }
        val orderedTips = tips.values.sorted()
        val quorumTip = orderedTips[(orderedTips.size - 2).coerceAtLeast(0)]
        val confirmationTarget = quorumTip - config.confirmationDepth + 1
        require(confirmationTarget >= config.checkpointHeight) { "TIP_BEFORE_TRUST_CHECKPOINT" }
        val upper = Math.addExact(config.checkpointHeight, config.maxHeadersPerRun.toLong())
        val targetHeight = minOf(confirmationTarget, upper)
        val hashBySource = mutableMapOf<Int, String>()
        tips.keys.forEach { index -> runCatching { hashBySource[index] = getBlockHash(config.sources[index], targetHeight) } }
        val agreed = quorum(hashBySource, "TARGET_BLOCK_HASH_DISAGREEMENT")
        require(agreed.value.matches(Regex("[0-9a-fA-F]{64}"))) { "TARGET_BLOCK_HASH_INVALID" }
        val selectedTips = agreed.sources.mapNotNull(tips::get)
        require(selectedTips.size >= 2 && selectedTips.minOrNull()!! >= targetHeight + config.confirmationDepth - 1) { "CONFIRMATION_DEPTH_NOT_MET" }
        return FinalizedPoint(targetHeight, agreed.value.lowercase(Locale.ROOT)).also {
            plan = PlannedPoint(it, selectedTips, agreed.sources)
        }
    }

    @Synchronized override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        val reasons = mutableListOf<String>()
        return try {
            val planned = plan ?: throw IllegalStateException("LATEST_FINALIZED_NOT_CALLED")
            require(point == planned.point) { "FINALIZED_POINT_CHANGED" }
            require(point.height > config.checkpointHeight) { "NO_NEW_CONFIRMED_HEADERS" }

            val checkpointHashes = planned.endpointIndexes.associateWith { i -> getBlockHash(config.sources[i], config.checkpointHeight) }
            val checkpointAgreement = quorum(checkpointHashes, "CHECKPOINT_SOURCE_DISAGREEMENT")
            require(checkpointAgreement.value.equals(config.checkpointHash, true)) { "TRUST_CHECKPOINT_MISMATCH" }
            val anchorHeader = getHeaderFromSources(checkpointAgreement.sources, config.checkpointHash)
            require(anchorHeader.hash.equals(config.checkpointHash, true)) { "TRUST_CHECKPOINT_HEADER_HASH_MISMATCH" }
            BitcoinPowVerifier.checkProofOfWork(anchorHeader)

            val forwardHeaders = ArrayList<BitcoinHeader>()
            val retargetContexts = linkedMapOf<Long, ByteArray>()
            var height = config.checkpointHeight + 1
            while (height <= point.height) {
                if (height % BitcoinPowVerifier.RETARGET_INTERVAL == 0L) {
                    val contextHeight = height - BitcoinPowVerifier.RETARGET_INTERVAL
                    val context = getHeaderAtHeight(planned.endpointIndexes, contextHeight)
                    retargetContexts[contextHeight] = context.raw
                }
                val header = getHeaderAtHeight(planned.endpointIndexes, height)
                forwardHeaders += header
                height++
            }
            val allHeaders = listOf(anchorHeader) + forwardHeaders
            val pow = BitcoinPowVerifier.verify(allHeaders.map { it.raw }, config.checkpointHeight,
                config.checkpointHash, retargetContexts)
            require(pow.finalHeader.hash.equals(point.blockHash, true)) { "FINALIZED_HASH_MISMATCH" }
            val meta = BitcoinEvidenceMeta(
                anchorHeight = config.checkpointHeight,
                anchorHash = config.checkpointHash,
                observedTipHeights = planned.tipHeights,
                confirmationDepth = config.confirmationDepth,
                claimedWork = pow.chainWork,
                retargetStartHeaders = retargetContexts
            )
            val fingerprints = planned.endpointIndexes.map { sourceFingerprint(config.sources[it]) }.distinct().sorted()
            val rpcHash = sha256(fingerprints.joinToString("\n"))
            val evidence = FinalityEvidence.WorkHeaders(
                checkpoint = point,
                headers = allHeaders.map { it.raw.copyOf() },
                workTarget = meta.encode(),
                rpcSetHash = rpcHash,
                chainIdentifier = MAINNET_CHAIN_ID
            )
            EvidenceFetch(evidence, DataUsage(usedBytes, config.dataLimitBytes), emptyList(), fingerprints)
        } catch (t: Exception) {
            reasons += (t.message ?: t.javaClass.simpleName)
            EvidenceFetch(null, DataUsage(usedBytes, config.dataLimitBytes), reasons, usedSources.map(::sourceFingerprint).sorted())
        }
    }

    override fun refreshTrust(current: TrustSnapshot): TrustSnapshot = current
    override fun dataUsage(): DataUsage = DataUsage(usedBytes, config.dataLimitBytes)

    private fun resetRun() { usedBytes = 0; usedSources.clear(); plan = null }

    private fun get(source: String, path: String): String {
        checkRunNotCancelled()
        val url = source + path
        usedSources += source
        var attempt = 0
        while (true) {
            usedBytes = Math.addExact(usedBytes, url.toByteArray(Charsets.UTF_8).size.toLong())
            require(usedBytes <= config.dataLimitBytes) { "DATA_LIMIT_EXCEEDED" }
            val available = config.dataLimitBytes - usedBytes
            require(available > 0) { "DATA_LIMIT_EXCEEDED" }
            val response = http.get(url, config.timeoutSeconds, available)
            val body = response.body
            usedBytes = Math.addExact(usedBytes, body.size.toLong())
            require(usedBytes <= config.dataLimitBytes) { "DATA_LIMIT_EXCEEDED" }
            if (response.status == 200) return body.toString(Charsets.UTF_8)
            if (response.status == 429 || response.status == 503) {
                if (attempt < RETRY_DELAYS_MILLIS.size) {
                    pauseBeforeRetry(RETRY_DELAYS_MILLIS[attempt])
                    attempt++
                    continue
                }
                throw IllegalStateException("HTTP_RETRY_EXHAUSTED:${response.status}")
            }
            throw IllegalStateException(if (response.status in 300..399) "HTTP_REDIRECT_REJECTED:${response.status}" else "HTTP_STATUS:${response.status}")
        }
    }

    private fun checkRunNotCancelled() {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("RUN_CANCELLED")
    }

    private fun pauseBeforeRetry(delayMillis: Long) {
        try {
            retrySleeper(delayMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("RUN_CANCELLED").also { it.initCause(e) }
        }
        checkRunNotCancelled()
    }

    private fun getBlockHash(source: String, height: Long): String = get(source, "/block-height/$height").trim().lowercase(Locale.ROOT)

    private fun getHeaderFromSources(indexes: List<Int>, hash: String): BitcoinHeader {
        val headers = indexes.associateWith { i -> get(config.sources[i], "/block/$hash/header").trim().lowercase(Locale.ROOT) }
        return BitcoinHeader.fromHex(quorum(headers, "HEADER_SOURCE_DISAGREEMENT").value)
    }

    private fun getHeaderAtHeight(indexes: List<Int>, height: Long): BitcoinHeader {
        val hashes = indexes.associateWith { i -> getBlockHash(config.sources[i], height) }
        val agreedHashes = quorum(hashes, "BLOCK_HASH_DISAGREEMENT:$height")
        require(agreedHashes.value.matches(Regex("[0-9a-f]{64}"))) { "BLOCK_HASH_INVALID:$height" }
        val headerText = agreedHashes.sources.associateWith { i ->
            get(config.sources[i], "/block/${agreedHashes.value}/header").trim().lowercase(Locale.ROOT)
        }
        val header = BitcoinHeader.fromHex(quorum(headerText, "HEADER_DISAGREEMENT:$height").value)
        require(header.hash == agreedHashes.value) { "HEADER_HASH_DOES_NOT_MATCH_HEIGHT:$height" }
        return header
    }

    private data class Agreement(val value: String, val sources: List<Int>)
    private fun quorum(values: Map<Int, String>, errorCode: String): Agreement {
        val groups = values.entries.groupBy { it.value }.entries.sortedByDescending { it.value.size }
        val best = groups.firstOrNull() ?: throw EvidenceMismatchException(errorCode)
        if (best.value.size < 2 || (groups.size > 1 && groups[1].value.size == best.value.size)) {
            throw EvidenceMismatchException(errorCode)
        }
        return Agreement(best.key, best.value.map { it.key }.sorted())
    }

    companion object {
        private val RETRY_DELAYS_MILLIS = longArrayOf(1_000, 2_000, 4_000)
        const val MAINNET_CHAIN_ID = "bitcoin-mainnet"
        private fun sourceFingerprint(source: String) = sha256(source.lowercase(Locale.ROOT))
        private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

internal data class BitcoinEvidenceMeta(
    val anchorHeight: Long,
    val anchorHash: String,
    val observedTipHeights: List<Long>,
    val confirmationDepth: Int,
    val claimedWork: BigInteger,
    val retargetStartHeaders: Map<Long, ByteArray>
) {
    fun encode(): String {
        val tips = observedTipHeights.joinToString(",")
        val contexts = retargetStartHeaders.entries.sortedBy { it.key }.joinToString(",") {
            "${it.key}=${it.value.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }}"
        }
        return listOf("BTCWORK1", anchorHeight, anchorHash, confirmationDepth, tips,
            claimedWork.toString(16), contexts).joinToString("|")
    }

    companion object {
        fun parse(text: String): BitcoinEvidenceMeta {
            val fields = text.split('|')
            require(fields.size == 7 && fields[0] == "BTCWORK1") { "BITCOIN_EVIDENCE_FORMAT_INVALID" }
            val contexts = if (fields[6].isBlank()) emptyMap() else fields[6].split(',').associate { entry ->
                val parts = entry.split('=', limit = 2)
                require(parts.size == 2) { "RETARGET_CONTEXT_FORMAT_INVALID" }
                parts[0].toLong() to BitcoinHeader.hexToBytes(parts[1])
            }
            return BitcoinEvidenceMeta(fields[1].toLong(), fields[2].lowercase(Locale.ROOT),
                fields[4].split(',').filter { it.isNotBlank() }.map { it.toLong() }, fields[3].toInt(),
                BigInteger(fields[5], 16), contexts)
        }
    }
}

/** Rechecks proof-of-work, difficulty transitions, checkpoint ancestry, confirmation depth, and accumulated work. */
class BitcoinWorkHeadersEvidenceVerifier : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence): Boolean = evidence is FinalityEvidence.WorkHeaders &&
        evidence.chainIdentifier == BitcoinLiveAdapter.MAINNET_CHAIN_ID && evidence.workTarget.startsWith("BTCWORK1|")

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is FinalityEvidence.WorkHeaders) { "BITCOIN_WORK_HEADERS_REQUIRED" }
        val reasons: List<String> = runCatching<List<String>> {
            require(trust.chainIdentifier == BitcoinLiveAdapter.MAINNET_CHAIN_ID) { "BITCOIN_TRUST_CHAIN_ID_REQUIRED" }
            val metadata = BitcoinEvidenceMeta.parse(evidence.workTarget)
            val trusted = trust.checkpoint ?: error("BITCOIN_TRUST_CHECKPOINT_REQUIRED")
            require(trusted.height == metadata.anchorHeight && trusted.blockHash.equals(metadata.anchorHash, true)) { "TRUST_CHECKPOINT_MISMATCH" }
            require(metadata.observedTipHeights.size >= 2) { "TWO_TIP_HEIGHTS_REQUIRED" }
            require(metadata.confirmationDepth > 0) { "CONFIRMATION_DEPTH_INVALID" }
            val safeHeight = metadata.observedTipHeights.minOrNull()!! - metadata.confirmationDepth + 1
            require(evidence.checkpoint.height <= safeHeight) { "CONFIRMATION_DEPTH_NOT_MET" }
            require(evidence.headers.size.toLong() == evidence.checkpoint.height - metadata.anchorHeight + 1) { "HEADER_COUNT_HEIGHT_MISMATCH" }
            val result = BitcoinPowVerifier.verify(evidence.headers, metadata.anchorHeight, metadata.anchorHash, metadata.retargetStartHeaders)
            require(result.finalHeader.hash.equals(evidence.checkpoint.blockHash, true)) { "EVIDENCE_FINAL_HASH_MISMATCH" }
            require(result.chainWork == metadata.claimedWork) { "CUMULATIVE_WORK_MISMATCH" }
            emptyList<String>()
        }.getOrElse { listOf(it.message ?: it.javaClass.simpleName) }
        val digestPrefix = buildString {
            append(evidence.chainIdentifier).append('|').append(evidence.rpcSetHash).append('|')
            append(evidence.workTarget).append('|').append(evidence.checkpoint.height).append('|').append(evidence.checkpoint.blockHash)
        }.toByteArray(Charsets.UTF_8)
        // Preserve the old canonical bytes (prefix || all 80-byte headers) without the
        // quadratic sequence of full-array copies caused by fold { acc + bytes }.
        val digestEngine = MessageDigest.getInstance("SHA-256")
        digestEngine.update(digestPrefix)
        evidence.headers.forEach(digestEngine::update)
        val digest = digestEngine.digest()
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return EvidenceAssessment(evidence.checkpoint, digest,
            acceptedWeight = if (reasons.isEmpty()) 1 else 0, totalWeight = 1, reasons = reasons)
    }
}
