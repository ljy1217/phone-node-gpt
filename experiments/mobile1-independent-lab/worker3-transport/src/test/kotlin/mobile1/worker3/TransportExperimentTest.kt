package mobile1.worker3

import mobile1.lab.ExperimentInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class TransportExperimentTest {
    private val fixtureRoot = System.getProperty("mobile1.fixtureRoot")
        ?: error("Set -Dmobile1.fixtureRoot to the preserved 모바일1 fixture directory")
    private val experiment = EthereumTransportExperiment()

    @Test fun `all transports preserve fixture input and outcome`() {
        val r = experiment.compare(ExperimentInput(fixtureRoot, trials = 1))
        assertTrue(r.exactOutcomeEquality)
        assertTrue(r.freshnessWithinLimit)
        assertEquals(3L, r.results.first().acceptedChecks)
        assertTrue(r.results.all { it.rejectedChecks == 0L })
    }

    @Test fun `tampered and different source responses fail closed`() {
        for (failure in listOf("tamper", "source-mismatch")) {
            val r = experiment.compare(ExperimentInput(fixtureRoot, trials = 1, failureMode = failure))
            assertTrue(r.exactOutcomeEquality)
            assertTrue(r.results.all { it.acceptedChecks == 0L && it.rejectedChecks == 3L })
        }
    }

    @Test fun `timeouts are unavailable and retryable statuses exhaust bounded retries`() {
        val timeout = experiment.compare(ExperimentInput(fixtureRoot, trials = 1, failureMode = "timeout"))
        assertTrue(timeout.exactOutcomeEquality)
        assertTrue(timeout.results.all { it.acceptedChecks == 0L })
        for (failure in listOf("429", "503")) {
            val r = experiment.compare(ExperimentInput(fixtureRoot, trials = 1, failureMode = failure))
            assertTrue(r.exactOutcomeEquality)
            assertTrue(r.results.all { it.acceptedChecks == 3L && it.physicalAttempts == it.logicalRequests + 6L })
        }
    }

    @Test fun `stale evidence is rejected when modeled age exceeds freshness limit`() {
        val r = experiment.compare(ExperimentInput(fixtureRoot, trials = 1, periodMillis = 900_001, maxFreshnessMillis = 900_000))
        assertFalse(r.freshnessWithinLimit)
        assertTrue(r.results.all { it.acceptedChecks == 0L && it.rejectedChecks == 3L })
    }

    @Test fun `plain and gzip produce same accepted result while gzip reduces mock payload bytes`() {
        val r = experiment.compare(ExperimentInput(fixtureRoot, trials = 1))
        val plain = r.results.first { it.techniqueId == "plain-sequential" }
        val gzip = r.results.first { it.techniqueId == "gzip-sequential" }
        assertEquals(plain.acceptedChecks, gzip.acceptedChecks)
        assertTrue(gzip.bytesReceived < plain.bytesReceived)
    }

    @Test fun `staged malformed first response counts bytes already received`() {
        val malformed = "{".toByteArray()
        val check = experiment.verifyOne(malformed, 0, 0, ExperimentInput(fixtureRoot, trials = 1),
            EthereumTransportExperiment.Mode(gzip = false, parallel = false, staged = true))
        assertFalse(check.accepted)
        assertEquals(1, check.logicalRequests)
        assertTrue(check.sent > 0)
        assertEquals(malformed.size.toLong(), check.received)
    }

    @Test fun `bounded client retries only throttling statuses within configured schedule`() {
        val delays = mutableListOf<Long>()
        val factory = ReplyFactory(listOf(HttpReply(429, ByteArray(0), 12), HttpReply(503, ByteArray(0), 12),
            HttpReply(200, "ok".toByteArray(), 2)))
        val response = BoundedHttpTransport(factory, { delays += it }, listOf(1, 2), maxWireBytes = 20,
            maxDecodedBytes = 10).get("https://one.example/eth/v1/beacon/light_client/finality_update")
        assertEquals(listOf(1L, 2L), delays)
        assertEquals(3, response.attempts)
        assertEquals(26L, response.wireBytes)
        assertEquals("ok", response.body.toString(Charsets.UTF_8))
    }

    @Test fun `redirects and non retry statuses are rejected without following them`() {
        val redirect = BoundedHttpTransport(ReplyFactory(listOf(HttpReply(302, ByteArray(0), 0))), {}, emptyList())
        assertFailsWith<IllegalStateException> {
            redirect.get("https://one.example/eth/v1/beacon/light_client/finality_update")
        }.also { assertTrue(it.message!!.startsWith("REDIRECT_REJECTED")) }
        val badRequest = BoundedHttpTransport(ReplyFactory(listOf(HttpReply(400, ByteArray(0), 0))), {}, listOf(0, 0))
        assertFailsWith<IllegalStateException> {
            badRequest.get("https://one.example/eth/v1/beacon/light_client/finality_update")
        }.also { assertEquals("HTTP_STATUS:400", it.message) }
    }

    @Test fun `wire and decoded body caps are enforced`() {
        val tooLargeWire = BoundedHttpTransport(ReplyFactory(listOf(HttpReply(200, ByteArray(11), 11))), {},
            emptyList(), maxWireBytes = 10, maxDecodedBytes = 20)
        assertFailsWith<IllegalStateException> {
            tooLargeWire.get("https://one.example/eth/v1/beacon/light_client/finality_update")
        }
        val tooLargeDecoded = BoundedHttpTransport(ReplyFactory(listOf(HttpReply(200, ByteArray(11), 4, "gzip"))), {},
            emptyList(), maxWireBytes = 10, maxDecodedBytes = 10)
        assertFailsWith<IllegalStateException> {
            tooLargeDecoded.get("https://one.example/eth/v1/beacon/light_client/finality_update")
        }
    }

    @Test fun `source pair requires distinct https operators and standard beacon routes`() {
        val pair = BeaconEndpointPair("https://one.example", "https://two.example")
        assertEquals("https://one.example/eth/v1/beacon/light_client/finality_update",
            pair.url(pair.first, "/eth/v1/beacon/light_client/finality_update"))
        assertFailsWith<IllegalArgumentException> { BeaconEndpointPair("https://same.example", "https://same.example") }
        assertFailsWith<IllegalArgumentException> { pair.url(pair.first, "/eth/v1/node/identity") }
    }

    @Test fun `transport rejects plain http even when called directly`() {
        val unusedFactory = ReplyFactory(emptyList())
        val transport = BoundedHttpTransport(unusedFactory, {}, emptyList())
        assertFailsWith<IllegalArgumentException> {
            transport.get("http://one.example/eth/v1/beacon/light_client/finality_update")
        }.also { assertEquals("HTTPS_REQUIRED", it.message) }
    }

    private class ReplyFactory(private val replies: List<HttpReply>) : HttpExchangeFactory {
        private var index = 0
        override fun create(): HttpExchange = object : HttpExchange {
            override fun get(url: String, acceptGzip: Boolean, connectTimeoutMillis: Int, readTimeoutMillis: Int,
                             maxWireBytes: Int, maxDecodedBytes: Int): HttpReply = replies[index++]
        }
    }
}
