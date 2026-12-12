package ethereum

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EthereumBeaconApiTest {
    @Test fun jsonEnvelopeBoundsRejectDeepNestingAndExcessiveStructuralTokens() {
        assertThrows(IllegalArgumentException::class.java) {
            BeaconJsonBounds.check("[".repeat(BeaconJsonBounds.MAX_DEPTH + 1) + "0" + "]".repeat(BeaconJsonBounds.MAX_DEPTH + 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BeaconJsonBounds.check("[" + List(BeaconJsonBounds.MAX_STRUCTURAL_TOKENS / 2 + 1_000) { "0" }.joinToString(",") + "]")
        }
    }

    @Test fun jsonEnvelopeBoundsRejectOversizedStringBeforeGsonTreeCreation() {
        val payload = "{\"value\":\"" + "x".repeat(BeaconJsonBounds.MAX_STRING_CHARS + 1) + "\"}"
        assertThrows(IllegalArgumentException::class.java) { BeaconJsonBounds.check(payload) }
    }

    private fun root(byte: Char = 'a') = "0x" + byte.toString().repeat(64)

    @Test fun `bootstrap URL validates 32 byte root and preserves hex prefix`() {
        val source = BeaconApiSource("https://beacon-one.example", "operator-one")
        assertEquals("https://beacon-one.example/eth/v1/beacon/light_client/bootstrap/${root()}", source.bootstrapUrl(root()))
        assertThrows(IllegalArgumentException::class.java) { source.bootstrapUrl("0x1234") }
    }

    @Test fun `redirect is rejected and never followed`() {
        val made = mutableListOf<StubConnection>()
        val transport = HttpUrlConnectionBeaconTransport(sleeper = {}, connectionFactory = { url ->
            StubConnection(url, 302, "redirect".toByteArray()).also { made += it }
        })
        val error = assertThrows(BeaconHttpException::class.java) {
            transport.get("https://beacon.example/test", BeaconRequestControl(), 1024)
        }
        assertTrue(error.message!!.startsWith("BEACON_REDIRECT_REJECTED"))
        assertEquals(1, made.size)
        assertTrue(made.single().redirectsDisabled)
        assertFalse(made.single().bodyRead)
        assertTrue(made.single().disconnected)
    }

    @Test fun `oversized streaming response is stopped at byte limit`() {
        lateinit var connection: StubConnection
        val transport = HttpUrlConnectionBeaconTransport(sleeper = {}, connectionFactory = { url ->
            StubConnection(url, 200, ByteArray(100) { 1 }, declaredLength = -1).also { connection = it }
        })
        val error = assertThrows(BeaconHttpException::class.java) {
            transport.get("https://beacon.example/test", BeaconRequestControl(), 8)
        }
        assertTrue(error.message!!.startsWith("BEACON_RESPONSE_TOO_LARGE"))
        assertEquals(9, connection.bodyBytesRead)
    }

    @Test fun `declared oversized content length is rejected before opening body`() {
        lateinit var connection: StubConnection
        val transport = HttpUrlConnectionBeaconTransport(sleeper = {}, connectionFactory = { url ->
            StubConnection(url, 200, ByteArray(1), declaredLength = 9).also { connection = it }
        })
        assertThrows(BeaconHttpException::class.java) {
            transport.get("https://beacon.example/test", BeaconRequestControl(), 8)
        }
        assertFalse(connection.bodyRead)
    }

    @Test fun `source and request urls reject insecure or ambiguous inputs`() {
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("http://beacon.example", "operator-a") }
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("https://user@beacon.example", "operator-a") }
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("https://beacon.example/path?x=1", "operator-a") }
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("https://beacon.example/#fragment", "operator-a") }
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("https:///missing-host", "operator-a") }
        assertThrows(IllegalArgumentException::class.java) { BeaconApiSource("https://beacon.example", "") }
        val transport = HttpUrlConnectionBeaconTransport(connectionFactory = { error("must not open") })
        assertThrows(IllegalArgumentException::class.java) {
            transport.get("http://beacon.example/test", BeaconRequestControl(), 10)
        }
    }

    @Test fun `two sources require distinct hosts and declared operators`() {
        val root = ByteArray(32)
        assertThrows(IllegalArgumentException::class.java) {
            EthereumLightClientConfig(listOf(
                BeaconApiSource("https://beacon-a.example", "same-operator"),
                BeaconApiSource("https://beacon-b.example", "same-operator")), root, 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EthereumLightClientConfig(listOf(
                BeaconApiSource("https://beacon.example/api-a", "operator-a"),
                BeaconApiSource("https://beacon.example/api-b", "operator-b")), root, 1)
        }
    }

    @Test fun `429 and 503 retry exactly three delay steps before success`() {
        val statuses = ArrayDeque(listOf(429, 503, 429, 200))
        val delays = mutableListOf<Long>()
        val hits = AtomicInteger()
        val transport = HttpUrlConnectionBeaconTransport(sleeper = { delays.add(it); Unit }, connectionFactory = { url ->
            hits.incrementAndGet()
            val status = statuses.removeFirst()
            StubConnection(url, status, if (status == 200) "ok".toByteArray() else byteArrayOf(1))
        })
        val result = transport.get("https://beacon.example/test", BeaconRequestControl(), 1024)
        assertEquals(200, result.statusCode)
        assertEquals("ok", result.body.toString(Charsets.UTF_8))
        assertEquals(5, result.bytesReceived) // includes all three bounded retry response bodies
        assertEquals(4, hits.get())
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
    }

    @Test fun `retry exhaustion uses all three injected delay steps`() {
        val statuses = ArrayDeque(listOf(429, 503, 429, 503))
        val delays = mutableListOf<Long>()
        val hits = AtomicInteger()
        val transport = HttpUrlConnectionBeaconTransport(sleeper = { delays.add(it); Unit }, connectionFactory = { url ->
            hits.incrementAndGet()
            StubConnection(url, statuses.removeFirst(), byteArrayOf(1))
        })
        val error = assertThrows(BeaconHttpException::class.java) {
            transport.get("https://beacon.example/test", BeaconRequestControl(), 1024)
        }
        assertEquals("BEACON_RETRY_EXHAUSTED:503", error.message)
        assertEquals(4, hits.get())
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
    }

    @Test fun `request cancellation disconnects active connection`() {
        val opened = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val transport = HttpUrlConnectionBeaconTransport(sleeper = {}, connectionFactory = { url ->
            object : StubConnection(url, 200, byteArrayOf()) {
                override fun getResponseCode(): Int {
                    opened.countDown()
                    disconnected.await(2, TimeUnit.SECONDS)
                    throw IOException("DISCONNECTED_FOR_TEST")
                }
                override fun disconnect() { super.disconnect(); disconnected.countDown() }
            }
        })
        val control = BeaconRequestControl()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = executor.submit<Throwable?> {
                try { transport.get("https://beacon.example/test", control, 1024); null }
                catch (t: Throwable) { t }
            }
            assertTrue(opened.await(1, TimeUnit.SECONDS))
            control.cancel()
            assertTrue(disconnected.await(1, TimeUnit.SECONDS))
            assertNotNull(task.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `overall deadline disconnects active connection`() {
        val opened = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val transport = HttpUrlConnectionBeaconTransport(sleeper = {}, connectionFactory = { url ->
            object : StubConnection(url, 200, byteArrayOf()) {
                override fun getResponseCode(): Int {
                    opened.countDown()
                    disconnected.await(2, TimeUnit.SECONDS)
                    throw IOException("DISCONNECTED_FOR_DEADLINE_TEST")
                }
                override fun disconnect() { super.disconnect(); disconnected.countDown() }
            }
        })
        val control = BeaconRequestControl(50)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = executor.submit<Throwable?> {
                try { transport.get("https://beacon.example/test", control, 1024); null }
                catch (t: Throwable) { t }
            }
            assertTrue(opened.await(1, TimeUnit.SECONDS))
            assertTrue(disconnected.await(1, TimeUnit.SECONDS))
            assertNotNull(task.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `total byte budget is shared across client requests`() {
        val limits = mutableListOf<Int>()
        val controls = mutableListOf<BeaconRequestControl>()
        val transport = BeaconHttpTransport { _, control, maxBytes ->
            controls += control
            limits += maxBytes
            if (limits.size == 1) BeaconHttpResponse(200, ByteArray(12), 12)
            else BeaconHttpResponse(200, ByteArray(9), 9)
        }
        val config = EthereumLightClientConfig(listOf(
            BeaconApiSource("https://beacon-one.example", "operator-one"),
            BeaconApiSource("https://beacon-two.example", "operator-two")), ByteArray(32), 1)
        val api = BeaconApiClient(config, transport, maxTotalBytes = 20, control = BeaconRequestControl())
        api.request("https://beacon-one.example/one")
        val error = assertThrows(IllegalArgumentException::class.java) { api.request("https://beacon-two.example/two") }
        assertTrue(error.message!!.startsWith("BEACON_TOTAL_RESPONSE_TOO_LARGE"))
        assertEquals(listOf(20, 8), limits)
        assertSame(controls[0], controls[1])
    }

    private open class StubConnection(
        url: URL,
        private val status: Int,
        private val payload: ByteArray,
        private val declaredLength: Long = payload.size.toLong(),
    ) : HttpURLConnection(url) {
        var disconnected = false
            private set
        var bodyRead = false
            private set
        var bodyBytesRead = 0
            private set
        val redirectsDisabled get() = !instanceFollowRedirects
        override fun connect() { }
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?): String? =
            if (name.equals("Content-Length", true) && declaredLength >= 0) declaredLength.toString() else null
        override fun getInputStream(): InputStream { bodyRead = true; return countingStream() }
        override fun getErrorStream(): InputStream { bodyRead = true; return countingStream() }
        private fun countingStream() = object : ByteArrayInputStream(payload) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) bodyBytesRead += n
                return n
            }
        }
    }
}
