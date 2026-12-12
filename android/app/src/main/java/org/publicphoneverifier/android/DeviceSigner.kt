package org.publicphoneverifier.android

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo as AndroidKeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import core.AttestationRecord
import core.ResultStatus
import core.VerifiedRunRecord
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

/** Signs only VERIFIED records. Signatures bind the record to a key and its attestation material.
 * Hardware kind is a local platform report until a verifier checks trusted roots and revocations. */
internal class DeviceSigner(private val context: Context? = null) {
    data class KeyInfo(
        val alias: String,
        val hardware: String,
        val attestationChallengeHex: String,
        val certificateChainBase64: List<String>,
        val keyFingerprint: String,
        val attestationDigest: String,
        val policyId: String = SignedRecordPayload.UNTRUSTED_POLICY_ID,
    )

    private val aliasPrefix = "mobile1.device-attestation.ecdsa-p256."
    private val alias = "${aliasPrefix}v2"
    private val attestationOid = "1.3.6.1.4.1.11129.2.1.17"

    @Deprecated("Legacy AttestationRecord path; new runtime must use core-issued VerifiedRunRecord")
    @Synchronized fun signRecord(record: AttestationRecord): ByteArray {
        require(record.status == ResultStatus.VERIFIED) { "ONLY_VERIFIED_RECORDS_MAY_BE_SIGNED" }
        require(record.slot >= 0 && record.chainIdentifier.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) {
            "SIGNED_RECORD_IDENTITY_INVALID"
        }
        val payload = SignedRecordPayload.create(record, keyInfo())
        return signPayload(payload)
    }

    /** This overload accepts only the core-issued token; Android cannot mint VERIFIED records. */
    @Synchronized fun signVerified(record: VerifiedRunRecord): ByteArray {
        return signPayload(SignedRecordPayload.create(record, keyInfo()))
    }

    private fun signPayload(payload: ByteArray): ByteArray {
        ensureKey()
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = (ks.getKey(alias, null) as? java.security.PrivateKey)
            ?: error("KEYSTORE_PRIVATE_KEY_MISSING")
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payload)
            sign()
        }
    }

    @Synchronized fun keyInfo(): KeyInfo {
        ensureKey()
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val certificates = ks.getCertificateChain(alias)?.map { it as? X509Certificate
            ?: error("ATTESTATION_CERTIFICATE_TYPE_INVALID") } ?: error("ATTESTATION_CERTIFICATE_CHAIN_MISSING")
        require(certificates.size in 2..SignedRecordPayload.MAX_CERTIFICATES) { "ATTESTATION_CHAIN_COUNT_INVALID" }
        val ders = certificates.map { it.encoded }
        require(ders.sumOf { it.size } <= SignedRecordPayload.MAX_CHAIN_BYTES && ders.all { it.size <= SignedRecordPayload.MAX_CERT_BYTES }) {
            "ATTESTATION_CHAIN_SIZE_INVALID"
        }
        val challenge = challengeFromPreferences() ?: error("ATTESTATION_CHALLENGE_MISSING")
        require(challenge.size == 32) { "ATTESTATION_CHALLENGE_SIZE_INVALID" }
        validateLeafChallenge(certificates.first(), challenge)
        val key = certificates.first().publicKey.encoded
        val fingerprint = SignedRecordPayload.fingerprint(key)
        val digest = SignedRecordPayload.attestationDigest(challenge, ders)
        return KeyInfo(alias, hardwareKind(), challenge.toHex(), ders.map { Base64.encodeToString(it, Base64.NO_WRAP) },
            fingerprint, digest)
    }

    /** Verifies against a still-retained local AndroidKeyStore public key. It deliberately does
     * not claim an externally trusted hardware identity without root/revocation policy. */
    fun verifyPersisted(canonical: ByteArray, signature: ByteArray): Boolean = runCatching {
        val payload = SignedRecordPayload.decode(canonical)
        if (payload.policyId != SignedRecordPayload.UNTRUSTED_POLICY_ID) return false
        val factory = CertificateFactory.getInstance("X.509")
        val chain = payload.certificateChainDer.map {
            factory.generateCertificate(ByteArrayInputStream(it)) as X509Certificate
        }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val localKeyMatches = ks.aliases().toList().asSequence().filter { it.startsWith(aliasPrefix) }
            .mapNotNull { name -> ks.getCertificate(name) as? X509Certificate }
            .any { SignedRecordPayload.fingerprint(it.publicKey.encoded) == payload.keyFingerprint }
        if (!localKeyMatches) return false
        if (SignedRecordPayload.fingerprint(chain.first().publicKey.encoded) != payload.keyFingerprint) return false
        for (index in 0 until chain.lastIndex) {
            if (chain[index].issuerX500Principal != chain[index + 1].subjectX500Principal) return false
            chain[index].verify(chain[index + 1].publicKey)
        }
        if (chain.last().issuerX500Principal == chain.last().subjectX500Principal) {
            chain.last().verify(chain.last().publicKey)
        }
        val extension = chain.asReversed().firstNotNullOfOrNull { it.getExtensionValue(attestationOid) } ?: return false
        KeyAttestationVerifier.validateDescription(extension, payload.attestationChallenge)
        val digest = SignedRecordPayload.attestationDigest(payload.attestationChallenge, payload.certificateChainDer)
        if (digest != payload.attestationDigest) return false
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(chain.first().publicKey)
            update(canonical)
            verify(signature)
        }
    }.getOrDefault(false)

    private fun hardwareKind(): String {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = ks.getKey(alias, null) as? java.security.PrivateKey ?: error("KEYSTORE_PRIVATE_KEY_MISSING")
        val info = KeyFactory.getInstance(privateKey.algorithm, "AndroidKeyStore")
            .getKeySpec(privateKey, AndroidKeyInfo::class.java)
        val platformClaim = if (Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
            else -> error("HARDWARE_KEYSTORE_REQUIRED")
        } else if (info.isInsideSecureHardware) "TEE/StrongBox (구분 불가)" else error("HARDWARE_KEYSTORE_REQUIRED")
        return "$platformClaim (기기 보고, 인증서 신뢰·폐기 검증 전)"
    }

    @Synchronized private fun ensureKey() {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (ks.containsAlias(alias)) {
            val challenge = challengeFromPreferences() ?: error("ATTESTATION_CHALLENGE_MISSING_KEY_RETAINED")
            val chain = ks.getCertificateChain(alias)?.mapNotNull { it as? X509Certificate }
                ?: error("ATTESTATION_CERTIFICATE_CHAIN_MISSING")
            require(chain.size in 2..SignedRecordPayload.MAX_CERTIFICATES) { "ATTESTATION_CHAIN_COUNT_INVALID" }
            validateLeafChallenge(chain.first(), challenge)
            hardwareKind() // refuse software-only keys; never silently delete old key on metadata failure.
            return
        }
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.remove("challenge")?.commit()
        try { generate(strongBox = true) } catch (_: Exception) {
            val refreshed = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (refreshed.containsAlias(alias)) refreshed.deleteEntry(alias)
            generate(strongBox = false)
        }
        hardwareKind() // refuse software-only keys
    }

    private fun validateLeafChallenge(leaf: X509Certificate, challenge: ByteArray) {
        val extension = leaf.getExtensionValue(attestationOid) ?: error("ATTESTATION_EXTENSION_MISSING")
        KeyAttestationVerifier.validateDescription(extension, challenge)
    }

    private fun generate(strongBox: Boolean) {
        val challenge = ByteArray(32).also(SecureRandom()::nextBytes)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= 28) setIsStrongBoxBacked(true) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec); generateKeyPair()
        }
        val saved = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString("challenge", Base64.encodeToString(challenge, Base64.NO_WRAP))?.commit()
        require(saved == true) { "ATTESTATION_CHALLENGE_PERSIST_FAILED" }
    }

    private fun challengeFromPreferences(): ByteArray? = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getString("challenge", null)?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
    companion object { private const val PREFS = "mobile1_attestation_v1" }
}
