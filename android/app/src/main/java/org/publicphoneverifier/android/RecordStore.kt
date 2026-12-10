package org.publicphoneverifier.android

import android.content.Context
import android.util.AtomicFile
import core.AttestationRecord
import core.ResultStatus
import core.VerifiedRunRecord
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/** Bounded, atomic per-chain journal. A signed record is also a durable checkpoint candidate
 * that can be used by chain stores during recovery; cross-file checkpoint commit is not atomic. */
internal class RecordStore(
    context: Context,
    private val chainIdentifier: String = "bitcoin-mainnet",
    private val networkIdentifier: String = "legacy",
    private val verifySignature: (ByteArray, ByteArray) -> Boolean = DeviceSigner()::verifyPersisted,
) {
    private val appContext = context.applicationContext
    private val file: AtomicFile

    data class Saved(
        val slot: Long,
        val blockHash: String,
        val status: String,
        val checkedAt: Long,
        val keyKind: String,
        val signature: String,
        val canonicalHash: String,
        val chainIdentifier: String,
        val keyAttestationChallengeHex: String?,
        val keyAttestationChainBase64: List<String>,
        val keyFingerprint: String,
        val attestationDigest: String,
        val attestationPolicyId: String,
        val trustEpoch: Long,
        val trustSnapshotHash: String,
        val networkIdentifier: String = "legacy",
        val recordKind: String = "legacy-attestation-v1",
        val previousPosition: String? = null,
        val previousBlockId: String? = null,
        val checkpointPosition: String? = null,
        val checkpointBlockId: String? = null,
        val checkpointContextHash: String? = null,
        val signedCanonical: ByteArray = byteArrayOf(),
    )

    init {
        require(chainIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) && chainIdentifier != "." && chainIdentifier != ".." &&
            networkIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}"))) {
            "STORE_CHAIN_ID_INVALID"
        }
        val name = if (chainIdentifier == "bitcoin-mainnet" && networkIdentifier == "legacy") "attestation-v1.json"
            else "attestation-${sha256("$chainIdentifier\u0000$networkIdentifier".toByteArray()).take(40)}-v2.json"
        val base = File(appContext.filesDir, name).canonicalFile
        require(base.parentFile == appContext.filesDir.canonicalFile) { "STORE_PATH_INVALID" }
        file = AtomicFile(base)
    }

    fun read(): Saved? = synchronized(LOCK) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized null
        val bytes = file.openRead().use { readBounded(it, MAX_STORE_BYTES) }
        val j = try { JSONObject(bytes.toString(Charsets.UTF_8)) } catch (_: Exception) { error("STORE_JSON_INVALID") }
        require(j.optInt("schemaVersion", 1) == STORE_SCHEMA_VERSION) { "STORE_SCHEMA_UNSUPPORTED" }
        val canonicalText = j.optString("canonical", "")
        require(canonicalText.length in 1..MAX_CANONICAL_BASE64_CHARS) { "STORE_CANONICAL_SIZE_INVALID" }
        val canonical = try { Base64.getDecoder().decode(canonicalText) } catch (_: IllegalArgumentException) { error("STORE_CANONICAL_BASE64_INVALID") }
        require(canonical.size <= SignedRecordPayload.MAX_PAYLOAD_BYTES) { "STORE_CANONICAL_SIZE_INVALID" }
        require(sha256(canonical) == j.optString("canonicalHash")) { "STORE_CANONICAL_HASH_MISMATCH" }
        val payload = SignedRecordPayload.decode(canonical)
        require(payload.keyKindClaim == j.optString("keyKind")) { "STORE_KEY_KIND_MISMATCH" }
        val sigText = j.optString("signature", "")
        require(sigText.length in 1..MAX_SIGNATURE_BASE64_CHARS) { "STORE_SIGNATURE_SIZE_INVALID" }
        val signature = try { Base64.getDecoder().decode(sigText) } catch (_: IllegalArgumentException) { error("STORE_SIGNATURE_BASE64_INVALID") }
        require(signature.size in 1..MAX_SIGNATURE_BYTES) { "STORE_SIGNATURE_SIZE_INVALID" }
        require(verifySignature(canonical, signature)) { "STORE_SIGNATURE_INVALID" }
        val chainId = payload.chainIdentifier
        val networkId = payload.networkIdentifier
        val status = payload.resultStatus
        require(chainId == chainIdentifier && networkId == networkIdentifier && chainId == j.optString("chainIdentifier") &&
            networkId == j.optString("networkIdentifier")) { "STORE_CHAIN_ID_MISMATCH" }
        val slot: Long
        val blockHash: String
        val trustEpoch: Long
        val trustHash: String
        var previousPosition: String? = null; var previousBlockId: String? = null
        var checkpointPosition: String? = null; var checkpointContextHash: String? = null
        if (payload.recordKind == VerifiedRecordCodec.KIND) {
            val metadata = VerifiedRecordCodec.decode(payload.recordCanonical)
            require(j.optString("recordKind") == VerifiedRecordCodec.KIND) { "STORE_RECORD_KIND_MISMATCH" }
            previousPosition = metadata.previous.position; previousBlockId = metadata.previous.blockId
            checkpointPosition = metadata.candidate.position; checkpointContextHash = metadata.candidate.proofContextHash
            slot = metadata.candidate.position.toLongOrNull() ?: -1L
            blockHash = metadata.candidate.blockId; trustEpoch = 0L; trustHash = metadata.trustAnchorHash
            require(j.optString("previousPosition") == previousPosition && j.optString("previousBlockId") == previousBlockId &&
                j.optString("checkpointPosition") == checkpointPosition && j.optString("checkpointBlockId") == blockHash &&
                j.optString("checkpointContextHash") == checkpointContextHash) { "STORE_CHECKPOINT_METADATA_MISMATCH" }
        } else {
            val fields = payload.recordCanonical.toString(Charsets.UTF_8).split('\n')
            require(fields.size >= 12 && fields[0].toLongOrNull() != null && networkId == "legacy") { "STORE_RECORD_FORMAT_INVALID" }
            require(fields[7] == chainId && fields[5] == "verified") { "STORE_RECORD_INVALID" }
            slot = fields[0].toLong(); blockHash = fields[1]
            trustEpoch = fields[9].toLongOrNull() ?: error("STORE_TRUST_EPOCH_INVALID")
            trustHash = fields[10]
        }
        require(j.optLong("slot", -1) == slot && j.optString("blockHash") == blockHash && j.optString("status") == status) {
            "STORE_METADATA_MISMATCH"
        }
        require(status == ResultStatus.VERIFIED.name && blockHash.isNotBlank()) { "STORE_RECORD_INVALID" }
        val checkedAt = j.optLong("checkedAt", -1)
        require(checkedAt >= 0) { "STORE_TIMESTAMP_INVALID" }
        Saved(slot, blockHash, status, checkedAt, payload.keyKindClaim, sigText, sha256(canonical), chainId,
            payload.attestationChallenge.toHex(), payload.certificateChainBase64(), payload.keyFingerprint,
            payload.attestationDigest, payload.policyId, trustEpoch, trustHash, networkId, payload.recordKind,
            previousPosition, previousBlockId, checkpointPosition, blockHash, checkpointContextHash, canonical)
    }

    @Deprecated("Legacy AttestationRecord path; new runtime must use core-issued VerifiedRunRecord")
    fun save(record: AttestationRecord, signature: ByteArray, keyKind: String, checkedAt: Long,
             keyInfo: DeviceSigner.KeyInfo? = null) = synchronized(LOCK) {
        require(record.status == ResultStatus.VERIFIED) { "ONLY_VERIFIED_RECORDS_MAY_BE_STORED" }
        require(record.chainIdentifier == chainIdentifier) { "RECORD_CHAIN_STORE_MISMATCH" }
        require(checkedAt >= 0 && signature.size in 1..MAX_SIGNATURE_BYTES) { "STORE_INPUT_INVALID" }
        val info = keyInfo ?: error("ATTESTATION_KEY_INFO_REQUIRED")
        require(info.hardware == keyKind) { "STORE_KEY_KIND_MISMATCH" }
        val canonical = SignedRecordPayload.create(record, info)
        require(verifySignature(canonical, signature)) { "STORE_SIGNATURE_INVALID" }
        val prior = read()
        SlotGuard.requireAdvance(prior?.slot, record.slot)
        val json = baseJson(record.slot, record.blockHash, record.status.name, record.chainIdentifier, "legacy", checkedAt, keyKind, signature, canonical)
        writeJson(json)
    }

    /** Saves only the unforgeable core-issued token, using its exact canonical bytes. */
    fun saveVerified(record: VerifiedRunRecord, signature: ByteArray, keyKind: String, checkedAt: Long,
                     currentCheckpoint: core.ChainCheckpoint, keyInfo: DeviceSigner.KeyInfo? = null): Saved = synchronized(LOCK) {
        require(record.chain.chainId == chainIdentifier && record.chain.networkId == networkIdentifier) { "RECORD_CHAIN_STORE_MISMATCH" }
        require(record.previousCheckpoint == currentCheckpoint) { "STORE_PREVIOUS_CHECKPOINT_MISMATCH" }
        require(checkedAt >= 0 && signature.size in 1..MAX_SIGNATURE_BYTES) { "STORE_INPUT_INVALID" }
        val info = keyInfo ?: error("ATTESTATION_KEY_INFO_REQUIRED")
        require(info.hardware == keyKind) { "STORE_KEY_KIND_MISMATCH" }
        val metadata = VerifiedRecordCodec.validateIssuedRecord(record)
        val canonical = SignedRecordPayload.create(record, info)
        require(verifySignature(canonical, signature)) { "STORE_SIGNATURE_INVALID" }
        val candidateHash = metadata.candidate.blockId
        val prior = read()
        if (prior != null) {
            require(prior.recordKind == VerifiedRecordCodec.KIND) { "STORE_RECORD_KIND_CONFLICT" }
            val candidateSame = prior.checkpointPosition == metadata.candidate.position && prior.checkpointBlockId == candidateHash &&
                prior.checkpointContextHash == metadata.candidate.proofContextHash
            if (candidateSame) {
                require(prior.canonicalHash == sha256(canonical)) { "STORE_DUPLICATE_CHECKPOINT_CONFLICT" }
                return@synchronized prior
            }
            require(prior.checkpointPosition == metadata.previous.position && prior.checkpointBlockId == metadata.previous.blockId &&
                prior.checkpointContextHash == metadata.previous.proofContextHash) { "STORE_CHECKPOINT_CONTINUITY_MISMATCH" }
        }
        val json = baseJson(metadata.candidate.position.toLongOrNull() ?: -1L, candidateHash, "VERIFIED", chainIdentifier,
            networkIdentifier, checkedAt, keyKind, signature, canonical)
            .put("recordKind", VerifiedRecordCodec.KIND)
            .put("previousPosition", metadata.previous.position).put("previousBlockId", metadata.previous.blockId)
            .put("checkpointPosition", metadata.candidate.position).put("checkpointBlockId", candidateHash)
            .put("checkpointContextHash", metadata.candidate.proofContextHash)
        writeJson(json)
        read() ?: error("STORE_COMMIT_READBACK_FAILED")
    }

    private fun baseJson(slot: Long, blockHash: String, status: String, chainId: String, networkId: String,
                         checkedAt: Long, keyKind: String, signature: ByteArray, canonical: ByteArray) = JSONObject()
            .put("schemaVersion", STORE_SCHEMA_VERSION)
            .put("slot", slot)
            .put("blockHash", blockHash)
            .put("status", status)
            .put("chainIdentifier", chainId)
            .put("networkIdentifier", networkId)
            .put("checkedAt", checkedAt)
            .put("keyKind", keyKind)
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .put("canonical", Base64.getEncoder().encodeToString(canonical))
            .put("canonicalHash", sha256(canonical))

    private fun writeJson(json: JSONObject) {
        val encoded = json.toString().toByteArray(Charsets.UTF_8)
        require(encoded.size <= MAX_STORE_BYTES) { "STORE_SIZE_LIMIT_EXCEEDED" }
        val out = file.startWrite()
        try { out.write(encoded); out.fd.sync(); file.finishWrite(out) }
        catch (t: Throwable) { file.failWrite(out); throw t }
    }

    /** Last durable VERIFIED record is a recoverable checkpoint candidate if a crash occurred
     * after this journal commit but before the chain-specific checkpoint file advanced. */
    fun checkpointRecoveryCandidate(): Saved? = read()

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16_384))
        val buffer = ByteArray(8_192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            require(out.size() <= maxBytes - count) { "STORE_SIZE_LIMIT_EXCEEDED" }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val MAX_STORE_BYTES = 1_048_576
        private const val MAX_CANONICAL_BASE64_CHARS = 710_000
        private const val MAX_SIGNATURE_BYTES = 512
        private const val MAX_SIGNATURE_BASE64_CHARS = 1_000
        private const val STORE_SCHEMA_VERSION = 2
        private val LOCK = Any()
    }
}

internal object SlotGuard {
    fun requireAdvance(previous: Long?, next: Long) {
        require(next >= 0) { "INVALID_RECORD_SLOT" }
        require(previous == null || next > previous) { if (previous == next) "DUPLICATE_SLOT" else "SLOT_ROLLBACK" }
    }
}
