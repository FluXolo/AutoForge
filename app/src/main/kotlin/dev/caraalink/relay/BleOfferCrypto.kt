package dev.caraalink.relay

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure authenticated encryption helper for BLE Auto-Pilot offers.
 *
 * Uses the 32-byte SHA-256 PIN digest (from Rust `relayPinDigestHex`) as an
 * AES-256-GCM key so:
 * - Public BLE advertisements only expose a 4-byte PIN tag + 2-byte random nonce
 *   (zero plaintext SSID/WPA2 passphrase ever hits the air).
 * - GATT characteristic reads are AES-256-GCM encrypted and authenticated:
 *   a wrong PIN or tampered payload fails GCM tag verification immediately.
 */
object BleOfferCrypto {

    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val TAG_BYTES = 4
    private val rng = SecureRandom()

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length != 64) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** First 4 bytes of the 32-byte PIN digest, placed in BLE Service Data for fast HW filtering. */
    fun pinTag(pinDigestHex: String): ByteArray? =
        hexToBytes(pinDigestHex)?.copyOfRange(0, TAG_BYTES)

    fun matchesPinTag(serviceData: ByteArray?, pinDigestHex: String): Boolean {
        if (serviceData == null || serviceData.size < TAG_BYTES) return false
        val expected = pinTag(pinDigestHex) ?: return false
        var diff = 0
        for (i in 0 until TAG_BYTES) {
            diff = diff or ((serviceData[i].toInt() and 0xFF) xor (expected[i].toInt() and 0xFF))
        }
        return diff == 0
    }

    /** Returns `12-byte IV || AES-256-GCM(ciphertext + 16-byte tag)`. */
    fun encryptOffer(plainJson: String, pinDigestHex: String): ByteArray? {
        val keyBytes = hexToBytes(pinDigestHex) ?: return null
        return runCatching {
            val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            val ct = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
            ByteArray(IV_BYTES + ct.size).also { out ->
                System.arraycopy(iv, 0, out, 0, IV_BYTES)
                System.arraycopy(ct, 0, out, IV_BYTES, ct.size)
            }
        }.getOrNull()
    }

    /** Decrypts and authenticates an AES-256-GCM offer blob. Returns null on wrong PIN or tampering. */
    fun decryptOffer(blob: ByteArray, pinDigestHex: String): String? {
        if (blob.size <= IV_BYTES + 16) return null
        val keyBytes = hexToBytes(pinDigestHex) ?: return null
        return runCatching {
            val iv = blob.copyOfRange(0, IV_BYTES)
            val ct = blob.copyOfRange(IV_BYTES, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }
}
