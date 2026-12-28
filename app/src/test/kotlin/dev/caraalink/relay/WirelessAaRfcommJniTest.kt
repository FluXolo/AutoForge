package dev.caraalink.relay

import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.WirelessAaAcceptorCallback
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WirelessAaRfcommJniTest {

    @Test
    fun rfcommBootstrapFramesAndRepliesMatchAawProtocol() {
        val ver = NativeBridge.waaBuildVersionRequest(false)
        assertTrue(ver.size > 4)
        // [u16 BE len][u16 BE msg_id=4]
        assertEquals(4, ((ver[2].toInt() and 0xFF) shl 8) or (ver[3].toInt() and 0xFF))

        val prof = WirelessAaRfcommResponder.DongleApProfile(
            ipAddress = "192.168.43.1",
            port = 5288,
            ssid = "AutoForge_AP",
            password = "supersecretpassword",
            bssid = "02:41:46:57:41:41",
            is5Ghz = false,
        ).toJson()

        // Phone answers WifiVersionResponse (id=5) -> dongle returns WifiStartRequest (id=1)
        val step1 = JSONObject(NativeBridge.waaHandlePhoneFrameJson(prof, 5, ByteArray(0))!!)
        val reply1 = WirelessAaRfcommResponder.hexToBytes(step1.getJSONArray("repliesHex").getString(0))
        assertEquals(1, ((reply1[2].toInt() and 0xFF) shl 8) or (reply1[3].toInt() and 0xFF))

        // Phone sends WifiInfoRequest (id=2) -> dongle returns WifiInfoResponse (id=3)
        val step2 = JSONObject(NativeBridge.waaHandlePhoneFrameJson(prof, 2, ByteArray(0))!!)
        val reply2 = WirelessAaRfcommResponder.hexToBytes(step2.getJSONArray("repliesHex").getString(0))
        assertEquals(3, ((reply2[2].toInt() and 0xFF) shl 8) or (reply2[3].toInt() and 0xFF))
        assertTrue(String(reply2, Charsets.UTF_8).contains("AutoForge_AP"))

        // Phone sends WifiPingRequest (id=8) -> dongle echoes WifiPingResponse (id=9)
        val pingPayload = byteArrayOf(0x08, 0x2A)
        val step3 = JSONObject(NativeBridge.waaHandlePhoneFrameJson(prof, 8, pingPayload)!!)
        val reply3 = WirelessAaRfcommResponder.hexToBytes(step3.getJSONArray("repliesHex").getString(0))
        assertEquals(9, ((reply3[2].toInt() and 0xFF) shl 8) or (reply3[3].toInt() and 0xFF))
        assertArrayEquals(pingPayload, reply3.copyOfRange(4, reply3.size))
    }

    @Test
    fun wirelessAaAcceptorSplicesTcpOverLoopback() {
        val connectedLatch = CountDownLatch(1)
        var localPortFromCb = 0
        val handle = NativeBridge.waaAcceptorStart(
            0,
            object : WirelessAaAcceptorCallback {
                override fun onLog(line: String) {}
                override fun onPhoneConnected(peer: String, localAaPort: Int) {
                    localPortFromCb = localAaPort
                    connectedLatch.countDown()
                }
                override fun onPhoneDisconnected(peer: String) {}
            },
        )
        assertTrue(handle > 0L)
        try {
            val listenPort = NativeBridge.waaAcceptorListenPort(handle)
            assertTrue(listenPort > 0)

            val phoneSock = Socket("127.0.0.1", listenPort)
            assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue(NativeBridge.waaAcceptorIsConnected(handle))
            assertTrue(localPortFromCb > 0)

            val huSock = Socket("127.0.0.1", localPortFromCb)
            val msg = "AAP_HELLO_WAA".toByteArray(Charsets.US_ASCII)
            huSock.getOutputStream().write(msg)
            huSock.getOutputStream().flush()

            val rx = ByteArray(msg.size)
            assertEquals(msg.size, phoneSock.getInputStream().read(rx))
            assertArrayEquals(msg, rx)

            phoneSock.close()
            huSock.close()
        } finally {
            NativeBridge.waaAcceptorDestroy(handle)
        }
    }
}
