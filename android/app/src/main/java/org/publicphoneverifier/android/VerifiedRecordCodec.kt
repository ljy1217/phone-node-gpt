package org.publicphoneverifier.android

import core.VerifiedRunRecord
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Read-only decoder for the core-issued VerifiedRunRecord v1 canonical format. Never creates records. */
internal object VerifiedRecordCodec {
    const val KIND = "core-verified-run-v1"
    data class Point(val chainId: String, val networkId: String, val position: String, val blockId: String, val proofContextHash: String)
    data class Metadata(
        val chainId: String, val networkId: String, val trustAnchorId: String, val trustAnchorHash: String,
        val previous: Point, val candidate: Point, val evidenceDigest: String, val sourceProvenanceDigest: String,
        val receivedBytes: Long, val sentBytes: Long, val requestCount: Int, val attemptCount: Int,
    )

    fun validateIssuedRecord(record: VerifiedRunRecord): Metadata {
        val metadata = decode(record.canonicalBytes())
        require(metadata.chainId == record.chain.chainId && metadata.networkId == record.chain.networkId &&
            metadata.previous.position == record.previousCheckpoint.position && metadata.previous.blockId == record.previousCheckpoint.blockId &&
            metadata.candidate.position == record.verifiedCheckpoint.position && metadata.candidate.blockId == record.verifiedCheckpoint.blockId &&
            metadata.evidenceDigest == record.evidenceDigest) { "CORE_VERIFIED_RECORD_METADATA_MISMATCH" }
        return metadata
    }

    fun decode(bytes: ByteArray): Metadata {
        require(bytes.size in 4..VerifiedRunRecord.MAX_CANONICAL_BYTES) { "VERIFIED_RECORD_CANONICAL_SIZE_INVALID" }
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == VerifiedRunRecord.FORMAT_VERSION) { "VERIFIED_RECORD_FORMAT_UNSUPPORTED" }
            val chain = input.readText()
            val network = input.readText()
            val trustId = input.readText()
            val trustHash = input.readText()
            val previous = input.readPoint()
            val candidate = input.readPoint()
            val evidence = input.readText()
            val provenance = input.readText()
            val received = input.readLong(); val sent = input.readLong()
            val requests = input.readInt(); val attempts = input.readInt()
            require(input.available() == 0) { "VERIFIED_RECORD_TRAILING_DATA" }
            require(chain.isNotBlank() && network.isNotBlank() && trustId.isNotBlank() && trustHash.isNotBlank()) {
                "VERIFIED_RECORD_TRUST_METADATA_INVALID"
            }
            require(previous.chainId == chain && candidate.chainId == chain && previous.networkId == network && candidate.networkId == network) {
                "VERIFIED_RECORD_CHAIN_METADATA_MISMATCH"
            }
            require(evidence.matches(Regex("[0-9a-f]{64}")) && provenance.matches(Regex("[0-9a-f]{64}"))) {
                "VERIFIED_RECORD_EVIDENCE_DIGEST_INVALID"
            }
            require(received >= 0 && sent >= 0 && requests >= 0 && attempts >= requests) { "VERIFIED_RECORD_USAGE_INVALID" }
            return Metadata(chain, network, trustId, trustHash, previous, candidate, evidence, provenance, received, sent, requests, attempts)
        }
    }

    private fun DataInputStream.readPoint(): Point = Point(readText(), readText(), readText(), readText(), readText())
    private fun DataInputStream.readText(): String {
        val size = readInt()
        require(size in 1..4096 && size <= available()) { "VERIFIED_RECORD_FIELD_SIZE_INVALID" }
        return ByteArray(size).also { readFully(it) }.toString(Charsets.UTF_8)
    }
}
