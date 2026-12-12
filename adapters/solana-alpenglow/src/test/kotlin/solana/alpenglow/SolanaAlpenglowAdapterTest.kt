package solana.alpenglow

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.math.BigInteger

class SolanaAlpenglowAdapterTest {
    private val certificate = resource("vectors/pipe-mainnet-slot-478807913.json")
    private val rpcRankMap = resource("vectors/official-rankmap-epoch-1108.json")
    private val pipeRankMap = resource("vectors/pipe-voters-epoch-1108.json")
    private val base = "https://pipe-a.invalid/solana-data/alpenglow"
    private val secondBase = "https://pipe-b.invalid/solana-data/alpenglow"
    private val blockId = "JC3qWSbzDZkjkrhnY8wKrm62ndh8oz46eQzUFyH24upR"

    @Test fun `supplied actual mainnet certificate verifies through adapter and core engine`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val adapter = adapter(transport)
        val trust = adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        val result = VerificationEngine(SignatureVerifier { _, _, _, _ -> false }, evidenceVerifiers=listOf(adapter.evidenceVerifier))
            .verify(adapter, trust)
        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(478807913L, result.record?.slot)
        assertTrue(result.record!!.voteSignaturesHash.startsWith("trust=user-pinned-rank-map;source-comparison-only;sha256="))
        assertEquals(646, trust.members.size)
        assertEquals(4, transport.rankMapReads)
        assertEquals(4, transport.certificateReads)
    }

    @Test fun `actual certificate reaches core verified record through mobile plugin gateway`() {
        val trusted = anchor()
        val plugin = SolanaMobilePlugin()
        val chain = SolanaMobilePlugin.CHAIN
        val current = ChainCheckpoint(chain, "478807912", blockId)
        val trustAnchor = TrustAnchor(chain, current, "test-user-pinned-rankmap-v1",
            SolanaMobilePlugin.trustPinPayload(trusted.epoch, trusted.commitmentHash))
        val sources = listOf(
            SourceDescriptor(SourceIdentity("solana-cert-0", "pipe-a", "solana-mainnet-beta", IdentityAssurance.USER_DECLARED),
                base, SolanaMobilePlugin.CERTIFICATE_ROUTE),
            SourceDescriptor(SourceIdentity("solana-cert-1", "pipe-b", "solana-mainnet-beta", IdentityAssurance.USER_DECLARED),
                secondBase, SolanaMobilePlugin.CERTIFICATE_ROUTE),
            SourceDescriptor(SourceIdentity("solana-rankmap-0", "pipe-a", "solana-mainnet-beta", IdentityAssurance.USER_DECLARED),
                base, SolanaMobilePlugin.RANKMAP_ROUTE),
            SourceDescriptor(SourceIdentity("solana-rankmap-1", "solana-rpc", "solana-mainnet-beta", IdentityAssurance.USER_DECLARED),
                "https://api.mainnet-beta.solana.com", SolanaMobilePlugin.RANKMAP_ROUTE)
        )
        val transport = object : EvidenceTransport {
            override fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl): EvidenceResponse {
                val body = when {
                    request.method == "POST" -> rpcRankMap
                    source.identity.sourceId == "solana-rankmap-0" -> pipeRankMap
                    request.operation == "index.json" ->
                        """{"cluster":"mainnet-beta","newest_finalized":{"slot":478807913,"block_id":"$blockId"}}"""
                    request.operation == "478807913.json?signers=1" -> certificate
                    else -> error("Unexpected mobile evidence route: ${request.sourceId}/${request.operation}")
                }.toByteArray()
                val sent = request.payload?.size?.toLong() ?: 0L
                control.reserveAttempt(sent)
                control.recordReceived(body.size.toLong())
                return EvidenceResponse(request.chain, request.sourceId, 200, body,
                    body.size.toLong(), sent, 1, "application/json")
            }
        }
        val result = MobileVerifier(mapOf(chain to plugin), transport).verify(
            MobileVerificationRequest(trustAnchor, current, sources,
                RunBudget(32, 64, 512_000, 1_800_000, 64_000, 180_000))
        )

        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(ResultStatus.VERIFIED, result.proofStatus)
        assertEquals(478807913L, result.verifiedRecord?.verifiedCheckpoint?.position?.toLong())
        assertEquals(blockId, result.verifiedRecord?.verifiedCheckpoint?.blockId)
        assertNotNull(result.candidateUpdate)
        assertTrue(result.requestCount > 0)
    }

    @Test fun `certificate tip and proof must match across both configured hosts`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap, secondTipBlockId = "11111111111111111111111111111111")
        val adapter = adapter(transport)
        val error = assertThrows(EvidenceMismatchException::class.java) {
            adapter.latestFinalized()
        }
        assertEquals("CERTIFICATE_SOURCE_MISMATCH", error.reason)
        assertEquals(2, transport.indexReads)
        assertEquals(0, transport.certificateReads)
    }

    @Test fun `one unavailable certificate source fails closed without fallback`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap, secondIndexStatus = 503)
        val adapter = adapter(transport)
        assertThrows(HttpStatusException::class.java) { adapter.latestFinalized() }
        assertEquals(2, transport.indexReads)
        assertEquals(0, transport.certificateReads)
    }

    @Test fun `certificate proof payload disagreement is rejected before threshold assessment`() {
        val changedSignature = certificate.replace("b3eac662813816a66bc8ea23076b71ee", "03eac662813816a66bc8ea23076b71ee")
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap, secondCertificate = changedSignature)
        val adapter = adapter(transport)
        val error = assertThrows(EvidenceMismatchException::class.java) { adapter.latestFinalized() }
        assertEquals("CERTIFICATE_SOURCE_MISMATCH", error.reason)
        assertEquals(2, transport.certificateReads)
    }

    @Test fun `certificate source list requires two distinct hosts`() {
        assertThrows(IllegalArgumentException::class.java) {
            SolanaAlpenglowConfig(certificateSources = listOf(base), rankMapSources = listOf(base, "https://api.mainnet-beta.solana.com"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SolanaAlpenglowConfig(certificateSources = listOf(base, "https://pipe-a.invalid/other/alpenglow"),
                rankMapSources = listOf(base, "https://api.mainnet-beta.solana.com"))
        }
    }

    @Test fun `slot block id signature and bitmap mutations never verify`() {
        val mutations = listOf<(String) -> String>(
            { json -> json.replace("\"slot\":478807913", "\"slot\":478807912") },
            { json -> json.replace(blockId, "11111111111111111111111111111111") },
            { json -> json.replace("b3eac662813816a66bc8ea23076b71ee", "03eac662813816a66bc8ea23076b71ee") },
            { json -> json.replaceFirst("008602ff", "008602fe") }
        )
        mutations.forEach { mutate ->
            val changed = mutate(certificate)
            val result = runVerification(FixtureTransport(changed, pipeRankMap, rpcRankMap))
            assertNotEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        }
    }

    @Test fun `rankmap disagreement is rejected`() {
        val altered = rpcRankMap.replace("16271658780451831", "16271658780451832")
        val adapter = adapter(FixtureTransport(certificate, pipeRankMap, altered))
        assertThrows(RuntimeException::class.java) {
            adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }
    }

    @Test fun `two matching rankmap sources without a pinned trust anchor are not trusted`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val config = SolanaAlpenglowConfig(
            certificateSources=listOf(base, secondBase),
            rankMapSources=listOf(base, "https://api.mainnet-beta.solana.com")
        )
        val error = assertThrows(RuntimeException::class.java) {
            SolanaAlpenglowAdapter(config, transport).refreshTrust(
                TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta")
            )
        }
        assertTrue(error.message.orEmpty().contains("RANK_MAP_TRUST_ANCHOR_REQUIRED"), error.message)
    }

    @Test fun `matching but altered rankmaps do not match the pinned commitment`() {
        val pipe = com.google.gson.JsonParser.parseString(pipeRankMap).asJsonObject
        val pipeRows = pipe.getAsJsonArray("accounts")
        val pipeFirst = pipeRows[0].asJsonObject
        pipeFirst.addProperty("stake", pipeFirst.get("stake").asLong + 1)
        pipe.addProperty("total_stake", pipe.get("total_stake").asLong + 1)

        val rpc = com.google.gson.JsonParser.parseString(rpcRankMap).asJsonObject
        val rpcMap = rpc.getAsJsonObject("result").getAsJsonObject("value")
        val rpcFirst = rpcMap.getAsJsonArray("validators")[0].asJsonObject
        rpcFirst.addProperty("stake", rpcFirst.get("stake").asLong + 1)
        rpcMap.addProperty("totalStake", rpcMap.get("totalStake").asLong + 1)

        val error = assertThrows(RuntimeException::class.java) {
            adapter(FixtureTransport(certificate, pipe.toString(), rpc.toString()))
                .refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }
        assertTrue(error.message.orEmpty().contains("RANK_MAP_TRUST_ANCHOR_MISMATCH"), error.message)
    }

    @Test fun `slow finality evidence without independently checked pair is unverified`() {
        val root = com.google.gson.JsonParser.parseString(certificate).asJsonObject
        root.getAsJsonObject("finalization").addProperty("kind", "slow-finalization")
        val result = runVerification(FixtureTransport(root.toString(), pipeRankMap, rpcRankMap))
        assertNotEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertTrue(result.reasons.any { it.contains("UNVERIFIED_UNKNOWN_CERTIFICATE_KIND") }, result.reasons.toString())
    }

    @Test fun `bitmap rank count mismatch is rejected`() {
        val changed = certificate.replaceFirst("008602ff", "008702ff")
        val result = runVerification(FixtureTransport(changed, pipeRankMap, rpcRankMap))
        assertNotEquals(ResultStatus.VERIFIED, result.status)
        assertTrue(result.reasons.any { it.contains("RANK_COUNT") || it.contains("MISMATCH") })
    }

    @Test fun `duplicate ranks and duplicate bls keys are not counted twice`() {
        assertEquals(listOf(1, 3), uniqueSignerRanks(listOf(3, 1, 3, 1), 5))
        val members = listOf(
            RankMember(0, "v0", "n0", byteArrayOf(1), 60),
            RankMember(1, "v1", "n1", byteArrayOf(1), 40)
        )
        val keys = members.map { it.blsPublicKey.joinToString("") { b -> "%02x".format(b) } }
        assertEquals(1, keys.distinct().size)
        assertEquals(BigInteger.valueOf(60), acceptedUniqueKeyStake(members))
        assertThrows(IllegalArgumentException::class.java) { uniqueSignerRanks(listOf(5), 5) }
    }

    @Test fun `80 and 60 percent thresholds use exact integer comparison`() {
        assertTrue(stakeMeetsThreshold(BigInteger.valueOf(800), BigInteger.valueOf(1000), 4, 5))
        assertFalse(stakeMeetsThreshold(BigInteger.valueOf(799), BigInteger.valueOf(1000), 4, 5))
        assertTrue(stakeMeetsThreshold(BigInteger.valueOf(600), BigInteger.valueOf(1000), 3, 5))
        assertFalse(stakeMeetsThreshold(BigInteger.valueOf(599), BigInteger.valueOf(1000), 3, 5))
    }

    @Test fun `timeout and oversized responses are rejected`() {
        val timeoutTransport = object : RpcJsonTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = throw SocketTimeoutException("test timeout")
            override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = throw SocketTimeoutException("test timeout")
        }
        val timedAdapter = adapter(timeoutTransport)
        assertThrows(SocketTimeoutException::class.java) {
            timedAdapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }

        val oversized = UrlGetTransport(openConnection={ FakeConnection(it, 200, "12345") }, sleepMillis={})
        assertThrows(HttpBodyTooLargeException::class.java) { oversized.get("https://example.org/x", 1, 4) }
    }


    @Test fun `run data limit is enforced across responses`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val limited = SolanaAlpenglowAdapter(
            SolanaAlpenglowConfig(
                certificateSources=listOf(base, secondBase),
                rankMapSources=listOf(base, "https://api.mainnet-beta.solana.com"),
                trustedRankMapAnchor=anchor(),
                dataLimitBytes=64
            ), transport
        )
        assertThrows(DataLimitExceededException::class.java) {
            limited.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }
    }

    @Test fun `429 and 503 retries use 1 2 4 seconds and stop after three retries`() {
        val statuses = ArrayDeque(listOf(429, 503, 429, 200))
        val waits = mutableListOf<Long>()
        val transport = UrlGetTransport(openConnection={ url -> FakeConnection(url, statuses.removeFirst(), "ok") }, sleepMillis={ waits += it })
        val response = transport.get("https://example.org/x", 30, 100)
        assertEquals(200, response.status)
        assertArrayEquals("ok".toByteArray(), response.body)
        assertEquals(listOf(1000L, 2000L, 4000L), waits)

        val beforeBusy = waits.size
        val allBusy = UrlGetTransport(openConnection={ url -> FakeConnection(url, 429, "busy") }, sleepMillis={ waits += it })
        assertEquals(429, allBusy.get("https://example.org/x", 30, 100).status)
        assertEquals(beforeBusy + 3, waits.size)
    }

    @Test fun `retry response bodies share one response cap and are reported cumulatively`() {
        val statuses = ArrayDeque(listOf(429 to "x", 200 to "y"))
        val waits = mutableListOf<Long>()
        val transport = UrlGetTransport(
            openConnection = { url -> val (status, text) = statuses.removeFirst(); FakeConnection(url, status, text) },
            sleepMillis = { waits += it }
        )
        val response = transport.get("https://example.org/x", 30, 4)
        assertEquals(200, response.status)
        assertArrayEquals("y".toByteArray(), response.body)
        assertEquals(2L, response.responseBytesReceived)
        assertEquals(2, response.attempts)
        assertEquals(listOf(1_000L), waits)

        val oversizedStatuses = ArrayDeque(listOf(429 to "xx", 200 to "yy"))
        val oversized = UrlGetTransport(openConnection = { url ->
            val (status, text) = oversizedStatuses.removeFirst(); FakeConnection(url, status, text)
        }, sleepMillis = {})
        assertThrows(HttpBodyTooLargeException::class.java) { oversized.get("https://example.org/x", 30, 3) }
    }

    @Test fun `retry delay cannot exceed logical request deadline`() {
        var created = 0
        val transport = UrlGetTransport(
            openConnection = { url -> created++; FakeConnection(url, 503, "busy") },
            sleepMillis = { fail("no retry delay should start if it cannot fit in deadline") }
        )
        assertThrows(SocketTimeoutException::class.java) { transport.get("https://example.org/x", 1, 100) }
        assertEquals(1, created)
    }

    private fun adapter(http: HttpGetTransport) = SolanaAlpenglowAdapter(
        SolanaAlpenglowConfig(
            certificateSources=listOf(base, secondBase),
            rankMapSources=listOf(base, "https://api.mainnet-beta.solana.com"),
            trustedRankMapAnchor=anchor(),
            dataLimitBytes=2_000_000
        ), http
    )

    private fun runVerification(http: HttpGetTransport): VerificationResult {
        val adapter = adapter(http)
        val trust = adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        return VerificationEngine(SignatureVerifier { _, _, _, _ -> false }, evidenceVerifiers=listOf(adapter.evidenceVerifier)).verify(adapter, trust)
    }

    private fun anchor(): RankMapTrustAnchor {
        val map = PipeVotersRankMapProvider().fetch(base, 1108, 478807913) { _, _ -> pipeRankMap }
        return RankMapTrustAnchor(1108, "solana:mainnet-beta", rankMapCommitmentHash(map))
    }

    private fun resource(path: String) = javaClass.classLoader.getResource(path)!!.readText()

    private inner class FixtureTransport(
        private val certificate: String,
        private val pipeRankMap: String,
        private val rpcRankMap: String,
        private val secondTipBlockId: String? = null,
        private val secondCertificate: String? = null,
        private val secondIndexStatus: Int = 200
    ) : RpcJsonTransport {
        var rankMapReads = 0
        var indexReads = 0
        var certificateReads = 0
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = when {
            url.endsWith("/index.json") -> {
                indexReads++
                if (url.startsWith(secondBase) && secondIndexStatus != 200) RpcResponse(secondIndexStatus, ByteArray(0))
                else {
                    val block = if (url.startsWith(secondBase)) secondTipBlockId ?: blockId else blockId
                    RpcResponse(200, """{"cluster":"mainnet-beta","newest_finalized":{"slot":478807913,"block_id":"$block"}}""".toByteArray())
                }
            }
            url.contains("/478807913.json") -> {
                certificateReads++
                val body = if (url.startsWith(secondBase)) secondCertificate ?: certificate else certificate
                RpcResponse(200, body.toByteArray())
            }
            url.contains("/voters/1108.json") -> { rankMapReads++; RpcResponse(200, pipeRankMap.toByteArray()) }
            else -> error("Unexpected URL $url")
        }
        override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
            rankMapReads++
            return RpcResponse(200, rpcRankMap.toByteArray())
        }
    }

    private class FakeConnection(url: URL, private val code: Int, private val text: String) : HttpURLConnection(url) {
        init { instanceFollowRedirects = false }
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getInputStream() = ByteArrayInputStream(text.toByteArray())
        override fun getErrorStream() = if (code >= 400) ByteArrayInputStream(text.toByteArray()) else null
    }
}
