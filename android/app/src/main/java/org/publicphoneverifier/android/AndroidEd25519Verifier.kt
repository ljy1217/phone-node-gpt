package org.publicphoneverifier.android

import core.SignatureVerifier
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters

/** Uses BC's lightweight Ed25519 implementation, including API 26–32 devices. */
class AndroidEd25519Verifier : SignatureVerifier {
    override fun verify(algorithm: String, publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (!algorithm.equals("Ed25519", true) || publicKey.size != 32 || signature.size != 64) return false
        return runCatching {
            Ed25519Signer().apply {
                init(false, Ed25519PublicKeyParameters(publicKey, 0))
                update(message, 0, message.size)
            }.verifySignature(signature)
        }.getOrDefault(false)
    }
}
