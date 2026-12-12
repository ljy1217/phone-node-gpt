package bitcoin

import java.math.BigInteger
import java.security.MessageDigest

/** Parsed Bitcoin mainnet block header. Raw bytes retain the 80-byte wire order. */
class BitcoinHeader private constructor(
    private val rawBytes: ByteArray,
    val version: Long,
    val previousHash: String,
    val merkleRoot: String,
    val timestamp: Long,
    val bits: Long,
    val nonce: Long,
    val hash: String
) {
    /** Return a defensive copy so callers cannot desynchronize raw bytes from parsed fields/hash. */
    val raw: ByteArray get() = rawBytes.copyOf()
    val target: BigInteger get() = decodeCompactTarget(bits)
    val work: BigInteger get() = BLOCK_WORK_DIVIDEND.divide(target.add(BigInteger.ONE))

    companion object {
        const val HEADER_BYTES = 80
        val POW_LIMIT: BigInteger = BigInteger("00000000ffffffffffffffffffffffffffffffffffffffffffffffffffffffff", 16)
        private val BLOCK_WORK_DIVIDEND = BigInteger.ONE.shiftLeft(256)

        fun fromHex(hex: String): BitcoinHeader {
            require(hex.length == HEADER_BYTES * 2 && hex.all { it.digitToIntOrNull(16) != null }) { "HEADER_HEX_INVALID" }
            return fromBytes(hexToBytes(hex))
        }

        fun fromBytes(bytes: ByteArray): BitcoinHeader {
            require(bytes.size == HEADER_BYTES) { "HEADER_SIZE_INVALID" }
            val copy = bytes.copyOf()
            val doubleHash = sha256d(copy)
            return BitcoinHeader(
                rawBytes = copy,
                version = uint32LE(copy, 0),
                previousHash = copy.copyOfRange(4, 36).reversedArray().toHex(),
                merkleRoot = copy.copyOfRange(36, 68).reversedArray().toHex(),
                timestamp = uint32LE(copy, 68),
                bits = uint32LE(copy, 72),
                nonce = uint32LE(copy, 76),
                hash = doubleHash.reversedArray().toHex()
            )
        }

        fun decodeCompactTarget(compact: Long): BigInteger {
            require(compact in 0..0xffff_ffffL) { "BITS_OUT_OF_RANGE" }
            val size = ((compact ushr 24) and 0xff).toInt()
            val word = compact and 0x007f_ffffL
            val negative = word != 0L && (compact and 0x0080_0000L) != 0L
            val overflow = word != 0L && (size > 34 || (word > 0xffL && size > 33) || (word > 0xffffL && size > 32))
            require(!negative) { "TARGET_NEGATIVE" }
            require(!overflow) { "TARGET_OVERFLOW" }
            val target = if (size <= 3) BigInteger.valueOf(word ushr (8 * (3 - size)))
            else BigInteger.valueOf(word).shiftLeft(8 * (size - 3))
            require(target.signum() > 0) { "TARGET_ZERO" }
            require(target <= POW_LIMIT) { "TARGET_ABOVE_POW_LIMIT" }
            return target
        }

        fun encodeCompactTarget(target: BigInteger): Long {
            require(target.signum() > 0 && target <= POW_LIMIT) { "TARGET_OUT_OF_RANGE" }
            var size = (target.bitLength() + 7) / 8
            var compact = if (size <= 3) target.toLong() shl (8 * (3 - size))
            else target.shiftRight(8 * (size - 3)).toLong()
            if ((compact and 0x0080_0000L) != 0L) { compact = compact ushr 8; size++ }
            return (compact and 0x007f_ffffL) or (size.toLong() shl 24)
        }

        fun sha256d(bytes: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(digest.digest(bytes))
        }

        fun uint32LE(bytes: ByteArray, offset: Int): Long =
            (bytes[offset].toLong() and 0xff) or
                ((bytes[offset + 1].toLong() and 0xff) shl 8) or
                ((bytes[offset + 2].toLong() and 0xff) shl 16) or
                ((bytes[offset + 3].toLong() and 0xff) shl 24)

        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0 && hex.all { it.digitToIntOrNull(16) != null }) { "HEX_INVALID" }
            return ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

data class BitcoinPowResult(val chainWork: BigInteger, val finalHeader: BitcoinHeader)

/** Mainnet consensus checks for a trusted anchor and the contiguous headers after it. */
object BitcoinPowVerifier {
    const val RETARGET_INTERVAL = 2016L
    const val TARGET_TIMESPAN_SECONDS = 14L * 24 * 60 * 60
    private const val MIN_TIMESPAN_SECONDS = TARGET_TIMESPAN_SECONDS / 4
    private const val MAX_TIMESPAN_SECONDS = TARGET_TIMESPAN_SECONDS * 4

    /** headers must start with the trusted checkpoint header and continue without gaps. */
    fun verify(
        headers: List<ByteArray>,
        checkpointHeight: Long,
        checkpointHash: String,
        retargetStartHeaders: Map<Long, ByteArray> = emptyMap()
    ): BitcoinPowResult {
        require(checkpointHeight >= 0 && headers.isNotEmpty()) { "HEADER_CHAIN_EMPTY" }
        val parsed = headers.map(BitcoinHeader::fromBytes)
        // Each element is a private copy created above. Keep digest reuse local to this call;
        // locate retarget context by offset instead of allocating a height->header map.
        val first = parsed.first()
        require(first.hash.equals(checkpointHash, true)) { "CHECKPOINT_HEADER_HASH_MISMATCH" }
        checkProofOfWorkFromParsedHash(first)
        var totalWork = first.work
        var previous = first

        for (index in 1 until parsed.size) {
            val height = Math.addExact(checkpointHeight, index.toLong())
            val current = parsed[index]
            require(current.previousHash.equals(previous.hash, true)) { "PREVIOUS_HASH_MISMATCH:$height" }
            val expected = expectedBitsForVerifiedChain(height, previous, retargetStartHeaders, parsed, checkpointHeight)
            require(current.bits == expected) { "DIFFICULTY_BITS_MISMATCH:$height" }
            checkProofOfWorkFromParsedHash(current)
            totalWork = totalWork.add(current.work)
            previous = current
        }
        return BitcoinPowResult(totalWork, previous)
    }

    fun expectedBits(height: Long, previous: BitcoinHeader, retargetStartHeaders: Map<Long, ByteArray>): Long {
        require(height > 0) { "HEIGHT_INVALID" }
        if (height % RETARGET_INTERVAL != 0L) return previous.bits
        val startHeight = height - RETARGET_INTERVAL
        val startBytes = retargetStartHeaders[startHeight] ?: error("RETARGET_CONTEXT_MISSING:$startHeight")
        val first = BitcoinHeader.fromBytes(startBytes)
        checkProofOfWork(first)
        val actualSpan = (previous.timestamp - first.timestamp).coerceIn(MIN_TIMESPAN_SECONDS, MAX_TIMESPAN_SECONDS)
        val adjusted = previous.target.multiply(BigInteger.valueOf(actualSpan)).divide(BigInteger.valueOf(TARGET_TIMESPAN_SECONDS))
            .coerceAtMost(BitcoinHeader.POW_LIMIT)
        return BitcoinHeader.encodeCompactTarget(adjusted)
    }

    fun checkProofOfWork(header: BitcoinHeader) {
        val target = header.target
        val numericHash = BigInteger(1, BitcoinHeader.sha256d(header.raw).reversedArray())
        require(numericHash <= target) { "PROOF_OF_WORK_INVALID:${header.hash}" }
    }

    /**
     * Checks a header parsed inside this verify call using the digest already computed
     * by fromBytes. This is intentionally private: BitcoinHeader.raw is a mutable public
     * ByteArray, so the cached hash must never be trusted after the parsed object escapes.
     */
    private fun checkProofOfWorkFromParsedHash(header: BitcoinHeader) {
        val numericHash = BigInteger(1, BitcoinHeader.hexToBytes(header.hash))
        require(numericHash <= header.target) { "PROOF_OF_WORK_INVALID:${header.hash}" }
    }

    /** Uses a previously validated chain header as retarget context when bytes match exactly. */
    private fun expectedBitsForVerifiedChain(
        height: Long,
        previous: BitcoinHeader,
        retargetStartHeaders: Map<Long, ByteArray>,
        parsed: List<BitcoinHeader>,
        checkpointHeight: Long
    ): Long {
        require(height > 0) { "HEIGHT_INVALID" }
        if (height % RETARGET_INTERVAL != 0L) return previous.bits
        val startHeight = height - RETARGET_INTERVAL
        val startBytes = retargetStartHeaders[startHeight] ?: error("RETARGET_CONTEXT_MISSING:$startHeight")
        val offset = startHeight - checkpointHeight
        require(offset >= 0L) { "RETARGET_CONTEXT_BEFORE_TRUST_CHECKPOINT:$startHeight" }
        require(offset < parsed.size.toLong()) { "RETARGET_CONTEXT_NOT_IN_VERIFIED_HEADERS:$startHeight" }
        val first = parsed[offset.toInt()]
        require(first.raw.contentEquals(startBytes)) { "RETARGET_CONTEXT_HEADER_MISMATCH:$startHeight" }
        // The retarget reference must be the exact header already linked to the trusted
        // checkpoint in this verification run. A standalone PoW-valid header is not an anchor.
        val actualSpan = (previous.timestamp - first.timestamp).coerceIn(MIN_TIMESPAN_SECONDS, MAX_TIMESPAN_SECONDS)
        val adjusted = previous.target.multiply(BigInteger.valueOf(actualSpan)).divide(BigInteger.valueOf(TARGET_TIMESPAN_SECONDS))
            .coerceAtMost(BitcoinHeader.POW_LIMIT)
        return BitcoinHeader.encodeCompactTarget(adjusted)
    }
}
