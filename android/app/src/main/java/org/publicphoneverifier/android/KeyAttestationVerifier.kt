package org.publicphoneverifier.android

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/** Offline verifier for exported Android Key Attestation chains. Caller must supply current Google trust roots and revocations. */
internal object KeyAttestationVerifier {
    private const val KEY_ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"
    data class Result(val hardwareLevel: String, val challengeHex: String, val leafPublicKeyEncodedBase64: String)

    fun verify(chainBase64: List<String>, expectedChallenge: ByteArray, trustedRootCertificates: List<X509Certificate>,
               revokedSerialHex: Set<String> = emptySet()): Result {
        require(chainBase64.size in 2..16 && expectedChallenge.isNotEmpty()) { "ATTESTATION_CHAIN_INPUT_INVALID" }
        require(chainBase64.sumOf { it.length } <= 400_000 && chainBase64.all { it.length in 1..100_000 } ) { "ATTESTATION_CHAIN_SIZE_INVALID" }
        require(trustedRootCertificates.isNotEmpty()) { "ATTESTATION_TRUST_ROOTS_REQUIRED" }
        val factory = CertificateFactory.getInstance("X.509")
        val chain = chainBase64.map { encoded ->
            val der = Base64.getDecoder().decode(encoded)
            require(der.size <= 65_536) { "ATTESTATION_CERTIFICATE_SIZE_INVALID" }
            factory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        }
        require(chain.map { it.encoded.toList() }.distinct().size == chain.size) { "ATTESTATION_CHAIN_DUPLICATE_CERTIFICATE" }
        chain.forEach { certificate ->
            require(certificate.serialNumber.toString(16).lowercase() !in revokedSerialHex.map(String::lowercase)) { "ATTESTATION_CERTIFICATE_REVOKED" }
        }
        for (i in 0 until chain.lastIndex) {
            require(chain[i].issuerX500Principal == chain[i + 1].subjectX500Principal) { "ATTESTATION_ISSUER_MISMATCH" }
            chain[i].verify(chain[i + 1].publicKey)
        }
        val leafKey = chain.first().publicKey as? java.security.interfaces.ECPublicKey
            ?: error("ATTESTATION_LEAF_KEY_TYPE_INVALID")
        require(leafKey.params.order.bitLength() == 256) { "ATTESTATION_LEAF_KEY_SIZE_INVALID" }
        val root = chain.last()
        require(trustedRootCertificates.any { it.encoded.contentEquals(root.encoded) }) { "ATTESTATION_UNTRUSTED_ROOT" }
        if (root.issuerX500Principal == root.subjectX500Principal) root.verify(root.publicKey)

        // Google specifies that the nearest-to-root occurrence is the trusted extension; do not trust later duplicates.
        val extensionValue = chain.asReversed().firstNotNullOfOrNull { it.getExtensionValue(KEY_ATTESTATION_OID) }
            ?: error("ATTESTATION_EXTENSION_MISSING")
        val level = validateDescription(extensionValue, expectedChallenge)
        return Result(level, expectedChallenge.joinToString("") { "%02x".format(it.toInt() and 0xff) },
            Base64.getEncoder().encodeToString(chain.first().publicKey.encoded))
    }

    private data class Description(val attestationSecurityLevel: Int, val keymasterSecurityLevel: Int, val challenge: ByteArray)

    internal fun validateDescription(extensionValue: ByteArray, expectedChallenge: ByteArray): String {
        val description = parseDescription(extensionValue)
        require(description.challenge.contentEquals(expectedChallenge)) { "ATTESTATION_CHALLENGE_MISMATCH" }
        require(description.attestationSecurityLevel in 1..2 && description.keymasterSecurityLevel in 1..2) {
            "ATTESTATION_SOFTWARE_SECURITY_LEVEL"
        }
        return if (description.attestationSecurityLevel == 2 && description.keymasterSecurityLevel == 2) "StrongBox" else "TEE"
    }

    private fun parseDescription(extensionValue: ByteArray): Description {
        val outer = ASN1Primitive.fromByteArray(extensionValue) as? ASN1OctetString ?: error("ATTESTATION_EXTENSION_ASN1_INVALID")
        val sequence = ASN1Primitive.fromByteArray(outer.octets) as? ASN1Sequence ?: error("ATTESTATION_DESCRIPTION_INVALID")
        // KeyDescription has a fixed eight-field ASN.1 schema. Accepting trailing
        // values silently risks interpreting a non-standard description as Android's.
        require(sequence.size() == 8) { "ATTESTATION_DESCRIPTION_FIELD_COUNT_INVALID" }
        fun integer(index: Int): Int = (sequence.getObjectAt(index).toASN1Primitive() as? ASN1Integer)
            ?.value?.intValueExact() ?: error("ATTESTATION_SECURITY_LEVEL_INVALID")
        val challenge = (sequence.getObjectAt(4).toASN1Primitive() as? ASN1OctetString)?.octets
            ?: error("ATTESTATION_CHALLENGE_INVALID")
        return Description(integer(1), integer(3), challenge)
    }
}
