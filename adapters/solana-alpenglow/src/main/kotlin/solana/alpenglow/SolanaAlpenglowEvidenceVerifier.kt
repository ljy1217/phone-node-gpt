package solana.alpenglow

import core.*
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap

/** Strict custom verification on top of the chain-neutral EvidenceVerifier port. */
class SolanaAlpenglowEvidenceVerifier : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence): Boolean = evidence is FinalityEvidence.CommitteeSignatures &&
        evidence.chainIdentifier in setOf(SolanaAlpenglowAdapter.SOLANA_CHAIN_ID, SolanaAlpenglowAdapter.SOLANA_DEVNET_CHAIN_ID)

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment = try {
        assessStrict(evidence, trust)
    } catch (e: EvidenceMismatchException) {
        throw e
    } catch (e: Exception) {
        throw EvidenceMismatchException("CERTIFICATE_VERIFICATION_MISMATCH:${e.message ?: e.javaClass.simpleName}")
    }

    private fun assessStrict(evidence: FinalityEvidence, trust: TrustSnapshot): EvidenceAssessment {
        require(evidence is FinalityEvidence.CommitteeSignatures) { "COMMITTEE_EVIDENCE_REQUIRED" }
        require(trust.chainIdentifier == evidence.chainIdentifier) { "CHAIN_IDENTIFIER_MISMATCH" }
        require(evidence.committeeHash == trust.canonicalHash()) { "RANK_MAP_TRUST_SNAPSHOT_MISMATCH" }
        require(evidence.signatures.isNotEmpty()) { "CERTIFICATE_EMPTY" }
        val ranked = trust.members.mapNotNull { member ->
            member.subject.toIntOrNull()?.let { it to member }
        }.sortedBy { it.first }
        require(ranked.size == trust.members.size && ranked.map { it.first } == ranked.indices.toList()) { "RANK_MAP_SHAPE_INVALID" }
        val byKey = LinkedHashMap<String, Pair<Int, TrustMember>>()
        ranked.forEach { (rank, member) -> byKey.putIfAbsent(member.authorityKeyHex.lowercase(), rank to member) }
        val total = ranked.fold(BigInteger.ZERO) { acc, row -> acc + BigInteger.valueOf(row.second.stakeUnits) }
        require(total > BigInteger.ZERO && ranked.all { it.second.stakeUnits >= 0 }) { "INVALID_RANK_MAP_STAKE" }
        val groups = evidence.signatures.groupBy { it.algorithm }
        val fast = groups["BLS12-381-AGG:NOTAR"]
        if (fast != null && groups.keys == setOf("BLS12-381-AGG:NOTAR")) {
            val state = verifyAggregate(fast, byKey, evidence.checkpoint, expectedTag = 1, requireBlockId = true)
            require(stakeMeetsThreshold(state.stake, total, 4, 5)) { "FAST_FINALIZATION_BELOW_80_PERCENT" }
            val digest = evidenceDigest("user-pinned-rank-map;source-comparison-only", fast, evidence.committeeHash, evidence.rpcSetHash)
            return EvidenceAssessment(evidence.checkpoint, digest, state.stake.longValueExact(), total.longValueExact(), 4, 5)
        }
        if (groups.keys == setOf("BLS12-381-AGG:FINALIZE"))
            throw IllegalArgumentException("SLOW_FINALITY_REQUIRES_BLOCK_BOUND_NOTARIZATION_AND_FINALIZE_PAIR")
        throw IllegalArgumentException("UNSUPPORTED_CERTIFICATE_KIND")
    }

    private data class AggregateState(val stake: BigInteger)

    private fun verifyAggregate(signatures: List<ProofSignature>, byKey: Map<String, Pair<Int, TrustMember>>,
                                point: FinalizedPoint, expectedTag: Int, requireBlockId: Boolean): AggregateState {
        require(signatures.isNotEmpty()) { "CERTIFICATE_EMPTY" }
        val message = signatures.first().message
        val signature = signatures.first().signature
        require(signatures.all { it.message.contentEquals(message) && it.signature.contentEquals(signature) }) { "AGGREGATE_COMPONENT_MISMATCH" }
        val payload = decodeVotePayload(message, expectedTag, point, requireBlockId)
        val signerKeys = signatures.map { it.publicKey }
        require(signerKeys.all { it.size == 48 }) { "BLS_PUBLIC_KEY_LENGTH_INVALID" }
        val uniqueKeys = signatures.map { it.publicKey.hex().lowercase() }.distinct()
        require(uniqueKeys.all { it in byKey }) { "UNTRUSTED_BLS_SIGNER" }
        val curve = BLS12_381G1.createCurve()
        val pks = signerKeys.map { bytes ->
            val pointKey = BLS12_381Serialization.decompressG1(bytes, curve)
            require(pointKey.multiply(BLS12_381G1.ORDER).isInfinity) { "BLS_PUBLIC_KEY_NOT_IN_SUBGROUP" }
            pointKey
        }.toTypedArray()
        require(signature.size == 96) { "BLS_SIGNATURE_LENGTH_INVALID" }
        val aggregate = BLS12_381Serialization.decompressG2(signature)
        require(BLS12_381ProofOfPossession.fastAggregateVerify(pks, payload, aggregate)) { "BLS_AGGREGATE_SIGNATURE_INVALID" }
        // Repeated public keys are deliberately counted once. For BLS verification each set bitmap rank
        // remains in pks (matching the aggregate), but a shared key gets only its first rank's stake.
        val signerRanks = signatures.mapNotNull { signature ->
            byKey[signature.publicKey.hex().lowercase()]?.let { (rank, member) ->
                RankMember(rank, "", "", signature.publicKey, member.stakeUnits)
            }
        }
        return AggregateState(acceptedUniqueKeyStake(signerRanks))
    }

    private fun decodeVotePayload(bytes: ByteArray, expectedTag: Int, point: FinalizedPoint, requireBlockId: Boolean): ByteArray {
        val expectedLength = if (requireBlockId) 43 else 11
        require(bytes.size == expectedLength) { "VOTE_PAYLOAD_LENGTH_INVALID" }
        require((bytes[0].toInt() and 255) == expectedTag) { "VOTE_PAYLOAD_TAG_MISMATCH" }
        val slot = ByteBuffer.wrap(bytes, 1, 8).order(ByteOrder.LITTLE_ENDIAN).long
        require(slot == point.height) { "VOTE_PAYLOAD_SLOT_MISMATCH" }
        if (requireBlockId) {
            val blockId = base58Decode(point.blockHash)
            require(blockId.size == 32 && bytes.copyOfRange(9, 41).contentEquals(blockId)) { "VOTE_PAYLOAD_BLOCK_ID_MISMATCH" }
        }
        return bytes
    }
}

