package dev.caraalink.relay

import dev.caraalink.nativebridge.NativeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies AES-256-GCM BLE Auto-Pilot offer encryption, PIN-tag matching,
 * wrong-PIN rejection, tamper detection, and IV uniqueness using the real
 * Rust SHA-256 PIN digest (`NativeBridge.relayPinDigestHex`).
 */
class BleOfferCryptoTest {

    @Test
    fun encryptDecryptRoundTripAndPinTagMatchWithRustDigest() {
        val digest = NativeBridge.relayPinDigestHex("4821")
        assertEquals(64, digest.length)

        val payload = """{"type":"AF_AP_OFFER","ssid":"DIRECT-AF-9912","pass":"AF882311","ips":["192.168.49.1"],"port":18529}"""
        val blob = BleOfferCrypto.encryptOffer(payload, digest)
        assertNotNull("encryptOffer returned null", blob)
        assertEquals(payload, BleOfferCrypto.decryptOffer(blob!!, digest))

        val tag = BleOfferCrypto.pinTag(digest)
        assertNotNull(tag)
        assertEquals(4, tag!!.size)
        val serviceData = byteArrayOf(tag[0], tag[1], tag[2], tag[3], 0x12, 0x34)
        assertTrue(BleOfferCrypto.matchesPinTag(serviceData, digest))
        assertFalse(BleOfferCrypto.matchesPinTag(serviceData, NativeBridge.relayPinDigestHex("9999")))
    }

    @Test
    fun wrongPinAndTamperedCiphertextAreRejectedByGcm() {
        val goodDigest = NativeBridge.relayPinDigestHex("1234")
        val wrongDigest = NativeBridge.relayPinDigestHex("5678")
        val payload = """{"type":"AF_AP_OFFER","ssid":"AndroidShare_1234","pass":"SecretPass99","ips":["192.168.43.1"],"port":18529}"""
        val blob = BleOfferCrypto.encryptOffer(payload, goodDigest)!!

        assertNull("wrong PIN must fail GCM auth", BleOfferCrypto.decryptOffer(blob, wrongDigest))

        // Flip a single bit in the ciphertext / tag — GCM must reject.
        val tampered = blob.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertNull("tampered blob must fail GCM auth", BleOfferCrypto.decryptOffer(tampered, goodDigest))

        // Truncated blob must be rejected cleanly.
        assertNull(BleOfferCrypto.decryptOffer(blob.copyOfRange(0, 16), goodDigest))
    }

    @Test
    fun stress50EncryptionsAlwaysProduceUniqueNoncesAndValidDecrypts() {
        val digest = NativeBridge.relayPinDigestHex("7742")
        val payload = """{"type":"AF_AP_OFFER","ssid":"AF_5GHZ","pass":"Pass1234","ips":["192.168.49.1","192.168.43.1"],"port":18529}"""
        val seenIvs = HashSet<String>()
        for (i in 0 until 50) {
            val blob = BleOfferCrypto.encryptOffer(payload, digest)!!
            val ivHex = blob.copyOfRange(0, 12).joinToString("") { "%02x".format(it) }
            assertTrue("duplicate IV on cycle #$i", seenIvs.add(ivHex))
            assertEquals(payload, BleOfferCrypto.decryptOffer(blob, digest))
        }
    }
}
