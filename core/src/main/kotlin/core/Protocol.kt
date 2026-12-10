package core

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** Chain-neutral adapter port. New proof families plug in through FinalityEvidence. */
interface ChainAdapter {
    val adapterId: String
    fun latestFinalized(): FinalizedPoint
    fun fetchEvidence(point: FinalizedPoint): EvidenceFetch
    fun refreshTrust(current: TrustSnapshot): TrustSnapshot
    fun dataUsage(): DataUsage
    fun currentEpoch(): Long? = null
}
data class FinalizedPoint(val height: Long, val blockHash: String)
data class DataUsage(val bytes: Long, val limitBytes: Long)
data class TrustMember(val subject: String, val authorityKeyHex: String, val stakeUnits: Long)
data class TrustSnapshot(val epoch: Long, val members: List<TrustMember>, val checkpoint: FinalizedPoint? = null, val chainIdentifier:String?=null) {
    fun canonicalHash(): String = sha256(members.sortedBy { it.subject }.joinToString("\n") { "${it.subject}|${it.authorityKeyHex.lowercase()}|${it.stakeUnits}" } + "|$epoch|${checkpoint?.height}|${checkpoint?.blockHash}|${chainIdentifier.orEmpty()}")
}
interface FinalityEvidence {
    data class StakeVotes(val checkpoint: FinalizedPoint, val votes: List<SignedVote>, val rpcSetHash: String, val trustSetHash: String,
                          val canonicalHashes: Map<Long,String> = emptyMap(), val chainIdentifier:String="", val trustEpoch:Long=0,
                          val adapterName:String="stake-votes") : FinalityEvidence
    data class CommitteeSignatures(val checkpoint: FinalizedPoint, val signatures: List<ProofSignature>, val committeeHash: String,
                                   val rpcSetHash:String,val chainIdentifier:String) : FinalityEvidence
    data class WorkHeaders(val checkpoint: FinalizedPoint, val headers: List<ByteArray>, val workTarget: String,
                           val rpcSetHash:String,val chainIdentifier:String) : FinalityEvidence
}
data class ProofSignature(val algorithm: String, val publicKey: ByteArray, val message: ByteArray, val signature: ByteArray)
data class SignedVote(val subject: String, val authorityKeyHex: String, val votedSlot: Long, val votedBlockHash: String,
                      val rawMessage: ByteArray, val signature: ByteArray, val votedSlots: List<Long> = listOf(votedSlot),
                      val rootSlot: Long? = null, val instructionType: String = "unknown")
data class EvidenceFetch(val evidence: FinalityEvidence?, val dataUsage: DataUsage, val reasons: List<String>, val rpcFingerprints: List<String>)
data class EvidenceAssessment(val checkpoint: FinalizedPoint, val evidenceDigest: String, val acceptedWeight: Long, val totalWeight: Long,
                              val requiredNumerator: Long = 2, val requiredDenominator: Long = 3, val reasons: List<String> = emptyList())
/** Plug-in verification port. New proof families can live in adapters without changing this module. */
interface EvidenceVerifier {
    fun supports(evidence: FinalityEvidence): Boolean
    fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment
}
enum class ResultStatus { VERIFIED, MISMATCH, UNVERIFIED, ERROR }
data class VerificationResult(val status: ResultStatus, val reasons: List<String>, val record: AttestationRecord?)
class DataLimitExceededException : RuntimeException("DATA_LIMIT_EXCEEDED")
class EvidenceMismatchException(val reason: String) : RuntimeException(reason)

/** Public read-only shape; its only implementation is private to this core module. */
interface AttestationRecord {
    val slot: Long; val blockHash: String; val voteSignaturesHash: String
    val stakeNumerator: Long; val stakeDenominator: Long; val rpcListHash: String; val status: ResultStatus
    val recordFormatVersion:Int; val chainIdentifier:String; val adapterName:String; val trustEpoch:Long; val trustSnapshotHash:String
    val blockHashSource:String
    fun canonicalBytes(): ByteArray
}
private data class EngineAttestationRecord(
    override val slot: Long, override val blockHash: String, override val voteSignaturesHash: String,
    override val stakeNumerator: Long, override val stakeDenominator: Long, override val rpcListHash: String,
    override val status: ResultStatus, override val recordFormatVersion:Int=1, override val chainIdentifier:String="",
    override val adapterName:String="", override val trustEpoch:Long=0, override val trustSnapshotHash:String="",
    override val blockHashSource:String="RPC 출처 값"
) : AttestationRecord {
    override fun canonicalBytes() = listOf(slot.toString(), blockHash, voteSignaturesHash,
        "$stakeNumerator/$stakeDenominator", rpcListHash, status.name.lowercase(),recordFormatVersion.toString(),chainIdentifier,
        adapterName,trustEpoch.toString(),trustSnapshotHash,blockHashSource).joinToString("\n").toByteArray(Charsets.UTF_8)
}
fun interface SignatureVerifier { fun verify(algorithm: String, publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean }
class JvmEd25519Verifier : SignatureVerifier {
    override fun verify(algorithm: String, publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (!algorithm.equals("Ed25519", true) || publicKey.size != 32 || signature.size != 64) return false
        return runCatching {
            val prefix = byteArrayOf(0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x03,0x21,0x00)
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(prefix + publicKey))
            Signature.getInstance("Ed25519").run { initVerify(key); update(message); verify(signature) }
        }.getOrDefault(false)
    }
}
class VerificationEngine(private val signatures: SignatureVerifier, private val maxBytes: Long = 20L * 1024 * 1024,
                         private val evidenceVerifiers: List<EvidenceVerifier> = emptyList()) {
    fun verify(adapter: ChainAdapter, trust: TrustSnapshot): VerificationResult {
      return try {
        val epoch = adapter.currentEpoch()
        if (epoch != null && epoch != trust.epoch) return VerificationResult(ResultStatus.UNVERIFIED, listOf("TRUST_EPOCH_STALE"), null)
        val latest = adapter.latestFinalized()
        val fetched = adapter.fetchEvidence(latest)
        val reasons = fetched.reasons.toMutableList()
        if (fetched.dataUsage.bytes < 0 || fetched.dataUsage.bytes > maxBytes || fetched.dataUsage.bytes > fetched.dataUsage.limitBytes) reasons += "DATA_LIMIT_EXCEEDED"
        val fatalReasons = reasons.filterNot { it.startsWith("WARN:") }
        val e = fetched.evidence
        if (e == null) return resultForReasons(fatalReasons.toMutableList(), "EVIDENCE_MISSING")
        if (fatalReasons.isNotEmpty()) return resultForReasons(fatalReasons.toMutableList(), "EVIDENCE_INCOMPLETE")
        if (e is FinalityEvidence.StakeVotes) verifyStake(e, trust, fetched, reasons) else verifyExtension(e, trust)
      } catch (e: DataLimitExceededException) { VerificationResult(ResultStatus.UNVERIFIED, listOf("DATA_LIMIT_EXCEEDED"), null) }
        catch (e: EvidenceMismatchException) { VerificationResult(ResultStatus.MISMATCH, listOf(e.reason), null) }
        catch (e: Exception) { VerificationResult(ResultStatus.ERROR, listOf("${e.javaClass.simpleName}:${e.message ?: "unknown"}"), null) }
    }
    private fun verifyExtension(e: FinalityEvidence, trust: TrustSnapshot): VerificationResult {
        val matches=evidenceVerifiers.filter { it.supports(e) }
        if(matches.size!=1) return VerificationResult(ResultStatus.UNVERIFIED,listOf(if(matches.isEmpty()) "NO_EVIDENCE_VERIFIER" else "AMBIGUOUS_EVIDENCE_VERIFIER"),null)
        val extensionRpcHash=when(e){is FinalityEvidence.CommitteeSignatures->e.rpcSetHash;is FinalityEvidence.WorkHeaders->e.rpcSetHash;else->""}
        if(extensionRpcHash.isBlank()) return VerificationResult(ResultStatus.UNVERIFIED,listOf("RPC_LIST_HASH_REQUIRED"),null)
        val extensionChain=when(e){is FinalityEvidence.CommitteeSignatures->e.chainIdentifier;is FinalityEvidence.WorkHeaders->e.chainIdentifier;else->""}
        if(trust.chainIdentifier.isNullOrBlank() || extensionChain!=trust.chainIdentifier) return VerificationResult(ResultStatus.MISMATCH,listOf("CHAIN_IDENTIFIER_MISMATCH"),null)
        val a=matches.single().assess(e,trust,signatures);val reasons=a.reasons.toMutableList()
        if(a.totalWeight<=0 || a.acceptedWeight<0 || a.requiredNumerator<=0 || a.requiredDenominator<=0) reasons += "INVALID_WEIGHT_ASSESSMENT"
        if(BigInteger.valueOf(a.acceptedWeight)*BigInteger.valueOf(a.requiredDenominator) < BigInteger.valueOf(a.totalWeight)*BigInteger.valueOf(a.requiredNumerator)) reasons += "THRESHOLD_NOT_MET"
        val status=if(reasons.isEmpty()) ResultStatus.VERIFIED else ResultStatus.MISMATCH
        val rpcHash=extensionRpcHash
        val record=if(status==ResultStatus.VERIFIED) EngineAttestationRecord(a.checkpoint.height,a.checkpoint.blockHash,a.evidenceDigest,a.acceptedWeight,a.totalWeight,
            rpcHash,status,chainIdentifier=extensionChain,adapterName="extension",trustEpoch=trust.epoch,trustSnapshotHash=trust.canonicalHash()) else null
        return VerificationResult(status,reasons,record)
    }

    private fun verifyStake(e: FinalityEvidence.StakeVotes, trust: TrustSnapshot, fetched: EvidenceFetch, reasons: MutableList<String>): VerificationResult {
        if (trust.checkpoint != null && trust.checkpoint != e.checkpoint) reasons += "CHECKPOINT_MISMATCH"
        if (e.trustSetHash != trust.canonicalHash()) reasons += "TRUST_SET_MISMATCH"
        if (trust.chainIdentifier.isNullOrBlank()) reasons += "CHAIN_IDENTIFIER_TRUST_REQUIRED"
        else if (trust.chainIdentifier != e.chainIdentifier) reasons += "CHAIN_IDENTIFIER_MISMATCH"
        val rpcHash = sha256(fetched.rpcFingerprints.sorted().joinToString("\n"))
        if (e.rpcSetHash != rpcHash || fetched.rpcFingerprints.distinct().size < 2) reasons += "RPC_SET_MISMATCH"
        val trusted = trust.members.associateBy { it.subject }
        val seen = mutableSetOf<String>(); var stake = BigInteger.ZERO
        if (trust.members.any { it.stakeUnits < 0 || it.authorityKeyHex.length != 64 }) reasons += "INVALID_TRUST_MEMBER"
        for (v in e.votes) {
            val m = trusted[v.subject]
            if (m == null) { reasons += "WARN:UNTRUSTED_VOTE_ACCOUNT:${v.subject}"; continue }
            if (!m.authorityKeyHex.equals(v.authorityKeyHex, true)) { reasons += "WARN:AUTHORITY_MISMATCH:${v.subject}"; continue }
            val pub = runCatching { decodeHex(v.authorityKeyHex) }.getOrDefault(ByteArray(0))
            if (!signatures.verify("Ed25519", pub, v.rawMessage, v.signature)) { reasons += "BAD_SIGNATURE:${v.subject}"; continue }
            // Vote transaction bank hashes are not blockhashes. Only an explicit
            // vote-state root at or beyond S contributes stake. Rootless Vote and
            // VoteSwitch rows remain evidence metadata and never count toward 2/3.
            if (v.rootSlot != null && v.rootSlot >= e.checkpoint.height && seen.add(v.subject)) stake += BigInteger.valueOf(m.stakeUnits)
        }
        val total = trust.members.fold(BigInteger.ZERO) { a,m -> a + BigInteger.valueOf(m.stakeUnits) }
        if (total <= BigInteger.ZERO || stake * BigInteger.valueOf(3) < total * BigInteger.valueOf(2)) reasons += "STAKE_BELOW_TWO_THIRDS"
        val status = when {
            reasons.none{!it.startsWith("WARN:")} -> ResultStatus.VERIFIED
            reasons.any { it.startsWith("BAD_SIGNATURE") || it.startsWith("DUPLICATE") || it == "STAKE_BELOW_TWO_THIRDS" || it == "TRUST_SET_MISMATCH" || it == "RPC_SET_MISMATCH" || it == "INVALID_TRUST_MEMBER" || it == "CHAIN_IDENTIFIER_MISMATCH" } -> ResultStatus.MISMATCH
            else -> ResultStatus.UNVERIFIED
        }
        val sigHash = sha256(e.votes.map { it.signature }.sortedWith(::compareBytes).fold(ByteArray(0)) { a,b -> a+b })
        val record = if (status == ResultStatus.VERIFIED) EngineAttestationRecord(e.checkpoint.height, e.checkpoint.blockHash, sigHash, stake.longValueExact(), total.longValueExact(), e.rpcSetHash, status,
            chainIdentifier=e.chainIdentifier,adapterName=e.adapterName,trustEpoch=e.trustEpoch,trustSnapshotHash=e.trustSetHash) else null
        return VerificationResult(status, reasons, record)
    }
}
private fun resultForReasons(reasons: MutableList<String>, fallback: String): VerificationResult {
    val resolved=reasons.ifEmpty { listOf(fallback) }
    val mismatch=resolved.any { it.contains("MISMATCH") || it.contains("DISAGREEMENT") || it.startsWith("PINNED_") || it.startsWith("DUPLICATE") }
    return VerificationResult(if(mismatch) ResultStatus.MISMATCH else ResultStatus.UNVERIFIED,resolved,null)
}
fun sha256(s: String) = sha256(s.toByteArray(Charsets.UTF_8))
fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
fun decodeHex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun compareBytes(a: ByteArray,b: ByteArray): Int { for (i in 0 until minOf(a.size,b.size)) { val x=a[i].toInt() and 255; val y=b[i].toInt() and 255; if(x!=y)return x-y }; return a.size-b.size }
