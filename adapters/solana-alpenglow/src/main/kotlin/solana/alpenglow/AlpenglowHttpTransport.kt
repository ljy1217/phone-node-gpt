package solana.alpenglow

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.math.min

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
internal const val MAX_HTTP_ATTEMPTS = 4L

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


interface RpcJsonTransport : HttpGetTransport {
    fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse
}
