package org.publicphoneverifier.android

import android.content.Context
import core.AttestationRecord
import core.JvmEd25519Verifier
import core.ResultStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class AndroidModuleTest {
    @Test fun runDeadlineIsExactlyFiveMinutes() {
        assertFalse(RunPolicy.timeLimitReached(1_000, 300_999))
        assertTrue(RunPolicy.timeLimitReached(1_000, 301_000))
    }

    @Test fun storedSlotsMustStrictlyAdvanceAndRejectDuplicates() {
        SlotGuard.requireAdvance(null, 10)
        SlotGuard.requireAdvance(10, 11)
        assertFailsWithMessage("DUPLICATE_SLOT") { SlotGuard.requireAdvance(10, 10) }
        assertFailsWithMessage("SLOT_ROLLBACK") { SlotGuard.requireAdvance(11, 10) }
    }

    @Test fun atomicStoreAcceptsVerifiedRecordAndRejectsDuplicateAndRollback() {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = RecordStore(context) { _, _ -> true }
        try {
            val first = fakeRecord(55)
            val key = testKeyInfo()
            store.save(first, byteArrayOf(1, 2), key.hardware, 100, key)
            val saved = store.read()!!
            assertEquals(55L, saved.slot)
            assertEquals(key.keyFingerprint, saved.keyFingerprint)
            assertEquals(key.attestationDigest, saved.attestationDigest)
            assertEquals(key.policyId, saved.attestationPolicyId)
            val envelope = SignedRecordPayload.decode(Base64.getDecoder().decode(
                org.json.JSONObject(File(context.filesDir, "attestation-v1.json").readText()).getString("canonical")))
            assertArrayEquals(first.canonicalBytes(), envelope.recordCanonical)
            assertEquals(key.keyFingerprint, envelope.keyFingerprint)
            assertEquals(key.attestationChallengeHex, envelope.attestationChallenge.joinToString("") { "%02x".format(it.toInt() and 0xff) })
            assertFailsWithMessage("DUPLICATE_SLOT") { store.save(fakeRecord(55), byteArrayOf(1), key.hardware, 101, key) }
            assertFailsWithMessage("SLOT_ROLLBACK") { store.save(fakeRecord(54), byteArrayOf(1), key.hardware, 102, key) }
        } finally {
            File(context.filesDir, "attestation-v1.json").delete()
            File(context.filesDir, "attestation-v1.json.bak").delete()
        }
    }

    @Test fun signingApiHasNoRawByteOrExternalInputOverload() {
        val methods = DeviceSigner::class.java.declaredMethods.filter { it.name == "signRecord" }
        assertEquals(1, methods.size)
        assertArrayEquals(arrayOf(AttestationRecord::class.java), methods.single().parameterTypes)
    }

    @Test fun failedRecordsCannotBeSignedOrStored() {
        assertFailsWithMessage("ONLY_VERIFIED_RECORDS_MAY_BE_SIGNED") {
            DeviceSigner(RuntimeEnvironment.getApplication()).signRecord(fakeRecord(1, status = ResultStatus.UNVERIFIED))
        }
        val context: Context = RuntimeEnvironment.getApplication()
        val store = RecordStore(context) { _, _ -> true }
        assertFailsWithMessage("ONLY_VERIFIED_RECORDS_MAY_BE_STORED") {
            store.save(fakeRecord(1, status = ResultStatus.MISMATCH), byteArrayOf(1), testKeyInfo().hardware, 1, testKeyInfo())
        }
    }

    @Test fun chainIdentifiersCannotEscapePrivateStoreDirectory() {
        val context: Context = RuntimeEnvironment.getApplication()
        assertFailsWithMessage("STORE_CHAIN_ID_INVALID") { RecordStore(context, "../outside") { _, _ -> true } }
        assertFailsWithMessage("STORE_CHAIN_ID_INVALID") { RecordStore(context, "\\\\outside") { _, _ -> true } }
    }

    @Test fun oversizedLocalStoreIsRejectedBeforeJsonParsing() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "attestation-v1.json")
        try {
            file.writeBytes(ByteArray(RecordStore.MAX_STORE_BYTES + 1))
            assertFailsWithMessage("STORE_SIZE_LIMIT_EXCEEDED") { RecordStore(context) { _, _ -> true }.read() }
        } finally {
            file.delete(); File(context.filesDir, "attestation-v1.json.bak").delete()
        }
    }

    @Test fun signedEnvelopeBindsAttestationDigestPolicyAndKeyIdentity() {
        val record = fakeRecord(77)
        val key = testKeyInfo()
        val encoded = SignedRecordPayload.create(record, key)
        val parsed = SignedRecordPayload.decode(encoded)
        assertEquals(key.keyFingerprint, parsed.keyFingerprint)
        assertEquals(key.attestationDigest, parsed.attestationDigest)
        assertEquals(key.policyId, parsed.policyId)
        val changed = key.copy(keyFingerprint = "f".repeat(64))
        val changedPayload = SignedRecordPayload.create(record, changed)
        assertFalse(encoded.contentEquals(changedPayload))
        assertEquals(SignedRecordPayload.UNTRUSTED_POLICY_ID, parsed.policyId)
        val corruptedCertificateBoundPayload = encoded.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertFailsWithMessage("ATTESTATION_DIGEST_MISMATCH") { SignedRecordPayload.decode(corruptedCertificateBoundPayload) }
    }

    @Test fun verifiedRecordCodecReadsCoreCanonicalTupleWithoutMintingApproval() {
        val bytes = java.io.ByteArrayOutputStream().also { buffer ->
            java.io.DataOutputStream(buffer).use { out ->
                out.writeInt(core.VerifiedRunRecord.FORMAT_VERSION)
                fun text(value: String) { val b = value.toByteArray(); out.writeInt(b.size); out.write(b) }
                fun point(position: String, id: String) {
                    text("zefra"); text("mainnet"); text(position); text(id); text(core.sha256(ByteArray(0)))
                }
                text("zefra"); text("mainnet"); text("release-profile"); text("a".repeat(64))
                point("10", "old-root"); point("11", "new-root")
                text("b".repeat(64)); text("c".repeat(64))
                out.writeLong(900); out.writeLong(80); out.writeInt(3); out.writeInt(4)
            }
        }.toByteArray()
        val meta = VerifiedRecordCodec.decode(bytes)
        assertEquals("zefra", meta.chainId)
        assertEquals("mainnet", meta.networkId)
        assertEquals("10", meta.previous.position)
        assertEquals("11", meta.candidate.position)
        assertEquals("new-root", meta.candidate.blockId)
        assertEquals(900L, meta.receivedBytes)
    }

    @Test fun solanaIsTheDefaultAndChainChoicePersists() {
        val context: Context = RuntimeEnvironment.getApplication()
        assertEquals(ChainChoice.SOLANA_COMPAT, NodePreferences.chain(context))
        NodePreferences.saveChain(context, ChainChoice.SOLANA_COMPAT)
        assertEquals(ChainChoice.SOLANA_COMPAT, NodePreferences.chain(context))
        NodePreferences.saveChain(context, ChainChoice.BITCOIN)
        assertEquals(ChainChoice.BITCOIN, NodePreferences.chain(context))
    }

    @Test fun bitcoinSettingsAndEditableHttpsSourcesPersist() {
        val context: Context = RuntimeEnvironment.getApplication()
        val before = NodePreferences.bitcoin(context)
        NodePreferences.saveBitcoin(context, "https://example.org/api", "https://example.net/api",
            (before.checkpoint.height + 1).toString(), "a".repeat(64))
        val after = NodePreferences.bitcoin(context)
        assertEquals(listOf("https://example.org/api", "https://example.net/api"), after.sources)
        assertEquals(before.checkpoint.height + 1, after.checkpoint.height)
        assertEquals("a".repeat(64), after.checkpoint.hash)
    }

    @Test fun ethereumSettingsRequireUserCheckpointAndTwoConfiguredOperators() {
        val context: Context = RuntimeEnvironment.getApplication()
        val root = "a".repeat(64)
        EthereumPreferences.save(context,
            listOf("https://beacon-a.example", "https://beacon-b.example"), listOf("operator-a", "operator-b"), root, "12", "384")
        val loaded = EthereumPreferences.load(context)
        assertEquals(listOf("https://beacon-a.example", "https://beacon-b.example"), loaded.endpoints)
        assertEquals(listOf("operator-a", "operator-b"), loaded.operators)
        assertEquals(root, loaded.checkpointRoot)
        assertEquals(12L, loaded.checkpointPeriod)
        assertEquals(384L, loaded.checkpointSlot)
        assertFailsWithMessage("TWO_DISTINCT_BEACON_OPERATOR_IDS_REQUIRED") {
            EthereumPreferences.save(context, loaded.endpoints, listOf("same", "same"), root, "12")
        }
    }

    @Test fun ethereumCheckpointStoreAdvancesOnlyForwardByPeriod() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "ethereum-checkpoint-v1.json")
        file.delete(); File(context.filesDir, "ethereum-checkpoint-v1.json.bak").delete()
        try {
            val settings = EthereumSettings(listOf("https://a.example", "https://b.example"), listOf("op-a", "op-b"), "a".repeat(64), 4)
            val store = EthereumCheckpointStore(context)
            assertEquals(4L, store.loadOrInitialize(settings).period)
            store.advance(ethereum.EthereumCheckpointCandidate("0x${"b".repeat(64)}", 4, 100, settings.endpoints, 123))
            assertEquals("${"b".repeat(64)}", store.read().root)
            store.advance(ethereum.EthereumCheckpointCandidate("0x${"c".repeat(64)}", 4, 101, settings.endpoints, 124))
            assertEquals(101L, store.read().slot)
            assertFailsWithMessage("ETHEREUM_CHECKPOINT_NOT_ADVANCED") {
                store.advance(ethereum.EthereumCheckpointCandidate("0x${"d".repeat(64)}", 4, 100, settings.endpoints, 4))
            }
            assertFailsWithMessage("ETHEREUM_CHECKPOINT_CANDIDATE_INVALID") {
                store.advance(ethereum.EthereumCheckpointCandidate("0x${"c".repeat(64)}", 3, 90, settings.endpoints, 4))
            }
        } finally { file.delete(); File(context.filesDir, "ethereum-checkpoint-v1.json.bak").delete() }
    }

    @Test fun keyAttestationDescriptionChecksChallengeAndHardwareSecurityLevels() {
        fun extension(attestationLevel: Long, keymasterLevel: Long, challenge: ByteArray, trailingField: Boolean = false): ByteArray {
            val fields = org.bouncycastle.asn1.ASN1EncodableVector().apply {
                add(org.bouncycastle.asn1.ASN1Integer(4))
                add(org.bouncycastle.asn1.ASN1Integer(attestationLevel))
                add(org.bouncycastle.asn1.ASN1Integer(4))
                add(org.bouncycastle.asn1.ASN1Integer(keymasterLevel))
                add(org.bouncycastle.asn1.DEROctetString(challenge))
                add(org.bouncycastle.asn1.DEROctetString(byteArrayOf()))
                add(org.bouncycastle.asn1.DERSequence())
                add(org.bouncycastle.asn1.DERSequence())
                if (trailingField) add(org.bouncycastle.asn1.DERNull.INSTANCE)
            }
            return org.bouncycastle.asn1.DEROctetString(org.bouncycastle.asn1.DERSequence(fields).encoded).encoded
        }
        val challenge = byteArrayOf(1, 2, 3, 4)
        assertEquals("TEE", KeyAttestationVerifier.validateDescription(extension(1, 1, challenge), challenge))
        assertEquals("StrongBox", KeyAttestationVerifier.validateDescription(extension(2, 2, challenge), challenge))
        assertFailsWithMessage("ATTESTATION_CHALLENGE_MISMATCH") {
            KeyAttestationVerifier.validateDescription(extension(1, 1, challenge), byteArrayOf(9))
        }
        assertFailsWithMessage("ATTESTATION_SOFTWARE_SECURITY_LEVEL") {
            KeyAttestationVerifier.validateDescription(extension(0, 1, challenge), challenge)
        }
        assertFailsWithMessage("ATTESTATION_DESCRIPTION_FIELD_COUNT_INVALID") {
            KeyAttestationVerifier.validateDescription(extension(1, 1, challenge, trailingField = true), challenge)
        }
    }

    @Test fun measurementJournalKeepsLegacyRowsAndSeparatesRunsFromVerifiedRuns() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "measurement-journal-v1.json")
        file.delete(); File(context.filesDir, "measurement-journal-v1.json.bak").delete()
        try {
            // Existing v1 rows contain no verification-count or energy fields; they must remain readable.
            file.writeText("""[{"startedAtMillis":${System.currentTimeMillis()},"endedAtMillis":${System.currentTimeMillis()},"batteryStartPercent":80,"batteryEndPercent":79,"temperatureStartTenthsC":321,"temperatureEndTenthsC":322,"bytesReceived":12,"status":"UNAVAILABLE","stopReason":"legacy"}]""")
            val journal = MeasurementJournal(context)
            assertEquals(1, journal.read().size)
            journal.append(context, MeasurementJournal.Start(System.currentTimeMillis(), 80, 321), 456L, "VERIFIED", "done")
            journal.append(context, MeasurementJournal.Start(System.currentTimeMillis(), 80, 321), null, "UNAVAILABLE", "offline")
            val rows = journal.read()
            assertEquals(3, rows.size)
            assertEquals(456L, rows[1].bytesReceived)
            assertEquals("VERIFIED", rows[1].status)
            val daily = journal.daily()
            assertEquals(3, daily.runs)
            assertEquals(1, daily.verifiedRuns)
            assertEquals(468L, daily.knownBytes)
            assertEquals(1, daily.runsWithoutByteCount)
            assertEquals("미측정", daily.additionalBatteryUseLabel)
            assertEquals(-1, daily.observedBatteryLevelDeltaPercent)
            assertEquals(-1, daily.batteryDeltaPercent) // compatibility alias; not app-attributable usage
            val export = journal.exportText()
            assertTrue(export.contains("전체 작업: 3회 · 검증 완료: 1회"))
            assertTrue(export.contains("앱 추가 배터리 사용량: 미측정"))
            assertTrue(export.contains("작업 전후 관측 잔량 변화 합: -1% (정수 잔량 차이의 합이며 앱 소비량 아님)"))
            assertFalse(export.contains("추가 배터리 사용량: -1%"))
        } finally { file.delete(); File(context.filesDir, "measurement-journal-v1.json.bak").delete() }
    }

    @Test fun checkpointStorageAllowsForwardOnlyAndRejectsRollback() {
        val store = CheckpointStore(RuntimeEnvironment.getApplication())
        val first = store.getOrCreateDefault()
        store.saveUserCheckpoint(first.height + 1, "1".repeat(64))
        assertEquals(first.height + 1, store.read().height)
        assertFailsWithMessage("CHECKPOINT_ROLLBACK") { store.saveUserCheckpoint(first.height, first.hash) }
        assertFailsWithMessage("CHECKPOINT_HASH_CONFLICT") { store.saveUserCheckpoint(first.height + 1, "2".repeat(64)) }
    }

    @Test fun automaticCheckpointAdvanceRequiresVerifiedBitcoinRecord() {
        val context: Context = RuntimeEnvironment.getApplication()
        val recordFile = File(context.filesDir, "attestation-v1.json")
        val checkpointFile = File(context.filesDir, "bitcoin-checkpoint-v1.json")
        recordFile.delete(); File(context.filesDir, "attestation-v1.json.bak").delete(); checkpointFile.delete()
        val testRecordStore = RecordStore(context) { _, _ -> true }
        val store = CheckpointStore(context) { null }
        val anchor = store.getOrCreateDefault()
        val verified = fakeRecord(anchor.height + 1, chainId = "bitcoin-mainnet", hash = "b".repeat(64))
        store.advanceAfterVerified(verified)
        assertEquals(anchor.height + 1, store.read().height)
        assertEquals("b".repeat(64), store.read().hash)
        assertFailsWithMessage("BITCOIN_VERIFIED_RECORD_REQUIRED") {
            store.advanceAfterVerified(fakeRecord(anchor.height + 2, chainId = "solana-mainnet", hash = "c".repeat(64)))
        }
        // Simulate a crash after the signed record was saved but before the checkpoint file advanced.
        checkpointFile.delete()
        val keyInfo = testKeyInfo()
        testRecordStore.save(verified, byteArrayOf(1), keyInfo.hardware, 200, keyInfo)
        val recovered = CheckpointStore(context) { testRecordStore.read() }.getOrCreateDefault()
        assertEquals(verified.slot, recovered.height)
        recordFile.delete(); File(context.filesDir, "attestation-v1.json.bak").delete(); checkpointFile.delete()
    }

    @Test fun windowInsetsAreAppliedToTheScreenRootPadding() {
        val view = android.view.View(RuntimeEnvironment.getApplication()).apply { setPadding(4, 8, 6, 10) }
        WindowInsetPolicy.install(view)
        val insets = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars(), androidx.core.graphics.Insets.of(1, 26, 1, 24))
            .build()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(view, insets)
        assertEquals(5, view.paddingLeft); assertEquals(34, view.paddingTop)
        assertEquals(7, view.paddingRight); assertEquals(34, view.paddingBottom)
    }

    @Test fun androidVerifierMatchesJvmVerifierOnCapturedTransactions() {
        val base = sequenceOf("../..", "..", ".")
            .map(::File).firstOrNull { it.resolve("test-vectors/real").isDirectory }
            ?: error("MOBILE1_TEST_VECTORS_NOT_FOUND")
        val fixtures = base.resolve("test-vectors/real").listFiles { f -> f.extension == "json" && f.name.startsWith("vote-") }!!.sortedBy { it.name }
        assertTrue("expected at least 20 captured transaction vectors", fixtures.size >= 20)
        val android = AndroidEd25519Verifier()
        val jvm = JvmEd25519Verifier()
        assertFalse(android.verify("Ed25519", ByteArray(31), ByteArray(0), ByteArray(64)))
        assertFalse(android.verify("Ed25519", ByteArray(32), ByteArray(0), ByteArray(63)))
        assertFalse(android.verify("unsupported", ByteArray(32), ByteArray(0), ByteArray(64)))
        var checked = 0
        fixtures.forEach { f ->
            val json = org.json.JSONObject(f.readText())
            val tx = java.util.Base64.getDecoder().decode(json.getString("rawTransactionBase64"))
            val parsed = parseSignatures(tx)
            assertTrue("${f.name}: no signatures parsed", parsed.isNotEmpty())
            parsed.forEach { (pub, message, signature) ->
                val a = android.verify("Ed25519", pub, message, signature)
                val b = jvm.verify("Ed25519", pub, message, signature)
                assertEquals("${f.name}: Ed25519 result differs", b, a)
                assertTrue("${f.name}: captured signature must verify", a)
                if (checked == 0) {
                    val changed = signature.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
                    assertFalse("one-bit signature mutation must be rejected", android.verify("Ed25519", pub, message, changed))
                }
                checked++
            }
        }
        assertTrue("no signatures exercised", checked > 0)
    }

    private fun parseSignatures(tx: ByteArray): List<Triple<ByteArray, ByteArray, ByteArray>> {
        var p = 0
        val (count, next) = shortVec(tx, p); p = next
        require(count in 1..64 && p + 64 * count < tx.size)
        val signatures = List(count) { tx.copyOfRange(p + 64 * it, p + 64 * (it + 1)) }
        p += 64 * count
        val messageStart = p
        val first = tx[p++].toInt() and 255
        require(first and 128 == 0) { "VERSIONED_TX_UNSUPPORTED_IN_FIXTURE" }
        val required = first
        p += 2
        val (keysCount, keyNext) = shortVec(tx, p); p = keyNext
        val keys = List(keysCount) { tx.copyOfRange(p + it * 32, p + (it + 1) * 32) }
        p += keysCount * 32 + 32
        return (0 until minOf(required, signatures.size)).map { i ->
            Triple(keys[i], tx.copyOfRange(messageStart, tx.size), signatures[i])
        }
    }

    private fun shortVec(bytes: ByteArray, start: Int): Pair<Int, Int> {
        var p = start; var value = 0; var shift = 0
        while (true) {
            require(p < bytes.size && shift <= 21)
            val b = bytes[p++].toInt() and 255
            value = value or ((b and 127) shl shift)
            if (b and 128 == 0) return value to p
            shift += 7
        }
    }

    private fun testKeyInfo(): DeviceSigner.KeyInfo {
        val challenge = ByteArray(32) { (it + 1).toByte() }
        val chain = listOf("AQ==", "Ag==")
        val ders = chain.map { Base64.getDecoder().decode(it) }
        val hex = challenge.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return DeviceSigner.KeyInfo("test-key", "TEE (test; trust unverified)", hex, chain,
            "0".repeat(64), SignedRecordPayload.attestationDigest(challenge, ders))
    }

    private fun fakeRecord(slot: Long, chainId: String = "bitcoin-mainnet", hash: String = "hash-$slot",
                           status: ResultStatus = ResultStatus.VERIFIED) = object : AttestationRecord {
        override val slot = slot
        override val blockHash = hash
        override val voteSignaturesHash = "votes"
        override val stakeNumerator = 2L
        override val stakeDenominator = 3L
        override val rpcListHash = "rpcs"
        override val status = status
        override val recordFormatVersion = 1
        override val chainIdentifier = chainId
        override val adapterName = "test"
        override val trustEpoch = 1L
        override val trustSnapshotHash = "snapshot"
        override val blockHashSource = "test"
        override fun canonicalBytes() = "$slot\n$hash\nvotes\n2/3\nrpcs\n${status.name.lowercase()}\n1\n$chainId\ntest\n1\nsnapshot\ntest".toByteArray()
    }

    private fun assertFailsWithMessage(expected: String, block: () -> Unit) {
        try { block(); fail("expected $expected") } catch (e: IllegalArgumentException) { assertEquals(expected, e.message) }
    }
}
