package ethereum

import core.*
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class BeaconHeader(val slot: Long, val proposerIndex: Long, val parentRoot: ByteArray,
                        val stateRoot: ByteArray, val bodyRoot: ByteArray) {
    init { require(parentRoot.size == 32 && stateRoot.size == 32 && bodyRoot.size == 32) }
    fun hashTreeRoot(): ByteArray = merkleize(listOf(uint64Root(slot), uint64Root(proposerIndex), parentRoot, stateRoot, bodyRoot))
}

data class LightClientUpdate(val attestedHeader: BeaconHeader, val finalizedHeader: BeaconHeader,
    val syncCommitteeBits: ByteArray, val aggregateSignature: ByteArray, val signatureSlot: Long,
    val forkVersion: ByteArray, val genesisValidatorsRoot: ByteArray) {
    init {
        require(syncCommitteeBits.size == 64) { "SYNC_COMMITTEE_BITS_MUST_BE_512" }
        require(aggregateSignature.size == 96) { "BLS_SIGNATURE_MUST_BE_96_BYTES" }
        require(forkVersion.size == 4 && genesisValidatorsRoot.size == 32)
    }
    fun selected(indices: Int = 512): List<Int> = (0 until indices).filter { bit(syncCommitteeBits, it) }
    fun signingRoot(): ByteArray {
        val forkDataRoot = sha256(forkVersion + ByteArray(28) + genesisValidatorsRoot)
        val domain = SYNC_COMMITTEE_DOMAIN + forkDataRoot.copyOfRange(0, 28)
        return merkleize(listOf(attestedHeader.hashTreeRoot(), domain))
    }
    fun finalizedPoint() = FinalizedPoint(finalizedHeader.slot, finalizedHeader.hashTreeRoot().hex())
    fun toEvidence(trust: TrustSnapshot, rpcSetHash: String): FinalityEvidence.CommitteeSignatures {
        val ordered = trust.members.sortedBy { it.subject.toIntOrNull() ?: Int.MAX_VALUE }
        require(ordered.size == 512) { "TRUSTED_SYNC_COMMITTEE_MUST_HAVE_512_MEMBERS" }
        val chosen = selected().map { i -> ordered.getOrNull(i) ?: error("COMMITTEE_INDEX_MISSING:$i") }
        val root = signingRoot()
        val sigs = chosen.map { ProofSignature("BLS12-381-AGG", hexBytes(it.authorityKeyHex), root, aggregateSignature) }
        return FinalityEvidence.CommitteeSignatures(finalizedPoint(), sigs,
            committeeHash(ordered.map { hexBytes(it.authorityKeyHex) }), rpcSetHash, genesisValidatorsRoot.hex())
    }
    companion object {
        const val COMMITTEE_SIZE = 512
        val SYNC_COMMITTEE_DOMAIN = hexBytes("07000000")
    }
}

class EthereumSyncCommitteeEvidenceVerifier : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence) = evidence is FinalityEvidence.CommitteeSignatures
    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is FinalityEvidence.CommitteeSignatures)
        require(evidence.chainIdentifier == trust.chainIdentifier) { "CHAIN_IDENTIFIER_MISMATCH" }
        require(evidence.signatures.isNotEmpty()) { "SYNC_COMMITTEE_EMPTY" }
        val ordered = trust.members.sortedBy { it.subject.toIntOrNull() ?: Int.MAX_VALUE }
        require(ordered.size == 512) { "TRUSTED_SYNC_COMMITTEE_MUST_HAVE_512_MEMBERS" }
        val actualHash = committeeHash(ordered.map { hexBytes(it.authorityKeyHex) })
        require(actualHash == evidence.committeeHash) { "SYNC_COMMITTEE_HASH_MISMATCH" }
        val weightByKey = ordered.associate { it.authorityKeyHex.lowercase() to it.stakeUnits }
        val distinct = evidence.signatures.distinctBy { it.publicKey.hex() }
        require(distinct.size == evidence.signatures.size) { "DUPLICATE_SYNC_COMMITTEE_MEMBER" }
        require(distinct.all { it.algorithm == "BLS12-381-AGG" }) { "BLS_ALGORITHM_MISMATCH" }
        require(distinct.map { it.message.hex() }.distinct().size == 1) { "SYNC_COMMITTEE_MESSAGE_MISMATCH" }
        require(distinct.map { it.signature.hex() }.distinct().size == 1) { "AGGREGATE_SIGNATURE_MISMATCH" }
        val total = ordered.fold(0L) { a, m -> Math.addExact(a, m.stakeUnits) }
        val accepted = distinct.fold(0L) { a, s -> Math.addExact(a, weightByKey[s.publicKey.hex()] ?: error("UNTRUSTED_SYNC_COMMITTEE_MEMBER")) }
        val curve = BLS12_381G1.createCurve()
        val pks = distinct.map {
            val point = BLS12_381Serialization.decompressG1(it.publicKey, curve)
            require(point.multiply(BLS12_381G1.ORDER).isInfinity) { "BLS_PUBLIC_KEY_NOT_IN_SUBGROUP" }
            point
        }.toTypedArray()
        val aggregate = BLS12_381Serialization.decompressG2(distinct.first().signature)
        require(BLS12_381ProofOfPossession.fastAggregateVerify(pks, distinct.first().message, aggregate)) { "BLS_AGGREGATE_SIGNATURE_INVALID" }
        val digest = sha256(distinct.first().message + distinct.first().signature + evidence.committeeHash.toByteArray()).hex()
        return EvidenceAssessment(evidence.checkpoint, digest, accepted, total, reasons = emptyList())
    }
}

/** Input object stays chain-specific; core and Solana sources remain unchanged. */
class EthereumSyncCommitteeAdapter(private val update: LightClientUpdate,
    private val trust: TrustSnapshot, private val rpcSetHash: String) : ChainAdapter {
    override val adapterId = "ethereum-sync-committee"
    override fun latestFinalized() = update.finalizedPoint()
    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        if (point != update.finalizedPoint()) return EvidenceFetch(null, DataUsage(0, 0), listOf("FINALIZED_POINT_MISMATCH"), emptyList())
        val evidence = update.toEvidence(trust, rpcSetHash)
        val bytes = evidence.signatures.sumOf { it.publicKey.size + it.message.size + it.signature.size }.toLong()
        return EvidenceFetch(evidence, DataUsage(bytes, bytes), emptyList(), listOf(rpcSetHash))
    }
    override fun refreshTrust(current: TrustSnapshot) = current
    // The skeleton has no live beacon state source, so it cannot claim a current epoch.
    override fun currentEpoch(): Long? = null
    override fun dataUsage(): DataUsage {
        val n = 64L + 96L + 5L * 32L
        return DataUsage(n, n)
    }
}

fun committeeHash(publicKeys: List<ByteArray>): String = sha256(publicKeys.fold(ByteArray(0)) { a, b -> a + b }).hex()
fun uint64Root(value: Long): ByteArray = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
fun merkleize(chunks: List<ByteArray>): ByteArray {
    require(chunks.isNotEmpty() && chunks.all { it.size == 32 })
    var layer = chunks.toMutableList()
    var width = 1
    while (width < layer.size) width *= 2
    while (layer.size < width) layer += ByteArray(32)
    while (layer.size > 1) layer = layer.chunked(2).map { sha256(it[0] + it[1]) }.toMutableList()
    return layer.single()
}
fun bit(bytes: ByteArray, index: Int) = ((bytes[index / 8].toInt() and 255) ushr (index % 8) and 1) != 0
fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
fun hexBytes(value: String): ByteArray = value.removePrefix("0x").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
