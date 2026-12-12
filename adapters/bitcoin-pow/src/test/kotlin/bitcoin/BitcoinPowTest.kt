package bitcoin

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.concurrent.atomic.AtomicLong

class BitcoinPowTest {
    @Test fun parsesMainnetGenesisAndChecksProofOfWork() {
        val header = BitcoinHeader.fromHex(GENESIS)
        assertEquals(0L, header.timestamp - 1_231_006_505L)
        assertEquals(GENESIS_HASH, header.hash)
        BitcoinPowVerifier.checkProofOfWork(header)
    }

    @Test fun rejectsWrongCheckpointAndPreviousLink() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(listOf(BitcoinHeader.fromHex(GENESIS).raw), 0, "00".repeat(32))
        }
        val bad = BitcoinHeader.fromHex(GENESIS).raw.copyOf().also { b -> for (i in 4 until 36) b[i] = 0x11 }
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(listOf(BitcoinHeader.fromHex(GENESIS).raw, bad), 0, GENESIS_HASH)
        }
    }

    @Test fun rejectsInvalidTargetAndProofOfWork() {
        assertThrows(IllegalArgumentException::class.java) { BitcoinHeader.decodeCompactTarget(0x1d80ffffL) }
        val raw = BitcoinHeader.fromHex(GENESIS).raw.copyOf()
        raw[76] = (BitcoinHeader.uint32LE(raw, 76) + 1).toByte()
        val changed = BitcoinHeader.fromBytes(raw)
        assertThrows(IllegalArgumentException::class.java) { BitcoinPowVerifier.checkProofOfWork(changed) }
    }

    @Test fun rawGetterReturnsDefensiveCopyAndCannotDesynchronizeHeaderFields() {
        val parsed = BitcoinHeader.fromHex(GENESIS)
        val originalHash = parsed.hash
        val exposedBytes = parsed.raw
        exposedBytes[76] = (exposedBytes[76].toInt() xor 1).toByte()
        assertEquals(originalHash, parsed.hash)
        BitcoinPowVerifier.checkProofOfWork(parsed)
        assertArrayEquals(BitcoinHeader.hexToBytes(GENESIS), parsed.raw)
        assertThrows(IllegalArgumentException::class.java) { BitcoinPowVerifier.checkProofOfWork(BitcoinHeader.fromBytes(exposedBytes)) }
    }

    @Test fun optimizedVerifyMatchesPreviousFullRehashPathOnMainnetRetargetVector() {
        val fixture = mainnetHeaders()
        val checkpointHeight = 836_640L
        val checkpoint = BitcoinHeader.fromBytes(fixture.first())
        val context = mapOf(checkpointHeight to fixture.first())
        val expected = legacyFullRehashVerify(fixture, checkpointHeight, checkpoint.hash, context)
        val actual = BitcoinPowVerifier.verify(fixture, checkpointHeight, checkpoint.hash, context)
        assertEquals(expected.chainWork, actual.chainWork)
        assertEquals(expected.finalHeader.hash, actual.finalHeader.hash)
        assertEquals(838_662L, checkpointHeight + fixture.lastIndex)
    }

    @Test fun operationCounterConfirmsFourThousandFortyEightToTwoThousandTwentyThreeSha256dCalls() {
        val headers = mainnetHeaders()
        val anchorHeight = 836_640L
        val checkpoint = BitcoinHeader.fromBytes(headers.first())
        val contexts = mapOf(anchorHeight to headers.first())
        val provider = CountingSha256Provider()
        assertTrue(Security.insertProviderAt(provider, 1) > 0)
        try {
            CountingSha256Spi.reset()
            BitcoinPowVerifier.verify(headers, anchorHeight, checkpoint.hash, contexts)
            val optimizedDigestCalls = CountingSha256Spi.digestCalls()
            assertEquals(headers.size.toLong() * 2L, optimizedDigestCalls)

            CountingSha256Spi.reset()
            legacyFullRehashVerify(headers, anchorHeight, checkpoint.hash, contexts)
            val legacyDigestCalls = CountingSha256Spi.digestCalls()
            assertEquals((headers.size * 2L + 2L) * 2L, legacyDigestCalls)
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @Test fun evidenceVerifierRechecksMainnetVectorAndKeepsCanonicalDigestBytes() {
        val headers = mainnetHeaders()
        val anchorHeight = 836_640L
        val anchor = BitcoinHeader.fromBytes(headers.first())
        val final = BitcoinHeader.fromBytes(headers.last())
        val contexts = mapOf(anchorHeight to headers.first())
        val pow = BitcoinPowVerifier.verify(headers, anchorHeight, anchor.hash, contexts)
        val point = FinalizedPoint(anchorHeight + headers.lastIndex, final.hash)
        val rpcHash = "ab".repeat(32)
        val metadata = BitcoinEvidenceMeta(
            anchorHeight, anchor.hash, listOf(point.height + 6, point.height + 6), 6,
            pow.chainWork, contexts
        )
        val evidence = FinalityEvidence.WorkHeaders(point, headers, metadata.encode(), rpcHash, BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(anchorHeight, anchor.hash),
            chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val assessment = BitcoinWorkHeadersEvidenceVerifier().assess(evidence, trust, SignatureVerifier { _, _, _, _ -> false })
        assertTrue(assessment.reasons.isEmpty(), assessment.reasons.toString())

        val prefix = buildString {
            append(evidence.chainIdentifier).append('|').append(evidence.rpcSetHash).append('|')
            append(evidence.workTarget).append('|').append(evidence.checkpoint.height).append('|').append(evidence.checkpoint.blockHash)
        }.toByteArray(Charsets.UTF_8)
        val canonical = ByteArrayOutputStream(prefix.size + headers.sumOf { it.size }).apply {
            write(prefix)
            headers.forEach(::write)
        }.toByteArray()
        val expectedDigest = MessageDigest.getInstance("SHA-256").digest(canonical)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expectedDigest, assessment.evidenceDigest)
    }

    @Test fun retargetContextMustBePresentAndRestartChunkCannotReuseUnlinkedHistoricalContext() {
        val headers = mainnetHeaders()
        val initialHeight = 836_640L
        val checkpoint = BitcoinHeader.fromBytes(headers[0])
        assertThrows(IllegalStateException::class.java) {
            BitcoinPowVerifier.verify(headers, initialHeight, checkpoint.hash)
        }

        // Restart immediately before the real 838,656 retarget boundary. The restarted
        // checkpoint is header 2,015; the historical period-start header is still needed.
        val restartIndex = 2_015
        val restartHeight = initialHeight + restartIndex
        val restartHeaders = headers.drop(restartIndex)
        val restartCheckpoint = BitcoinHeader.fromBytes(restartHeaders.first())
        val failure = assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(
                restartHeaders,
                restartHeight,
                restartCheckpoint.hash,
                mapOf(initialHeight to headers.first())
            )
        }
        assertTrue(failure.message.orEmpty().startsWith("RETARGET_CONTEXT_BEFORE_TRUST_CHECKPOINT:"))
    }

    @Test fun retargetRejectsPoWValidButUnlinkedReferenceHeader() {
        val headers = mainnetHeaders()
        val checkpointHeight = 836_640L
        val checkpoint = BitcoinHeader.fromBytes(headers.first())
        // Header 1 is a real, PoW-valid mainnet header, but it cannot stand in for
        // the trusted checkpoint header at height 836,640.
        BitcoinPowVerifier.checkProofOfWork(BitcoinHeader.fromBytes(headers[1]))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(headers, checkpointHeight, checkpoint.hash,
                mapOf(checkpointHeight to headers[1]))
        }
        assertTrue(failure.message.orEmpty().startsWith("RETARGET_CONTEXT_HEADER_MISMATCH:"))
    }

    @Test fun rejectsCheckpointMutationAndReorgSplice() {
        val headers = mainnetHeaders().take(32)
        val checkpoint = BitcoinHeader.fromBytes(headers.first())
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(headers, 836_640L, "ff".repeat(32))
        }
        val splice = headers.map(ByteArray::copyOf).toMutableList()
        splice[10][4] = (splice[10][4].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(splice, 836_640L, checkpoint.hash)
        }

        val wrongDifficulty = headers.take(3).map(ByteArray::copyOf).toMutableList()
        wrongDifficulty[1][72] = (wrongDifficulty[1][72].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(wrongDifficulty, 836_640L, checkpoint.hash)
        }
    }

    @Test fun verifySnapshotsCallerHeaderArraysBeforeUsingParsedHashes() {
        val input = BitcoinHeader.hexToBytes(GENESIS)
        val expectedHash = BitcoinHeader.fromBytes(input).hash
        val result = BitcoinPowVerifier.verify(listOf(input), 0, expectedHash)
        input.fill(0)
        assertEquals(expectedHash, result.finalHeader.hash)
    }

    @Test fun evidenceVerifierRequiresBitcoinTrustCheckpoint() {
        val evidence = FinalityEvidence.WorkHeaders(
            checkpoint = FinalizedPoint(0, GENESIS_HASH), headers = listOf(BitcoinHeader.fromHex(GENESIS).raw),
            workTarget = BitcoinEvidenceMeta(0, GENESIS_HASH, listOf(6, 6), 6,
                BitcoinHeader.fromHex(GENESIS).work, emptyMap()).encode(),
            rpcSetHash = "ab".repeat(32), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID
        )
        val trust = TrustSnapshot(0, emptyList(), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val result = BitcoinWorkHeadersEvidenceVerifier().assess(evidence, trust, SignatureVerifier { _, _, _, _ -> false })
        assertTrue(result.reasons.contains("BITCOIN_TRUST_CHECKPOINT_REQUIRED"))
    }

    private fun makeHeader(previousDisplayHash: String, bits: Long, timestamp: Long): ByteArray {
        val b = ByteArray(80)
        put32(b, 0, 1)
        val prev = BitcoinHeader.hexToBytes(previousDisplayHash).reversedArray()
        prev.copyInto(b, 4)
        ByteArray(32) { it.toByte() }.copyInto(b, 36)
        put32(b, 68, timestamp)
        put32(b, 72, bits)
        var nonce = 0L
        while (true) {
            put32(b, 76, nonce)
            if (runCatching { BitcoinPowVerifier.checkProofOfWork(BitcoinHeader.fromBytes(b)) }.isSuccess) return b.copyOf()
            nonce++
        }
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { bytes[offset + it] = (value ushr (8 * it)).toByte() }
    }

    /** Reproduces the pre-optimization parse + independent PoW rehash validation flow. */
    private fun legacyFullRehashVerify(
        headers: List<ByteArray>,
        checkpointHeight: Long,
        checkpointHash: String,
        retargetContexts: Map<Long, ByteArray>
    ): BitcoinPowResult {
        val parsed = headers.map(BitcoinHeader::fromBytes)
        require(parsed.first().hash.equals(checkpointHash, true))
        BitcoinPowVerifier.checkProofOfWork(parsed.first())
        var work = parsed.first().work
        var previous = parsed.first()
        for (i in 1 until parsed.size) {
            val height = checkpointHeight + i
            val current = parsed[i]
            require(current.previousHash.equals(previous.hash, true))
            val expected = BitcoinPowVerifier.expectedBits(height, previous, retargetContexts)
            require(current.bits == expected)
            BitcoinPowVerifier.checkProofOfWork(current)
            work = work.add(current.work)
            previous = current
        }
        return BitcoinPowResult(work, previous)
    }

    private fun mainnetHeaders(): List<ByteArray> {
        val candidates = sequenceOf(
            File("test-vectors/bitcoin/mainnet-headers-836640-838662.hex"),
            File("../test-vectors/bitcoin/mainnet-headers-836640-838662.hex"),
            File("../../test-vectors/bitcoin/mainnet-headers-836640-838662.hex")
        )
        val file = candidates.firstOrNull(File::isFile) ?: error("BITCOIN_MAINNET_VECTOR_NOT_FOUND")
        return file.readLines().filter { it.isNotBlank() }.map { BitcoinHeader.hexToBytes(it.trim()) }
    }

    companion object {
        const val GENESIS_HASH = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
        const val GENESIS_BITS = 0x1d00ffffL
        const val GENESIS = "01000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
            "29ab5f49ffff001d1dac2b7c"
    }
}

private class CountingSha256Provider : Provider("Worker1Sha256Counter", "1.0", "Test-only SHA-256 digest counter") {
    init { put("MessageDigest.SHA-256", CountingSha256Spi::class.java.name) }
}

public class CountingSha256Spi : MessageDigestSpi() {
    private val delegate = MessageDigest.getInstance("SHA-256", "SUN")

    override fun engineUpdate(input: Byte) = delegate.update(input)
    override fun engineUpdate(input: ByteArray, offset: Int, len: Int) = delegate.update(input, offset, len)
    override fun engineDigest(): ByteArray {
        calls.incrementAndGet()
        return delegate.digest()
    }
    override fun engineDigest(buf: ByteArray, offset: Int, len: Int): Int {
        val digest = engineDigest()
        require(digest.size <= len)
        digest.copyInto(buf, offset)
        return digest.size
    }
    override fun engineReset() = delegate.reset()
    override fun engineGetDigestLength(): Int = 32

    companion object {
        private val calls = AtomicLong(0)
        fun reset() { calls.set(0) }
        fun digestCalls(): Long = calls.get()
    }
}
