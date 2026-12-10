package mobile1.worker3

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** One HTTP GET exchange. Implementations must report wire bytes and never follow redirects. */
interface HttpExchange {
    fun get(url: String, acceptGzip: Boolean, connectTimeoutMillis: Int, readTimeoutMillis: Int,
            maxWireBytes: Int, maxDecodedBytes: Int): HttpReply
}

data class HttpReply(val status: Int, val body: ByteArray, val wireBytes: Long,
                     val contentEncoding: String? = null, val elapsedNanos: Long = 0L)

interface HttpExchangeFactory { fun create(): HttpExchange }

data class BoundedResponse(val status: Int, val body: ByteArray, val wireBytes: Long,
                           val attempts: Int, val elapsedNanos: Long, val contentEncoding: String?)

/** Two separately operated Beacon API base URLs supplied by the caller; no service is hosted here. */
data class BeaconEndpointPair(val first: String, val second: String) {
    init {
        val a = URL(first)
        val b = URL(second)
        require(a.protocol == "https" && b.protocol == "https") { "HTTPS_BEACON_ENDPOINTS_REQUIRED" }
        require(a.host.isNotBlank() && b.host.isNotBlank() && !a.host.equals(b.host, ignoreCase = true)) {
            "INDEPENDENT_ENDPOINT_HOSTS_REQUIRED"
        }
        require(a.path.isEmpty() || a.path == "/") { "ENDPOINT_BASE_URL_ONLY" }
        require(b.path.isEmpty() || b.path == "/") { "ENDPOINT_BASE_URL_ONLY" }
    }
    fun url(base: String, route: String): String {
        require(base == first || base == second) { "ENDPOINT_NOT_IN_PAIR" }
        require(route.startsWith("/eth/v1/beacon/light_client/")) { "BEACON_ROUTE_REQUIRED" }
        return base.trimEnd('/') + route
    }
}

/** Android API 26 compatible GET client with explicit bounds and only 429/503 retries. */
class BoundedHttpTransport(
    private val factory: HttpExchangeFactory = UrlConnectionExchangeFactory,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val retryDelaysMillis: List<Long> = listOf(1_000L, 2_000L, 4_000L),
    private val connectTimeoutMillis: Int = 5_000,
    private val readTimeoutMillis: Int = 10_000,
    private val maxWireBytes: Int = 2 * 1024 * 1024,
    private val maxDecodedBytes: Int = 4 * 1024 * 1024
) {
    init {
        require(connectTimeoutMillis > 0 && readTimeoutMillis > 0)
        require(maxWireBytes > 0 && maxDecodedBytes > 0)
        require(retryDelaysMillis.size <= 3 && retryDelaysMillis.all { it >= 0 })
    }

    fun get(url: String, acceptGzip: Boolean = false): BoundedResponse {
        val parsedUrl = URL(url)
        require(parsedUrl.protocol.equals("https", ignoreCase = true)) { "HTTPS_REQUIRED" }
        var totalNanos = 0L
        var totalBytes = 0L
        for (attempt in 0..retryDelaysMillis.size) {
            val reply = factory.create().get(url, acceptGzip, connectTimeoutMillis, readTimeoutMillis,
                maxWireBytes, maxDecodedBytes)
            if (reply.wireBytes > maxWireBytes) throw IllegalStateException("RESPONSE_TOO_LARGE:$maxWireBytes")
            if (reply.body.size > maxDecodedBytes) throw IllegalStateException("DECODED_RESPONSE_TOO_LARGE")
            totalNanos += reply.elapsedNanos
            totalBytes += reply.wireBytes
            if (reply.status == 429 || reply.status == 503) {
                if (attempt < retryDelaysMillis.size) {
                    sleeper(retryDelaysMillis[attempt])
                    continue
                }
            }
            if (reply.status in 300..399) throw IllegalStateException("REDIRECT_REJECTED:${reply.status}")
            if (reply.status !in 200..299) throw IllegalStateException("HTTP_STATUS:${reply.status}")
            return BoundedResponse(reply.status, reply.body, totalBytes, attempt + 1, totalNanos, reply.contentEncoding)
        }
        error("RETRY_STATE_INVALID")
    }
}

/** Default adapter intentionally uses HttpURLConnection and disables redirect following. */
object UrlConnectionExchangeFactory : HttpExchangeFactory {
    override fun create(): HttpExchange = UrlConnectionExchange
}

private object UrlConnectionExchange : HttpExchange {
    override fun get(url: String, acceptGzip: Boolean, connectTimeoutMillis: Int, readTimeoutMillis: Int,
                     maxWireBytes: Int, maxDecodedBytes: Int): HttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        val start = System.nanoTime()
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", if (acceptGzip) "gzip" else "identity")
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val encoding = connection.getHeaderField("Content-Encoding")
            val bytes = if (stream == null) ByteArray(0) else stream.use { readBounded(it, maxWireBytes) }
            val decoded = if (encoding.equals("gzip", ignoreCase = true))
                GZIPInputStream(ByteArrayInputStream(bytes)).use { readBounded(it, maxDecodedBytes) }
            else {
                if (bytes.size > maxDecodedBytes) throw IllegalStateException("DECODED_RESPONSE_TOO_LARGE")
                bytes
            }
            return HttpReply(status, decoded, bytes.size.toLong(), encoding, System.nanoTime() - start)
        } finally { connection.disconnect() }
    }
}

private fun readBounded(input: InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream(minOf(limit, 8 * 1024))
    val buffer = ByteArray(8 * 1024)
    var count = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        count += read
        if (count > limit) throw IllegalStateException("RESPONSE_TOO_LARGE:$limit")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
