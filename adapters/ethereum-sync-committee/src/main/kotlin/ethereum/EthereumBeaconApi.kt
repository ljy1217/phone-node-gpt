package ethereum

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Network seam used by the live client and deterministic tests. */
fun interface BeaconHttpTransport {
    fun get(url: String, control: BeaconRequestControl, maxResponseBytes: Int): BeaconHttpResponse
}

data class BeaconHttpResponse(val statusCode: Int, val body: ByteArray, val bytesReceived: Int = body.size)

class BeaconHttpException(message: String) : IOException(message)

/** Cancellation/deadline shared by every request in one verification run. */
class BeaconRequestControl(timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS) {
    private val deadlineNanos: Long
    @Volatile private var cancelled = false
    @Volatile private var reason: String? = null
    private val listeners = LinkedHashSet<() -> Unit>()

    init {
        require(timeoutMillis > 0) { "BEACON_DEADLINE_INVALID" }
        deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    }

    fun cancel() = cancelWith("BEACON_REQUEST_CANCELLED")

    internal fun cancelWith(why: String) {
        val callbacks: List<() -> Unit>
        synchronized(listeners) {
            if (cancelled) return
            cancelled = true
            reason = why
            callbacks = listeners.toList()
            listeners.clear()
        }
        callbacks.forEach { runCatching(it) }
    }

    internal fun onCancel(callback: () -> Unit): AutoCloseable {
        synchronized(listeners) {
            if (!cancelled) {
                listeners.add(callback)
                return AutoCloseable { synchronized(listeners) { listeners.remove(callback) } }
            }
        }
        callback()
        return AutoCloseable { }
    }

    internal fun remainingMillis(): Long {
        check()
        val left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (left <= 0) {
            cancelWith("BEACON_DEADLINE_EXCEEDED")
            error("BEACON_DEADLINE_EXCEEDED")
        }
        return left
    }

    internal fun check() {
        if (cancelled) error(reason ?: "BEACON_REQUEST_CANCELLED")
        if (System.nanoTime() >= deadlineNanos) {
            cancelWith("BEACON_DEADLINE_EXCEEDED")
            error("BEACON_DEADLINE_EXCEEDED")
        }
    }

    companion object { const val DEFAULT_TIMEOUT_MILLIS = 60_000L }
}

/**
 * Bounded Beacon API transport. Redirects are never followed. Only HTTP 429 and 503
 * are retried (three retries after the initial request, with 1/2/4 second delays).
 */
class HttpUrlConnectionBeaconTransport(
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    private val connectTimeoutMillis: Int = 10_000,
    private val readTimeoutMillis: Int = 15_000,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val connectionFactory: (URL) -> HttpURLConnection = { url ->
        (url.openConnection() as? HttpURLConnection) ?: throw BeaconHttpException("BEACON_HTTP_CONNECTION_REQUIRED")
    },
) : BeaconHttpTransport {
    init {
        require(maxResponseBytes in 1..MAX_RESPONSE_BYTES) { "BEACON_RESPONSE_LIMIT_INVALID" }
        require(connectTimeoutMillis > 0 && readTimeoutMillis > 0) { "BEACON_TIMEOUT_INVALID" }
    }

    override fun get(url: String, control: BeaconRequestControl, maxResponseBytes: Int): BeaconHttpResponse {
        require(maxResponseBytes in 1..this.maxResponseBytes) { "BEACON_RESPONSE_LIMIT_INVALID" }
        val uri = URI(url)
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.fragment == null) { "BEACON_HTTPS_URL_REQUIRED" }
        var retry = 0
        var bytesAcrossAttempts = 0
        while (true) {
            control.check()
            val remainingBytes = maxResponseBytes - bytesAcrossAttempts
            require(remainingBytes > 0) { "BEACON_RESPONSE_TOO_LARGE:$bytesAcrossAttempts" }
            val response = requestOnce(uri.toURL(), control, remainingBytes)
            bytesAcrossAttempts = Math.addExact(bytesAcrossAttempts, response.bytesReceived)
            if (bytesAcrossAttempts > maxResponseBytes) throw BeaconHttpException("BEACON_RESPONSE_TOO_LARGE:$bytesAcrossAttempts")
            if (response.statusCode == 200) return response.copy(bytesReceived = bytesAcrossAttempts)
            if (response.statusCode == 429 || response.statusCode == 503) {
                if (retry < RETRY_DELAYS_MILLIS.size) {
                    val delay = RETRY_DELAYS_MILLIS[retry]
                    if (delay >= control.remainingMillis()) {
                        sleeper(control.remainingMillis())
                        control.check()
                    } else {
                        sleeper(delay)
                    }
                    retry++
                    continue
                }
                throw BeaconHttpException("BEACON_RETRY_EXHAUSTED:${response.statusCode}")
            }
            if (response.statusCode in 300..399) {
                throw BeaconHttpException("BEACON_REDIRECT_REJECTED:${response.statusCode}")
            }
            throw BeaconHttpException("BEACON_HTTP_STATUS:${response.statusCode}")
        }
    }

    private fun requestOnce(url: URL, control: BeaconRequestControl, byteLimit: Int): BeaconHttpResponse {
        control.check()
        val connection = connectionFactory(url)
        val unregister = control.onCancel { connection.disconnect() }
        val deadlineTask = DEADLINE_EXECUTOR.schedule({ control.cancelWith("BEACON_DEADLINE_EXCEEDED") },
            control.remainingMillis(), TimeUnit.MILLISECONDS)
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.connectTimeout = minOf(connectTimeoutMillis.toLong(), control.remainingMillis()).coerceAtLeast(1L).toInt()
            connection.readTimeout = minOf(readTimeoutMillis.toLong(), control.remainingMillis()).coerceAtLeast(1L).toInt()
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Mobile1-LightClient/1")
            val status = connection.responseCode
            control.check()
            if (status in 300..399) return BeaconHttpResponse(status, ByteArray(0), 0)
            val declared = connection.getHeaderFieldLong("Content-Length", -1L)
            if (declared > byteLimit.toLong()) {
                throw BeaconHttpException("BEACON_RESPONSE_TOO_LARGE:$declared")
            }
            val stream = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?: return BeaconHttpResponse(status, ByteArray(0), 0)
            stream.use { input ->
                val out = ByteArrayOutputStream(minOf(byteLimit, 8192))
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    control.check()
                    val requested = minOf(buffer.size, byteLimit - total + 1)
                    val count = input.read(buffer, 0, requested)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > byteLimit) throw BeaconHttpException("BEACON_RESPONSE_TOO_LARGE:$total")
                    out.write(buffer, 0, count)
                }
                return BeaconHttpResponse(status, out.toByteArray(), total)
            }
        } finally {
            deadlineTask.cancel(false)
            unregister.close()
            connection.disconnect()
        }
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 20 * 1024 * 1024
        val RETRY_DELAYS_MILLIS = longArrayOf(1_000L, 2_000L, 4_000L)
        private val DEADLINE_EXECUTOR = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "mobile1-beacon-deadline").apply { isDaemon = true }
        }
    }
}

data class BeaconApiSource(val baseUrl: String, val operatorId: String) {
    init {
        val uri = URI(baseUrl.trimEnd('/'))
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.query == null && uri.fragment == null) { "BEACON_SOURCE_INVALID" }
        require(operatorId.trim().matches(Regex("[A-Za-z0-9._-]{2,64}"))) { "BEACON_OPERATOR_ID_INVALID" }
    }

    fun bootstrapUrl(blockRoot: String): String {
        require(blockRoot.matches(Regex("0x[0-9a-fA-F]{64}"))) { "BEACON_BLOCK_ROOT_INVALID" }
        return "${baseUrl.trimEnd('/')}/eth/v1/beacon/light_client/bootstrap/$blockRoot"
    }
    fun updatesUrl(startPeriod: Long, count: Int): String {
        require(startPeriod >= 0 && count in 1..128) { "BEACON_UPDATES_RANGE_INVALID" }
        return "${baseUrl.trimEnd('/')}/eth/v1/beacon/light_client/updates?start_period=$startPeriod&count=$count"
    }
    fun finalityUpdateUrl() = "${baseUrl.trimEnd('/')}/eth/v1/beacon/light_client/finality_update"
}
