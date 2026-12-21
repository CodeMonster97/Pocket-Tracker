package dev.pocketfinder

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

/**
 * Device identity = a non-exportable EC P-256 key generated inside AndroidKeyStore.
 * The private key never leaves the TEE/StrongBox-backed keystore and is used to sign
 * every backend request, so no long-lived bearer credential exists on the phone.
 */
object DeviceKeys {
    private const val ALIAS = "pf_device_signing_key"
    private const val PROVIDER = "AndroidKeyStore"

    private fun load(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun privateKey(): PrivateKey {
        val ks = load()
        (ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let { return it.privateKey }
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        gen.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        gen.generateKeyPair()
        return (ks.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry).privateKey
    }

    private fun publicKey(): PublicKey {
        val ks = load()
        (ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let { return it.certificate.publicKey }
        privateKey()
        return (ks.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry).certificate.publicKey
    }

    /** SPKI DER, standard base64 (what the backend stores). */
    fun publicKeyB64(): String = Base64.encodeToString(publicKey().encoded, Base64.NO_WRAP)

    fun sign(canonical: String): String = signBytes(canonical.toByteArray(Charsets.UTF_8))

    fun signBytes(bytes: ByteArray): String {
        val s = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey())
            update(bytes)
        }
        return b64u(s.sign())
    }

    /** Verifies a command against the pinned backend public key. Fails closed. */
    fun verifyPinned(canonical: String, signatureB64: String): Boolean {
        val pinned = PfConfig.commandPublicKeyB64
        if (pinned.isEmpty() || signatureB64.isEmpty()) return false
        return try {
            val der = Base64.decode(pinned, Base64.DEFAULT)
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
            val sig = Signature.getInstance("SHA256withECDSA").apply {
                initVerify(pub)
                update(canonical.toByteArray(Charsets.UTF_8))
            }
            sig.verify(b64uDecode(signatureB64))
        } catch (_: Exception) {
            false
        }
    }

    fun b64u(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun b64uDecode(s: String): ByteArray =
        Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun randomNonce(): String {
        val b = ByteArray(16)
        java.security.SecureRandom().nextBytes(b)
        return b64u(b)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(d.size * 2)
        for (byte in d) sb.append(HEX[(byte.toInt() shr 4) and 0xF]).append(HEX[byte.toInt() and 0xF])
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
