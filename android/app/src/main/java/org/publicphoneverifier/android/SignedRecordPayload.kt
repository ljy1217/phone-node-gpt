package org.publicphoneverifier.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import core.AttestationRecord
import core.VerifiedRunRecord

/** Deterministic, bounded signed envelope. Certificate data is included so old records
 * remain verifiable after AndroidKeyStore key rotation. This format does not itself
 * establish trust in the certificate issuer. */
internal data class SignedRecordPayload(
    val recordCanonical: ByteArray,
    val recordKind: String,
    val chainIdentifier: String,
    val networkIdentifier: String,
    val resultStatus: String,
    val keyFingerprint: String,
    val attestationChallenge: ByteArray,
    val attestationDigest: String,
    val policyId: String,
    val keyKindClaim: String,
    val certificateChainDer: List<ByteArray>,
) {
    fun certificateChainBase64(): List<String> = certificateChainDer.map { Base64.getEncoder().encodeToString(it) }

    companion object {
        private val MAGIC = byteArrayOf(0x4d, 0x31, 0x53, 0x52) // M1SR
        const val VERSION = 1
        const val UNTRUSTED_POLICY_ID = "android-key-attestation-root-unverified/v1"
        const val MAX_RECORD_BYTES = 65_536
        const val MAX_CERTIFICATES = 16
        const val MAX_CERT_BYTES = 65_536
        const val MAX_CHAIN_BYTES = 262_144
        const val MAX_PAYLOAD_BYTES = 524_288

        fun create(record: AttestationRecord, key: DeviceSigner.KeyInfo): ByteArray {
            require(record.status == core.ResultStatus.VERIFIED && record.slot >= 0) { "ONLY_VERIFIED_RECORDS_MAY_BE_SIGNED" }
            require(isVerifiedRecord(record.canonicalBytes())) { "ONLY_VERIFIED_RECORDS_MAY_BE_SIGNED" }
            require(record.chainIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) { "SIGNED_RECORD_CHAIN_ID_INVALID" }
            return encode(record.canonicalBytes(), "legacy-attestation-v1", record.chainIdentifier, "legacy", key)
        }

        fun create(record: VerifiedRunRecord, key: DeviceSigner.KeyInfo): ByteArray {
            val metadata = VerifiedRecordCodec.validateIssuedRecord(record)
            return encode(record.canonicalBytes(), VerifiedRecordCodec.KIND, metadata.chainId, metadata.networkId, key)
        }

        private fun encode(record: ByteArray, recordKind: String, chainIdentifier: String, networkIdentifier: String,
                           key: DeviceSigner.KeyInfo): ByteArray {
            require(record.size in 1..MAX_RECORD_BYTES) { "SIGNED_RECORD_SIZE_INVALID" }
            require(recordKind in setOf(VerifiedRecordCodec.KIND, "legacy-attestation-v1")) { "SIGNED_RECORD_KIND_INVALID" }
            require(chainIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}"))) { "SIGNED_RECORD_CHAIN_ID_INVALID" }
            require(networkIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}"))) { "SIGNED_RECORD_NETWORK_ID_INVALID" }
            require(key.certificateChainBase64.size in 2..MAX_CERTIFICATES) { "ATTESTATION_CHAIN_COUNT_INVALID" }
            val challenge = decodeHexBounded(key.attestationChallengeHex, 32)
            val chain = key.certificateChainBase64.map { encoded ->
                require(encoded.length in 1..((MAX_CERT_BYTES * 4 / 3) + 8)) { "ATTESTATION_CERTIFICATE_SIZE_INVALID" }
                val der = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { error("ATTESTATION_CERTIFICATE_BASE64_INVALID") }
                require(der.isNotEmpty() && der.size <= MAX_CERT_BYTES) { "ATTESTATION_CERTIFICATE_SIZE_INVALID" }
                der
            }
            validateFields(key.keyFingerprint, key.attestationDigest, key.policyId, key.hardware, challenge, chain)
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { data ->
                data.write(MAGIC); data.writeInt(VERSION)
                require(chain.size in 2..MAX_CERTIFICATES) { "ATTESTATION_CHAIN_COUNT_INVALID" }
                require(chain.sumOf { it.size } <= MAX_CHAIN_BYTES) { "ATTESTATION_CHAIN_SIZE_INVALID" }
                data.writeField(record); data.writeField(recordKind.toByteArray(Charsets.US_ASCII))
                data.writeField(chainIdentifier.toByteArray(Charsets.UTF_8)); data.writeField(networkIdentifier.toByteArray(Charsets.UTF_8))
                data.writeField("VERIFIED".toByteArray(Charsets.US_ASCII))
                data.writeField(key.keyFingerprint.toByteArray(Charsets.US_ASCII))
                data.writeField(challenge); data.writeField(key.attestationDigest.toByteArray(Charsets.US_ASCII))
                data.writeField(key.policyId.toByteArray(Charsets.UTF_8))
                data.writeField(key.hardware.toByteArray(Charsets.UTF_8))
                data.writeInt(chain.size)
                    chain.forEach { data.writeField(it) }
            }
            val bytes = out.toByteArray()
            require(bytes.size <= MAX_PAYLOAD_BYTES) { "SIGNED_PAYLOAD_SIZE_INVALID" }
            return bytes
        }

        fun decode(bytes: ByteArray): SignedRecordPayload {
            require(bytes.size in 12..MAX_PAYLOAD_BYTES) { "SIGNED_PAYLOAD_SIZE_INVALID" }
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val magic = ByteArray(MAGIC.size); input.readFully(magic)
                require(magic.contentEquals(MAGIC)) { "SIGNED_PAYLOAD_MAGIC_INVALID" }
                require(input.readInt() == VERSION) { "SIGNED_PAYLOAD_VERSION_UNSUPPORTED" }
                val record = input.readField(MAX_RECORD_BYTES)
                val recordKind = input.readField(64).toString(Charsets.US_ASCII)
                val chainId = input.readField(128).toString(Charsets.UTF_8)
                val networkId = input.readField(128).toString(Charsets.UTF_8)
                val resultStatus = input.readField(32).toString(Charsets.US_ASCII)
                val fingerprint = input.readField(128).toString(Charsets.US_ASCII)
                val challenge = input.readField(64)
                val attestationDigest = input.readField(128).toString(Charsets.US_ASCII)
                val policy = input.readField(128).toString(Charsets.UTF_8)
                val kind = input.readField(256).toString(Charsets.UTF_8)
                val count = input.readInt()
                require(count in 2..MAX_CERTIFICATES) { "ATTESTATION_CHAIN_COUNT_INVALID" }
                var total = 0
                val chain = (0 until count).map {
                    val der = input.readField(MAX_CERT_BYTES)
                    total += der.size
                    require(total <= MAX_CHAIN_BYTES) { "ATTESTATION_CHAIN_SIZE_INVALID" }
                    der
                }
                require(input.available() == 0) { "SIGNED_PAYLOAD_TRAILING_DATA" }
                require(recordKind in setOf(VerifiedRecordCodec.KIND, "legacy-attestation-v1") &&
                    chainId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) &&
                    networkId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) && resultStatus == "VERIFIED") {
                    "SIGNED_RECORD_NOT_VERIFIED"
                }
                validateFields(fingerprint, attestationDigest, policy, kind, challenge, chain)
                if (recordKind == VerifiedRecordCodec.KIND) {
                    val metadata = VerifiedRecordCodec.decode(record)
                    require(metadata.chainId == chainId && metadata.networkId == networkId) { "SIGNED_RECORD_CHAIN_METADATA_MISMATCH" }
                } else {
                    require(networkId == "legacy" && isVerifiedRecord(record)) { "SIGNED_RECORD_NOT_VERIFIED" }
                }
                return SignedRecordPayload(record, recordKind, chainId, networkId, resultStatus, fingerprint, challenge,
                    attestationDigest, policy, kind, chain)
            }
        }

        fun isVerifiedRecord(record: ByteArray): Boolean = runCatching {
            val fields = record.toString(Charsets.UTF_8).split('\n')
            fields.size >= 12 && fields[5] == "verified" && fields[0].toLong() >= 0
        }.getOrDefault(false)

        fun fingerprint(spki: ByteArray): String = sha256(spki)

        fun attestationDigest(challenge: ByteArray, chain: List<ByteArray>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            DataOutputStream(DigestOutputStreamCompat(digest)).use { out ->
                out.writeField(challenge)
                out.writeInt(chain.size)
                chain.forEach { certificate -> out.writeField(certificate) }
            }
            return digest.digest().toHex()
        }

        private fun validateFields(fingerprint: String, digest: String, policy: String, kind: String,
                                   challenge: ByteArray, chain: List<ByteArray>) {
            require(fingerprint.matches(Regex("[0-9a-f]{64}"))) { "KEY_FINGERPRINT_INVALID" }
            require(digest.matches(Regex("[0-9a-f]{64}"))) { "ATTESTATION_DIGEST_INVALID" }
            require(policy.matches(Regex("[A-Za-z0-9._/-]{1,128}"))) { "ATTESTATION_POLICY_ID_INVALID" }
            require(kind.isNotBlank() && kind.length <= 256) { "KEY_KIND_CLAIM_INVALID" }
            require(challenge.size in 16..64) { "ATTESTATION_CHALLENGE_SIZE_INVALID" }
            require(chain.size in 2..MAX_CERTIFICATES && chain.sumOf { it.size } <= MAX_CHAIN_BYTES) { "ATTESTATION_CHAIN_SIZE_INVALID" }
            require(chain.all { it.isNotEmpty() && it.size <= MAX_CERT_BYTES }) { "ATTESTATION_CERTIFICATE_SIZE_INVALID" }
            require(attestationDigest(challenge, chain) == digest) { "ATTESTATION_DIGEST_MISMATCH" }
        }

        private fun decodeHexBounded(hex: String, maxBytes: Int): ByteArray {
            require(hex.length in 32..(maxBytes * 2) && hex.length % 2 == 0 && hex.matches(Regex("[0-9a-fA-F]+"))) {
                "ATTESTATION_CHALLENGE_INVALID"
            }
            val bytes = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            require(bytes.size <= maxBytes) { "ATTESTATION_CHALLENGE_SIZE_INVALID" }
            return bytes
        }

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private fun DataOutputStream.writeField(bytes: ByteArray) { writeInt(bytes.size); write(bytes) }
        private fun DataInputStream.readField(max: Int): ByteArray {
            val size = readInt()
            require(size in 1..max && size <= available()) { "SIGNED_PAYLOAD_FIELD_SIZE_INVALID" }
            val field = ByteArray(size)
            readFully(field)
            return field
        }

        /** MessageDigest adapter without buffering the canonical transcript. */
        private class DigestOutputStreamCompat(private val digest: MessageDigest) : java.io.OutputStream() {
            override fun write(b: Int) { digest.update(b.toByte()) }
            override fun write(b: ByteArray, off: Int, len: Int) { digest.update(b, off, len) }
        }
    }
}
