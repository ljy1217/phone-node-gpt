package ethereum

import core.*
import com.google.gson.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class EthereumSyncCommitteeTest {
    private val dir = File("${System.getProperty("user.dir").substringBefore("/adapters/")}/test-vectors/ethereum")
    private val mapper = ObjectMapper()
    private fun fixture(period: Int): JsonNode = mapper.readTree(File(dir, "mainnet-light-client-period-${period}.json"))
    private fun trust(root: JsonNode): TrustSnapshot {
        val keys = root["trustedCommittee"]
        val members = keys.mapIndexed { i, k -> TrustMember(i.toString(), k.asText().removePrefix("0x"), 1L) }
        return TrustSnapshot(root["period"].asLong(), members, chainIdentifier = root["genesisValidatorsRoot"].asText().removePrefix("0x"))
    }
    private fun trust(committee: SyncCommittee, period: Long): TrustSnapshot = TrustSnapshot(period,
        committee.publicKeys.mapIndexed { index, key -> TrustMember(index.toString(), key.hex(), 1L) },
        chainIdentifier = EthereumMainnetForks.GENESIS_VALIDATORS_ROOT)
    private fun lightClientUpdate(root: JsonNode): LightClientUpdate {
        val d = root["update"]["data"]
        fun header(node: JsonNode): BeaconHeader {
            val b = node["beacon"]
            return BeaconHeader(b["slot"].asLong(), b["proposer_index"].asLong(), hexBytes(b["parent_root"].asText()),
                hexBytes(b["state_root"].asText()), hexBytes(b["body_root"].asText()))
        }
        return LightClientUpdate(header(d["attested_header"]), header(d["finalized_header"]),
            hexBytes(d["sync_aggregate"]["sync_committee_bits"].asText()),
            hexBytes(d["sync_aggregate"]["sync_committee_signature"].asText()), d["signature_slot"].asLong(),
            hexBytes(root["forkVersion"].asText()), hexBytes(root["genesisValidatorsRoot"].asText()))
    }

    @Test fun `three real mainnet updates pass BLS aggregate verification and core 2 of 3 gate`() {
        for (period in 1929..1931) {
            val f = fixture(period); val t = trust(f); val update = lightClientUpdate(f)
            assertTrue(update.selected().size >= 342)
            val adapter = EthereumSyncCommitteeAdapter(update, t, sha256("vector-rpc-${period}"))
            val result = VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(EthereumSyncCommitteeEvidenceVerifier())).verify(adapter, t)
            assertEquals(ResultStatus.VERIFIED, result.status, "period ${period}: ${result.reasons}")
            assertEquals(update.finalizedPoint().blockHash, result.record!!.blockHash)
        }
    }

    @Test fun `header SSZ root has fixed 32 byte output`() {
        val f = fixture(1931); val h = lightClientUpdate(f).attestedHeader.hashTreeRoot()
        assertEquals(32, h.size)
    }

    @Test fun `tampered aggregate signature does not verify`() {
        val f = fixture(1931); val t = trust(f); val update = lightClientUpdate(f)
        val ev = update.toEvidence(t, sha256("tamper-check"))
        val altered = ev.copy(signatures = ev.signatures.map { s -> s.copy(signature = s.signature.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }) })
        assertThrows(IllegalArgumentException::class.java) { EthereumSyncCommitteeEvidenceVerifier().assess(altered, t, JvmEd25519Verifier()) }
    }

    @Test fun `real mainnet updates verify committee transitions from 1929 through 1932`() {
        for (period in 1929..1931) {
            val f = fixture(period)
            val t = trust(f)
            val data = f["update"]["data"]
            val update = lightClientUpdate(f)
            val committeeJson = data["next_sync_committee"]
            val committee = SyncCommittee(committeeJson["pubkeys"].map { hexBytes(it.asText()) },
                hexBytes(committeeJson["aggregate_pubkey"].asText()))
            val branch = data["next_sync_committee_branch"].map { hexBytes(it.asText()) }
            val attested = data["attested_header"]["beacon"]
            val signaturePeriod = update.signatureSlot / 8192L
            assertEquals(period.toLong(), signaturePeriod)
            assertTrue(sszMerkleBranchMatches(committee.hashTreeRoot(), branch, 87L, hexBytes(attested["state_root"].asText())))
            val assessment = EthereumSyncCommitteeEvidenceVerifier().assess(
                update.toEvidence(t, "period-transition-$period"), t, JvmEd25519Verifier())
            assertEquals(512L, assessment.totalWeight)
            assertFalse(sszMerkleBranchMatches(committee.hashTreeRoot(), branch, 55L, hexBytes(attested["state_root"].asText())))
            if (period < 1931) {
                val nextFixtureKeys = fixture(period + 1)["trustedCommittee"].map { hexBytes(it.asText()) }
                assertEquals(nextFixtureKeys.map { it.hex() }, committee.publicKeys.map { it.hex() })
            }
            if (period == 1931) {
                val tampered = branch.toMutableList().also { it[0] = it[0].clone().also { n -> n[0] = (n[0].toInt() xor 1).toByte() } }
                assertFalse(sszMerkleBranchMatches(committee.hashTreeRoot(), tampered, 87L, hexBytes(attested["state_root"].asText())))
                val finalized = update.finalizedHeader.hashTreeRoot()
                val finalityBranch = data["finality_branch"].map { hexBytes(it.asText()) }
                assertTrue(sszMerkleBranchMatches(finalized, finalityBranch, 169L, hexBytes(attested["state_root"].asText())))
                val changedFinality = finalityBranch.toMutableList().also { it[0] = it[0].clone().also { n -> n[0] = (n[0].toInt() xor 1).toByte() } }
                assertFalse(sszMerkleBranchMatches(finalized, changedFinality, 169L, hexBytes(attested["state_root"].asText())))
            }
        }
    }

    @Test fun `mainnet execution header branch is checked and mutation is rejected`() {
        val headerJson = JsonParser.parseString(fixture(1931)["update"]["data"]["attested_header"].toString()).asJsonObject
        val config = EthereumLightClientConfig(listOf(
            BeaconApiSource("https://beacon-a.example", "operator-a"),
            BeaconApiSource("https://beacon-b.example", "operator-b")), ByteArray(32), 1931)
        val client = BeaconApiClient(config, BeaconHttpTransport { _, _, _ -> error("not used") }, 100, BeaconRequestControl())
        assertDoesNotThrow { client.parseHeader(headerJson) }
        val mutated = JsonParser.parseString(headerJson.toString()).asJsonObject
        val branch = mutated["execution_branch"].asJsonArray
        val first = branch[0].asString
        branch.set(0, com.google.gson.JsonPrimitive(first.dropLast(1) + if (first.last() == '0') "1" else "0"))
        val error = assertThrows(IllegalArgumentException::class.java) { client.parseHeader(mutated) }
        assertTrue(error.message.orEmpty().contains("EXECUTION_PAYLOAD_BRANCH_INVALID"))
    }

    @Test fun `standard Beacon API updates array parses a real mainnet update`() {
        val data = fixture(1931)["update"]["data"]
        val body = "[{\"version\":\"fulu\",\"data\":${data}}]".toByteArray()
        val source = BeaconApiSource("https://beacon-a.example", "operator-a")
        val config = EthereumLightClientConfig(listOf(source,
            BeaconApiSource("https://beacon-b.example", "operator-b")), ByteArray(32), 1931)
        val client = BeaconApiClient(config, BeaconHttpTransport { _, _, _ -> BeaconHttpResponse(200, body) }, 1_000_000, BeaconRequestControl())
        val updates = client.updates(source, 1931, 1)
        assertEquals(1, updates.size)
        assertEquals(fixture(1931)["update"]["data"]["signature_slot"].asLong(), updates.single().signatureSlot)
        assertEquals(15818818L, updates.single().attestedHeader.slot)
    }

    @Test fun `captured public Beacon updates verify real 1931 to 1932 committee handoff`() {
        val body = javaClass.getResourceAsStream("/live-attempt/updates.body")!!.use { it.readBytes() }
        assertEquals("e984e31b94c2dbdc83f9b296d8e5d28f23a35edce89b0a28fadb5e3a5567a246", sha256(body).hex())
        val source = BeaconApiSource("https://lodestar-mainnet.chainsafe.io", "lodestar-capture")
        // The second config entry only satisfies config validation; only the captured source is replayed here.
        val config = EthereumLightClientConfig(listOf(source,
            BeaconApiSource("https://other-beacon.example", "second-configured-operator")), ByteArray(32), 1931)
        val api = BeaconApiClient(config, BeaconHttpTransport { _, _, _ -> BeaconHttpResponse(200, body) },
            20L * 1024 * 1024, BeaconRequestControl())
        val updates = api.updates(source, startPeriod = 1931, count = 2)
        assertEquals(listOf(15_818_819L, 15_834_566L), updates.map { it.signatureSlot })

        val period1931 = fixture(1931)
        val initialTrust = trust(period1931)
        val committee1932Json = period1931["update"]["data"]["next_sync_committee"]
        val committee1932 = SyncCommittee(committee1932Json["pubkeys"].map { hexBytes(it.asText()) },
            hexBytes(committee1932Json["aggregate_pubkey"].asText()))
        val expectedCommittees = listOf(initialTrust, trust(committee1932, 1932L))
        for ((index, update) in updates.withIndex()) {
            assertEquals("fulu", update.apiVersion)
            assertTrue(hasSyncCommitteeSupermajority(update.syncCommitteeBits))
            val attested = update.attestedHeader
            val rule = config.forkAtSlot(attested.slot)
            val finalized = requireNotNull(update.finalizedHeader)
            assertTrue(sszMerkleBranchMatches(finalized.hashTreeRoot(), requireNotNull(update.finalityBranch),
                rule.finalizedRootGindex, attested.stateRoot), "finality proof ${update.signatureSlot}")
            val next = requireNotNull(update.nextSyncCommittee)
            assertTrue(sszMerkleBranchMatches(next.hashTreeRoot(), requireNotNull(update.nextSyncCommitteeBranch),
                rule.nextCommitteeGindex, attested.stateRoot), "next committee proof ${update.signatureSlot}")

            val domainFork = config.forkAtSlot(ethereumForkVersionSlot(update.signatureSlot)).forkVersion
            val legacy = LightClientUpdate(attested, finalized, update.syncCommitteeBits, update.aggregateSignature,
                update.signatureSlot, domainFork, hexBytes(EthereumMainnetForks.GENESIS_VALIDATORS_ROOT))
            val evidence = legacy.toEvidence(expectedCommittees[index], "captured-lodestar-period-${1931 + index}")
            val assessment = EthereumSyncCommitteeEvidenceVerifier().assess(evidence, expectedCommittees[index], JvmEd25519Verifier())
            assertTrue(assessment.acceptedWeight * 3 >= assessment.totalWeight * 2)
            assertEquals(512L, assessment.totalWeight)

            if (index == 1) {
                assertEquals(1932L, config.periodAt(update.signatureSlot))
                val damagedSignature = legacy.copy(aggregateSignature = legacy.aggregateSignature.clone().also {
                    it[0] = (it[0].toInt() xor 1).toByte()
                }).toEvidence(expectedCommittees[index], "captured-signature-mutation")
                assertThrows(IllegalArgumentException::class.java) {
                    EthereumSyncCommitteeEvidenceVerifier().assess(damagedSignature, expectedCommittees[index], JvmEd25519Verifier())
                }
                val changedBranch = requireNotNull(update.nextSyncCommitteeBranch).toMutableList().also { branch ->
                    branch[0] = branch[0].clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
                }
                assertFalse(sszMerkleBranchMatches(next.hashTreeRoot(), changedBranch, rule.nextCommitteeGindex, attested.stateRoot))
            }
        }
    }

    @Test fun `fork signing boundary uses previous slot fork and period rules reject skips`() {
        val fuluStart = 411_392L * 32L
        val config = EthereumLightClientConfig(listOf(
            BeaconApiSource("https://beacon-a.example", "operator-a"),
            BeaconApiSource("https://beacon-b.example", "operator-b")), ByteArray(32), 1931)
        assertEquals("electra", config.forkAtSlot(ethereumForkVersionSlot(fuluStart)).apiVersion)
        assertEquals("fulu", config.forkAtSlot(ethereumForkVersionSlot(fuluStart + 1)).apiVersion)
        assertEquals(0L, ethereumForkVersionSlot(0))
        assertTrue(isAllowedSignaturePeriod(10, 10, false))
        assertFalse(isAllowedSignaturePeriod(11, 10, false))
        assertTrue(isAllowedSignaturePeriod(11, 10, true))
        assertTrue(isAllowedNextCommitteeAttestedPeriod(10, 10, false))
        assertFalse(isAllowedNextCommitteeAttestedPeriod(11, 10, false))
        assertTrue(isAllowedNextCommitteeAttestedPeriod(11, 10, true))
    }

    @Test fun `signature freshness and checkpoint advancement fail closed at boundaries`() {
        val maximumAge = 8_192L
        assertTrue(isFreshSignatureSlot(10_000L, 10_000L, maximumAge))
        assertTrue(isFreshSignatureSlot(1_808L, 10_000L, maximumAge))
        assertFalse(isFreshSignatureSlot(1_807L, 10_000L, maximumAge))
        assertFalse(isFreshSignatureSlot(10_001L, 10_000L, maximumAge))
        assertFalse(isFreshSignatureSlot(-1L, 10_000L, maximumAge))
        assertTrue(advancesFinalizedSlot(101L, bootstrapSlot = 100L, storedSlot = 100L))
        assertFalse(advancesFinalizedSlot(100L, bootstrapSlot = 100L, storedSlot = 100L))
        assertFalse(advancesFinalizedSlot(110L, bootstrapSlot = 100L, storedSlot = 110L))
    }

    @Test fun `wrong fork version produces a different invalid signing domain`() {
        val f = fixture(1931); val t = trust(f); val update = lightClientUpdate(f)
        val wrongDomain = update.copy(forkVersion = hexBytes("05000000"))
        val evidence = wrongDomain.toEvidence(t, "wrong-fork-domain-test")
        val error = assertThrows(IllegalArgumentException::class.java) {
            EthereumSyncCommitteeEvidenceVerifier().assess(evidence, t, JvmEd25519Verifier())
        }
        assertTrue(error.message.orEmpty().contains("BLS_AGGREGATE_SIGNATURE_INVALID"))
    }

    @Test fun `sync committee quorum boundary is exactly 342 of 512`() {
        fun bits(count: Int): ByteArray = ByteArray(64).also { bytes ->
            for (i in 0 until count) bytes[i / 8] = (bytes[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
        assertFalse(hasSyncCommitteeSupermajority(bits(341)))
        assertTrue(hasSyncCommitteeSupermajority(bits(342)))
    }
}
