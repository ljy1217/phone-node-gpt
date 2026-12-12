package org.publicphoneverifier.android

import core.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/** Bounded Android HTTP transport for configured public beacon API sources. */
internal class HttpUrlConnectionEvidenceTransport(
    private val connectTimeoutMillis: Int = 10_000,
    private val readTimeoutMillis: Int = 15_000,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val waitBeforeRetry: (Long) -> Unit = { Thread.sleep(it) }
) : EvidenceTransport {
    private val sharedRequests = SharedRequestManager<EvidenceResponse>(maxConcurrentRequests = 32, maxInFlightBytes = 8L * 1024 * 1024)

    init { require(connectTimeoutMillis > 0 && readTimeoutMillis > 0) }

    override fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl): EvidenceResponse {
        val operation = URI(request.operation.trim()).normalize().toASCIIString()
        val routeIdentity = "${URI(source.route.trimEnd('/') + "/").normalize()}/$operation|limit=${request.maxResponseBytes}|payload=${payloadDigest(request.payload)}"
        val key = RequestKey(request.chain.chainId, request.chain.networkId, source.identity.sourceId,
            request.method, operation.substringAfterLast('/').ifBlank { operation }, sha256(routeIdentity))
        val lease = sharedRequests.acquire(key, cancelUnderlying = { }, participantControl = control)
        try {
            val result = lease.execute(control::checkActive, control::remainingMillis) {
                exchangeNetwork(source, request, SharedNetworkRunControl(sharedRequests, lease, key, control), lease::reserveBytes)
            }
            if (!lease.isProducer) {
                // Late joiners receive the shared result and account only bytes/attempts they did not observe live.
                val (missingAttempts, missingBytes) = sharedRequests.accountingShortfall(lease, result.attempts,
                    result.payloadBytesReceived)
                repeat(missingAttempts) { control.reserveAttempt(0) }
                if (missingBytes > 0) control.recordReceived(missingBytes)
            }
            return result
        } finally {
            lease.close()
            sharedRequests.clear()
        }
    }

    private fun exchangeNetwork(
        source: SourceDescriptor,
        request: EvidenceRequest,
        control: RunControl,
        reserveSharedBytes: (Long) -> Unit
    ): EvidenceResponse {
        val payload = request.payload
        val allowed = when (source.routeKind) {
            "beacon-api", "solana-alpenglow-certificate" -> request.method == "GET" && payload == null
            "solana-alpenglow-rankmap" -> request.method == "GET" && payload == null || request.method == "POST" && payload != null
            else -> false
        }
        require(allowed) { "HTTP_EVIDENCE_REQUEST_UNSUPPORTED" }
        val base = URI(source.route.trimEnd('/') + "/")
        val directRpcPost = source.routeKind == "solana-alpenglow-rankmap" && request.method == "POST" && request.operation == "."
        val op = URI(request.operation)
        if (!directRpcPost) require(!op.isAbsolute && op.rawAuthority == null && op.rawUserInfo == null && op.rawFragment == null &&
            !op.rawPath.startsWith("/") && op.rawPath.split('/').none { it == "." || it == ".." } &&
            !op.rawPath.contains("%2e", true) && !op.rawPath.contains("%2f", true) && !op.rawPath.contains("%5c", true)) {
            "HTTP_EVIDENCE_OPERATION_INVALID"
        }
        val target = if (directRpcPost) base else base.resolve(op)
        require(target.scheme.equals("https", true) && target.host.equals(base.host, true) && target.port == base.port &&
            target.rawPath.startsWith(base.rawPath)) { "HTTP_EVIDENCE_ROUTE_ESCAPE" }

        var attempts = 0
        var retryIndex = 0
        var bytesAcrossAttempts = 0L
        var sentBytesAcrossAttempts = 0L
        while (true) {
            control.checkActive()
            // Initial attempt plus at most three retries (1s, 2s, 4s).
            if (attempts >= MAX_ATTEMPTS) throw RunLimitException("HTTP_RETRY_ATTEMPT_LIMIT_EXCEEDED")
            val requestBytes = payload?.size?.toLong() ?: 0L
            control.reserveAttempt(requestBytes)
            sentBytesAcrossAttempts = Math.addExact(sentBytesAcrossAttempts, requestBytes)
            attempts++
            val connection = connectionFactory(target.toURL())
            val cancellationRegistration = (control as? ConnectionCancellation)?.register(connection)
            var response: EvidenceResponse? = null
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.requestMethod = request.method
                connection.connectTimeout = boundedTimeout(connectTimeoutMillis, control)
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "Mobile1-LightClient/1")
                if (request.method == "POST") {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setFixedLengthStreamingMode(payload!!.size)
                }
                // Separate connection establishment from response-header reads so each
                // blocking phase receives only the remaining run time.
                connection.connect()
                control.checkActive()
                if (request.method == "POST") {
                    connection.outputStream.use { output -> output.write(payload!!) }
                    control.checkActive()
                }
                connection.readTimeout = boundedTimeout(readTimeoutMillis, control)
                val status = connection.responseCode
                control.checkActive()
                val remainingResponseBytes = request.maxResponseBytes - bytesAcrossAttempts
                val declared = connection.getHeaderFieldLong("Content-Length", -1L)
                if (declared > remainingResponseBytes) throw RunLimitException("RUN_RESPONSE_LIMIT_EXCEEDED")
                val stream = responseStream(connection, status)
                val body = if (stream == null) byteArrayOf() else readBounded(stream, remainingResponseBytes, control, connection, reserveSharedBytes)
                control.checkActive()
                bytesAcrossAttempts += body.size.toLong()
                response = EvidenceResponse(request.chain, source.identity.sourceId, status, body,
                    bytesAcrossAttempts, sentBytesAcrossAttempts, attempts, connection.contentType)
            } catch (e: java.net.SocketTimeoutException) {
                control.checkActive()
                throw e
            } finally {
                cancellationRegistration?.close()
                connection.disconnect()
            }

            val completed = response!!
            if (completed.statusCode !in RETRYABLE_STATUSES || retryIndex >= RETRY_DELAYS_MILLIS.size) return completed
            control.checkActive()
            val delay = RETRY_DELAYS_MILLIS[retryIndex++]
            val remaining = control.remainingMillis()
            if (remaining <= delay) {
                // Do not sleep past the run deadline. The active check reports the actual stop reason.
                if (remaining > 0) pause(remaining)
                control.checkActive()
                throw RunLimitException("RUN_DEADLINE_EXCEEDED")
            }
            pause(delay)
            control.checkActive()
        }
    }

    /** A cancelled waiter detaches itself; the socket continues while any participant remains active. */
    private class SharedNetworkRunControl(
        private val manager: SharedRequestManager<EvidenceResponse>,
        private val lease: SharedRequestManager<EvidenceResponse>.Lease,
        private val requestKey: RequestKey,
        private val fallback: RunControl
    ) : RunControl, ConnectionCancellation {
        private fun active(): List<RunControl> = manager.activeControls(lease).filter { runCatching { it.checkActive() }.isSuccess }
        override fun checkActive() { if (active().isEmpty()) throw RunLimitException("RUN_CANCELLED") }
        override fun reserveRequest() = Unit
        override fun reserveAttempt(sentBytes: Long) = account { control ->
            control.reserveAttempt(sentBytes)
            manager.recordNetworkAttempt(lease, control)
        }
        override fun recordReceived(bytes: Long) = account { control ->
            control.recordReceived(bytes)
            manager.recordNetworkBytes(lease, control, bytes)
        }
        override fun remainingMillis(): Long = active().mapNotNull { runCatching { it.remainingMillis() }.getOrNull() }
            .minOrNull() ?: throw RunLimitException("RUN_CANCELLED")
        override fun cancel(reason: String) = manager.cancel(requestKey)
        override fun usage(): RunUsage = active().firstOrNull()?.usage() ?: fallback.usage()

        override fun register(connection: HttpURLConnection): AutoCloseable {
            val registrations = manager.activeControls(lease).mapNotNull { participant ->
                (participant as? ConnectionCancellation)?.registerShared(connection) {
                    active().none { it !== participant }
                }
            }
            return AutoCloseable { registrations.forEach { runCatching { it.close() } } }
        }

        private fun account(action: (RunControl) -> Unit) {
            val controls = active()
            if (controls.isEmpty()) throw RunLimitException("RUN_CANCELLED")
            var succeeded = false
            var firstFailure: Throwable? = null
            controls.forEach { control ->
                try { action(control); succeeded = true } catch (t: Throwable) { if (firstFailure == null) firstFailure = t }
            }
            if (!succeeded) throw (firstFailure ?: RunLimitException("RUN_CANCELLED"))
        }
    }

    private fun responseStream(connection: HttpURLConnection, status: Int): InputStream? = when {
        status in 300..399 -> null // Redirects are deliberately returned, never followed.
        status in 200..299 -> try { connection.inputStream } catch (_: java.io.IOException) { connection.errorStream }
        else -> connection.errorStream
    }

    private fun pause(delayMillis: Long) {
        try {
            waitBeforeRetry(delayMillis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RunLimitException("RUN_CANCELLED")
        }
    }

    private fun boundedTimeout(configuredMillis: Int, control: RunControl): Int {
        control.checkActive()
        return minOf(configuredMillis.toLong(), control.remainingMillis()).coerceAtLeast(1L).toInt()
    }

    private fun readBounded(stream: InputStream, maxBytes: Long, control: RunControl,
                            connection: HttpURLConnection, reserveSharedBytes: (Long) -> Unit): ByteArray {
        stream.use { input ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 8192L).toInt())
            val buffer = ByteArray(8192)
            var countTotal = 0L
            while (true) {
                control.checkActive()
                connection.readTimeout = boundedTimeout(readTimeoutMillis, control)
                val wanted = minOf(buffer.size.toLong(), maxBytes - countTotal + 1).toInt()
                val count = try { input.read(buffer, 0, wanted) }
                catch (e: java.net.SocketTimeoutException) {
                    // A cancellation or run deadline during a blocking socket read must
                    // surface as the run-control reason; finally disconnects the socket.
                    control.checkActive()
                    throw e
                }
                if (count < 0) break
                if (count == 0) continue
                if (count.toLong() > maxBytes - countTotal) throw RunLimitException("RUN_RESPONSE_LIMIT_EXCEEDED")
                reserveSharedBytes(count.toLong())
                control.recordReceived(count.toLong())
                out.write(buffer, 0, count)
                countTotal += count
            }
            return out.toByteArray()
        }
    }

    companion object {
        const val MAX_RETRIES = 3
        const val MAX_ATTEMPTS = MAX_RETRIES + 1
        val RETRY_DELAYS_MILLIS = longArrayOf(1_000, 2_000, 4_000)
        val RETRYABLE_STATUSES = setOf(429, 503)

        private fun payloadDigest(payload: ByteArray?): String = payload?.let {
            MessageDigest.getInstance("SHA-256").digest(it).joinToString("") { b -> "%02x".format(b) }
        } ?: "none"

        private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { b -> "%02x".format(b) }
    }
}
