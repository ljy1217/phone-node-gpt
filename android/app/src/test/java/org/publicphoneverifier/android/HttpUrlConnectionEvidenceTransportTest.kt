package org.publicphoneverifier.android

import core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpUrlConnectionEvidenceTransportTest {
    private val chain = ChainRef("ethereum", "mainnet")
    private val source = SourceDescriptor(SourceIdentity("beacon-a"), "https://beacon.example/", "beacon-api")
    private fun request(limit: Long = 16) = EvidenceRequest(chain, "beacon-a", "eth/v1/beacon/light_client/finality_update", maxResponseBytes = limit)
    private fun control(receiveLimit: Long = 256, deadlineMillis: Long = 60_000) = BoundedRunControl(
        RunBudget(1, 8, minOf(16, receiveLimit).coerceAtLeast(1), receiveLimit, 0, deadlineMillis)
    ).also { it.reserveRequest() }

    @Test fun retries429And503WithExpectedDelaysAndAccountsEveryAttemptAndBodyByte() {
        val delays = mutableListOf<Long>()
        val responses = ArrayDeque(listOf(FakeResponse(429, "busy"), FakeResponse(503, "down"), FakeResponse(200, "ok")))
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { FakeConnection(it, responses.removeFirst()) },
            waitBeforeRetry = { delays += it }
        )
        val run = control()
        val response = transport.exchange(source, request(), run)

        assertEquals(200, response.statusCode)
        assertEquals("ok", String(response.body))
        assertEquals(10L, response.payloadBytesReceived)
        assertEquals(3, response.attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        assertEquals(3, run.usage().attempts)
        assertEquals(10L, run.usage().receivedBytes)
    }

    @Test fun concurrentIdenticalAndroidRequestsShareOneHttpResponse() {
        val created = AtomicInteger()
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { url -> created.incrementAndGet(); FakeConnection(url, FakeResponse(200, "ok", delayMillis = 150)) }
        )
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val runs = List(2) { control() }
        try {
            val tasks = runs.map { run -> pool.submit<EvidenceResponse> {
                gate.await()
                transport.exchange(source, request(), run)
            } }
            gate.countDown()
            val responses = tasks.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, created.get())
            assertSame(responses[0], responses[1])
            runs.forEach {
                assertEquals(1, it.usage().attempts)
                assertEquals(2L, it.usage().receivedBytes)
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun cancellingOneAndroidWaiterDoesNotDisconnectRemainingRequest() {
        val created = AtomicInteger()
        val connectionStarted = CountDownLatch(1)
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { url ->
                created.incrementAndGet()
                connectionStarted.countDown()
                Thread.sleep(100)
                FakeConnection(url, FakeResponse(200, "ok", delayMillis = 100))
            }
        )
        val gate = CountDownLatch(1)
        val bothEntered = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        val runs = List(2) { CancellationAwareRunControl(control()) }
        try {
            val tasks = runs.map { run -> pool.submit<EvidenceResponse> {
                bothEntered.countDown()
                gate.await()
                transport.exchange(source, request(), run)
            } }
            assertTrue(bothEntered.await(2, TimeUnit.SECONDS))
            gate.countDown()
            assertTrue(connectionStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(25)
            runs[0].cancel("TEST_CANCELLED")
            try { tasks[0].get(5, TimeUnit.SECONDS) } catch (_: java.util.concurrent.ExecutionException) { }
            assertEquals(200, tasks[1].get(5, TimeUnit.SECONDS).statusCode)
            assertEquals(1, created.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun stopsAfterInitialAttemptAndThreeRetries() {
        val delays = mutableListOf<Long>()
        val responses = ArrayDeque((1..4).map { FakeResponse(503, "e") })
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { FakeConnection(it, responses.removeFirst()) },
            waitBeforeRetry = { delays += it }
        )
        val run = control()
        val response = transport.exchange(source, request(), run)

        assertEquals(503, response.statusCode)
        assertEquals(4, response.attempts)
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
        assertEquals(4, run.usage().attempts)
        assertEquals(4L, run.usage().receivedBytes)
    }

    @Test fun retryBodiesConsumeOneSharedReceiveBudget() {
        val responses = ArrayDeque(listOf(FakeResponse(429, "123"), FakeResponse(200, "456")))
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { FakeConnection(it, responses.removeFirst()) },
            waitBeforeRetry = {}
        )
        val run = control(receiveLimit = 5)
        try {
            transport.exchange(source, request(limit = 8), run)
            fail("all retry response bytes must share the run budget")
        } catch (e: RunLimitException) {
            assertEquals("RUN_RECEIVE_LIMIT_EXCEEDED", e.reason)
        }
        assertEquals(2, run.usage().attempts)
        assertEquals(3L, run.usage().receivedBytes)
    }

    @Test fun redirectIsReturnedWithoutFollowingOrRetrying() {
        var created = 0
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { created++; FakeConnection(it, FakeResponse(307, "redirect", mapOf("Location" to "https://elsewhere.example/"))) },
            waitBeforeRetry = { fail("redirect must not retry") }
        )
        val response = transport.exchange(source, request(), control())
        assertEquals(307, response.statusCode)
        assertEquals(1, created)
        assertEquals(1, response.attempts)
    }

    @Test fun cancellationDuringBackoffDisconnectsCurrentAttemptAndStopsBeforeNext() {
        var created = 0
        var lastConnection: FakeConnection? = null
        val run = control()
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { url ->
                created++
                FakeConnection(url, FakeResponse(503, "busy")).also { lastConnection = it }
            },
            waitBeforeRetry = { run.cancel("RUN_CANCELLED") }
        )
        try {
            transport.exchange(source, request(), run)
            fail("cancelled retry must stop")
        } catch (e: RunLimitException) {
            assertEquals("RUN_CANCELLED", e.reason)
        }
        assertEquals(1, created)
        assertTrue(lastConnection!!.disconnected)
        assertEquals(1, run.usage().attempts)
    }

    @Test fun deadlineReachedDuringBackoffStopsBeforeAnotherAttempt() {
        var created = 0
        var lastConnection: FakeConnection? = null
        val run = control()
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { url ->
                created++
                FakeConnection(url, FakeResponse(429, "busy")).also { lastConnection = it }
            },
            waitBeforeRetry = { run.cancel("RUN_DEADLINE_EXCEEDED") }
        )
        try {
            transport.exchange(source, request(), run)
            fail("expired run must not retry")
        } catch (e: RunLimitException) {
            assertEquals("RUN_DEADLINE_EXCEEDED", e.reason)
        }
        assertEquals(1, created)
        assertTrue(lastConnection!!.disconnected)
        assertEquals(1, run.usage().attempts)
    }

    @Test fun retryResponseExceedingPerResponseCapIsRejected() {
        val responses = ArrayDeque(listOf(FakeResponse(503, "too-long"), FakeResponse(200, "ok")))
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { FakeConnection(it, responses.removeFirst()) },
            waitBeforeRetry = {}
        )
        try {
            transport.exchange(source, request(limit = 4), control())
            fail("retry error body must remain subject to the per-response cap")
        } catch (e: RunLimitException) {
            assertEquals("RUN_RESPONSE_LIMIT_EXCEEDED", e.reason)
        }
    }

    @Test fun retryBodiesCannotExceedLogicalRequestResponseCap() {
        val responses = ArrayDeque(listOf(FakeResponse(429, "123"), FakeResponse(200, "456")))
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { FakeConnection(it, responses.removeFirst()) },
            waitBeforeRetry = {}
        )
        val run = control(receiveLimit = 32)
        try {
            transport.exchange(source, request(limit = 5), run)
            fail("retry bodies must share the logical response cap")
        } catch (e: RunLimitException) {
            assertEquals("RUN_RESPONSE_LIMIT_EXCEEDED", e.reason)
        }
        assertEquals(2, run.usage().attempts)
        assertEquals(3L, run.usage().receivedBytes)
    }

    @Test fun cancellationDuringBlockingBodyReadDisconnectsAndAccountsReceivedBytes() {
        val run = control()
        var disconnected = false
        val transport = HttpUrlConnectionEvidenceTransport(connectionFactory = { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() { disconnected = true }
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getHeaderField(name: String): String? = null
                override fun getInputStream(): InputStream = object : InputStream() {
                    override fun read(): Int = -1
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        run.cancel("RUN_CANCELLED")
                        throw java.net.SocketTimeoutException("simulated blocked read woke after cancellation")
                    }
                }
            }
        })

        try {
            transport.exchange(source, request(), run)
            fail("cancelled transport must stop while reading")
        } catch (e: RunLimitException) {
            assertEquals("RUN_CANCELLED", e.reason)
        }
        assertEquals(0L, run.usage().receivedBytes)
        assertTrue(disconnected)
    }

    @Test fun runAttemptBudgetBoundsRetriesBeforeStartingAnotherConnection() {
        val run = BoundedRunControl(RunBudget(1, 2, 16, 256, 0, 60_000)).also { it.reserveRequest() }
        var created = 0
        val delays = mutableListOf<Long>()
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { created++; FakeConnection(it, FakeResponse(503, "x")) },
            waitBeforeRetry = { delays += it }
        )
        try {
            transport.exchange(source, request(), run)
            fail("run attempt budget must stop excess retries")
        } catch (e: RunLimitException) {
            assertEquals("RUN_ATTEMPT_LIMIT_EXCEEDED", e.reason)
        }
        assertEquals(2, created)
        assertEquals(2, run.usage().attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
    }

    @Test fun retryDeadlineBudgetStopsBeforeRetryThatCannotFit() {
        val run = control(deadlineMillis = 500)
        val delays = mutableListOf<Long>()
        var created = 0
        val transport = HttpUrlConnectionEvidenceTransport(
            connectionFactory = { created++; FakeConnection(it, FakeResponse(429, "busy")) },
            waitBeforeRetry = { delays += it }
        )
        try {
            transport.exchange(source, request(), run)
            fail("retry must not run beyond the logical run deadline")
        } catch (e: RunLimitException) {
            assertEquals("RUN_DEADLINE_EXCEEDED", e.reason)
        }
        assertEquals(1, created)
        assertEquals(1, run.usage().attempts)
        assertEquals(1, delays.size)
        assertTrue(delays.single() in 1..500)
    }

    private data class FakeResponse(val status: Int, val body: String, val headers: Map<String, String> = emptyMap(), val delayMillis: Long = 0)

    private class FakeConnection(url: URL, private val response: FakeResponse) : HttpURLConnection(url) {
        var disconnected = false
        private val bytes = response.body.toByteArray()
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode(): Int { if (response.delayMillis > 0) Thread.sleep(response.delayMillis); return response.status }
        override fun getInputStream(): InputStream = if (response.status in 200..299) ByteArrayInputStream(bytes) else throw java.io.IOException("not success")
        override fun getErrorStream(): InputStream? = if (response.status in 200..299 || response.status in 300..399) null else ByteArrayInputStream(bytes)
        override fun getHeaderField(name: String): String? = when {
            name.equals("Content-Length", true) -> bytes.size.toString()
            else -> response.headers.entries.firstOrNull { it.key.equals(name, true) }?.value
        }
    }
}
