package solana.alpenglow

import core.ProofSignature
import com.google.gson.JsonObject
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.LinkedHashMap

internal fun evidenceDigest(label: String, values: List<ProofSignature>, committeeHash: String, rpcHash: String): String {
    val raw = values.flatMap { listOf(it.algorithm.toByteArray(), it.publicKey, it.message, it.signature) }
        .fold(ByteArray(0)) { a, b -> a + b }
    return "trust=$label;sha256=" + sha256(raw + committeeHash.toByteArray() + rpcHash.toByteArray())
}
internal fun sameRankMap(a: RankMap, b: RankMap): Boolean = a.epoch == b.epoch && a.totalStake == b.totalStake &&
    a.members.size == b.members.size && a.members.zip(b.members).all { (x, y) ->
        x.rank == y.rank && x.votePubkey == y.votePubkey && x.nodePubkey == y.nodePubkey &&
            x.stake == y.stake && x.blsPublicKey.contentEquals(y.blsPublicKey)
    }

internal fun decodeBitmap(bitmap: ByteArray, expectedRanks: Int): List<Int> {
    require(bitmap.size >= 3) { "BITMAP_TOO_SHORT" }
    val version = bitmap[0].toInt() and 255
    require(version == 0) { "BITMAP_VERSION_UNSUPPORTED:$version" }
    val count = (bitmap[1].toInt() and 255) or ((bitmap[2].toInt() and 255) shl 8)
    require(count == expectedRanks) { "BITMAP_RANK_COUNT_MISMATCH" }
    val neededBytes = (count + 7) / 8
    require(bitmap.size == 3 + neededBytes) { "BITMAP_LENGTH_MISMATCH" }
    if (count % 8 != 0 && neededBytes > 0) {
        val usedMask = (1 shl (count % 8)) - 1
        require((bitmap.last().toInt() and 255) and usedMask.inv() == 0) { "BITMAP_PADDING_BITS_SET" }
    }
    return (0 until count).filter { rank -> ((bitmap[3 + rank / 8].toInt() and 255) ushr (rank % 8) and 1) == 1 }
}

/** Rank normalization is exposed to make duplicate-rank handling directly testable. */
fun uniqueSignerRanks(ranks: Iterable<Int>, rankCount: Int): List<Int> {
    require(rankCount >= 0)
    return ranks.onEach { require(it in 0 until rankCount) { "SIGNER_RANK_OUT_OF_RANGE" } }.distinct().sorted()
}

internal fun acceptedUniqueKeyStake(signers: List<RankMember>): BigInteger {
    val firstByKey = LinkedHashMap<String, Long>()
    signers.forEach { firstByKey.putIfAbsent(it.blsPublicKey.hex().lowercase(), it.stake) }
    return firstByKey.values.fold(BigInteger.ZERO) { sum, stake -> sum + BigInteger.valueOf(stake) }
}

internal fun stakeMeetsThreshold(signed: BigInteger, total: BigInteger, numerator: Int, denominator: Int): Boolean {
    require(signed >= BigInteger.ZERO && total > BigInteger.ZERO && numerator > 0 && denominator > 0)
    return signed * BigInteger.valueOf(denominator.toLong()) >= total * BigInteger.valueOf(numerator.toLong())
}

internal fun normalizeVote(value: String): String = value.lowercase().replace('-', '_').replace(' ', '_')
    .removeSuffix("_vote").removeSuffix("_cert")

internal fun notarMessage(slot: Long, blockId: ByteArray, shredVersion: Int): ByteArray {
    require(blockId.size == 32 && shredVersion in 0..65535)
    return byteArrayOf(1) + le64(slot) + blockId + le16(shredVersion)
}
private fun le64(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
private fun le16(v: Int) = byteArrayOf((v and 255).toByte(), ((v ushr 8) and 255).toByte())

internal fun fingerprint(url: String): String = sha256(url.toByteArray(Charsets.UTF_8))
internal fun fingerprintHash(values: List<String>): String = sha256(values.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
internal fun hexBytes(text: String): ByteArray {
    val value = text.removePrefix("0x")
    require(value.length % 2 == 0) { "HEX_LENGTH_INVALID" }
    return ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
internal fun base58Decode(value: String): ByteArray {
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    var number = BigInteger.ZERO
    for (ch in value) number = number.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(alphabet.indexOf(ch).also { require(it >= 0) { "BASE58_INVALID" } }.toLong()))
    val raw = number.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
    val zeros = value.takeWhile { it == '1' }.length
    return ByteArray(zeros) + raw
}
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** Canonical, order-stable commitment for an explicitly pinned rank map. */
fun rankMapCommitmentHash(map: RankMap): String {
    val canonical = buildString {
        append("solana-rankmap-v1\n")
        append("epoch=").append(map.epoch).append('\n')
        append("totalStake=").append(map.totalStake).append('\n')
        map.members.sortedBy { it.rank }.forEach { member ->
            append(member.rank).append('\t').append(member.votePubkey).append('\t')
                .append(member.nodePubkey).append('\t').append(member.stake).append('\t')
                .append(member.blsPublicKey.hex()).append('\n')
        }
    }
    return sha256(canonical.toByteArray(Charsets.UTF_8))
}

internal fun JsonObject.string(name: String): String = get(name)?.takeUnless { it.isJsonNull }?.asString ?: error("JSON_FIELD_MISSING:$name")
internal fun JsonObject.stringOrNull(name: String): String? = get(name)?.takeUnless { it.isJsonNull }?.asString
internal fun JsonObject.long(name: String): Long = get(name)?.takeUnless { it.isJsonNull }?.asLong ?: error("JSON_FIELD_MISSING:$name")
internal fun JsonObject.longOrNull(name: String): Long? = get(name)?.takeUnless { it.isJsonNull }?.asLong
internal fun JsonObject.int(name: String): Int = get(name)?.takeUnless { it.isJsonNull }?.asInt ?: error("JSON_FIELD_MISSING:$name")
internal fun JsonObject.intOrNull(name: String): Int? = get(name)?.takeUnless { it.isJsonNull }?.asInt

