package dev.takt.app.protocol.xiaomi

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Verified cryptographic primitives for Xiaomi Mi Fitness / HyperOS / Vela watches:
 *  - HKDF-SHA256 session key derivation (info = "miwear-auth")
 *  - AES-128-CCM (32-bit MAC, 12-byte LE nonce) for Auth Step 3 & BLE V1
 *  - AES-128-CTR stateless per-packet cipher (key reused as IV) for BLE V2 & SPP V2
 */
object XiaomiCrypto {
    private val MIWEAR_AUTH_INFO = "miwear-auth".toByteArray(Charsets.US_ASCII)
    private val secureRandom = SecureRandom()

    data class SessionKeys(
        val decryptionKey: ByteArray,   // OKM[0..15]
        val encryptionKey: ByteArray,   // OKM[16..31]
        val decryptionNonce: ByteArray, // OKM[32..35]
        val encryptionNonce: ByteArray, // OKM[36..39]
    )

    fun randomNonce16(): ByteArray = ByteArray(16).also { secureRandom.nextBytes(it) }

    fun parseAuthKeyHex(hex: String): ByteArray {
        val cleaned = hex.trim().removePrefix("0x").removePrefix("0X").replace(" ", "").replace(":", "")
        require(cleaned.length == 32 && cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Auth key must be exactly 32 hex characters (16 bytes)"
        }
        return ByteArray(16) { i ->
            cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * Step 3 key derivation from phoneNonce (16B), watchNonce (16B), and authKey (16B).
     * Note: salt = phoneNonce || watchNonce is the HMAC key; authKey is the HMAC message.
     */
    fun deriveSessionKeys(
        authKey16: ByteArray,
        phoneNonce16: ByteArray,
        watchNonce16: ByteArray
    ): SessionKeys {
        require(authKey16.size == 16)
        require(phoneNonce16.size == 16)
        require(watchNonce16.size == 16)

        val salt = phoneNonce16 + watchNonce16
        val prk = hmacSha256(key = salt, data = authKey16)
        val t1 = hmacSha256(key = prk, data = MIWEAR_AUTH_INFO + byteArrayOf(0x01))
        val t2 = hmacSha256(key = prk, data = t1 + MIWEAR_AUTH_INFO + byteArrayOf(0x02))
        val okm = t1 + t2 // 64 bytes

        return SessionKeys(
            decryptionKey = okm.copyOfRange(0, 16),
            encryptionKey = okm.copyOfRange(16, 32),
            decryptionNonce = okm.copyOfRange(32, 36),
            encryptionNonce = okm.copyOfRange(36, 40),
        )
    }

    fun verifyWatchHmac(
        keys: SessionKeys,
        watchNonce16: ByteArray,
        phoneNonce16: ByteArray,
        watchHmac: ByteArray
    ): Boolean {
        val expected = hmacSha256(key = keys.decryptionKey, data = watchNonce16 + phoneNonce16)
        return expected.contentEquals(watchHmac)
    }

    fun computePhoneConfirmHmac(
        keys: SessionKeys,
        phoneNonce16: ByteArray,
        watchNonce16: ByteArray
    ): ByteArray = hmacSha256(key = keys.encryptionKey, data = phoneNonce16 + watchNonce16)

    /** AES-128-CCM (32-bit / 4-byte MAC, no AAD) for Auth Step 3 & BLE V1 */
    fun encryptCcm(key16: ByteArray, nonce4: ByteArray, counter: Int, plaintext: ByteArray): ByteArray {
        val nonce12 = buildCcmNonce(nonce4, counter)
        val cipher = CCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(true, AEADParameters(KeyParameter(key16), 32, nonce12, null))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        val finalLen = cipher.doFinal(out, len)
        return out.copyOf(len + finalLen)
    }

    fun decryptCcm(key16: ByteArray, nonce4: ByteArray, counter: Int, ciphertextWithTag: ByteArray): ByteArray {
        val nonce12 = buildCcmNonce(nonce4, counter)
        val cipher = CCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(false, AEADParameters(KeyParameter(key16), 32, nonce12, null))
        val out = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        val len = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, out, 0)
        val finalLen = cipher.doFinal(out, len)
        return out.copyOf(len + finalLen)
    }

    /** V2 Stateless per-packet AES-128-CTR where IV == key */
    fun encryptV2(keys: SessionKeys, plaintext: ByteArray): ByteArray =
        aesCtrStateless(keys.encryptionKey, plaintext, Cipher.ENCRYPT_MODE)

    fun decryptV2(keys: SessionKeys, ciphertext: ByteArray): ByteArray =
        aesCtrStateless(keys.decryptionKey, ciphertext, Cipher.DECRYPT_MODE)

    private fun aesCtrStateless(key16: ByteArray, input: ByteArray, mode: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(mode, SecretKeySpec(key16, "AES"), IvParameterSpec(key16))
        return cipher.doFinal(input)
    }

    private fun buildCcmNonce(nonce4: ByteArray, counter: Int): ByteArray {
        require(nonce4.size == 4)
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(nonce4)
            .putInt(0)
            .putInt(counter)
            .array()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
