package dev.caraalink.aa

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

/**
 * Direct regression tests for the v3.7.0 zero-connect port 5277 fix in [HeadUnitShellWorker].
 *
 * Android Auto's `DeveloperHeadUnitNetworkService` only accepts ONE client connection slot:
 * any probe that calls `Socket().connect()` consumes that slot and permanently wedges AA so
 * subsequent `VERSION_REQUEST` reads time out (`os error 11`).
 */
class HeadUnitShellWorkerPortProbeTest {

    @Test
    fun isPortListeningDetectsSingleSlotServerWithoutConsumingConnectionSlot() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            repeat(10) {
                assertTrue(
                    "Passive probe must detect listening single-slot server on iteration $it",
                    HeadUnitShellWorker.isPortListening(port),
                )
            }
            server.soTimeout = 250
            val accepted = try {
                server.accept().close()
                true
            } catch (_: SocketTimeoutException) {
                false
            }
            assertFalse(
                "HeadUnitShellWorker.isPortListening MUST NEVER connect to AA's single TCP slot",
                accepted,
            )
        }
    }

    @Test
    fun isPortListeningReturnsFalseForFreePort() {
        val freePort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertFalse(HeadUnitShellWorker.isPortListening(freePort))
    }

    @Test
    fun parseProcNetTcpListeningMatchesExactPortAndListenStateOnly() {
        val procTcp6Listening = """
              sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000000000000000000000000000:149D 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 10270        0 987654 1 0000000000000000 100 0 0 10 0
        """.trimIndent()
        assertTrue(HeadUnitShellWorker.parseProcNetTcpListening(procTcp6Listening, 5277))
        assertFalse(HeadUnitShellWorker.parseProcNetTcpListening(procTcp6Listening, 5278))

        val procEstablishedOnly = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 0100007F:149D 0100007F:EA01 01 00000000:00000000 00:00000000 00000000 10270        0 12345 1 00000000 20 4 0 10 -1
               1: 0100007F:149D 0100007F:EA02 06 00000000:00000000 00:00000000 00000000 10270        0 12346 1 00000000 20 4 0 10 -1
        """.trimIndent()
        assertFalse(HeadUnitShellWorker.parseProcNetTcpListening(procEstablishedOnly, 5277))
        assertFalse(HeadUnitShellWorker.parseProcNetTcpListening("", 5277))
        assertFalse(HeadUnitShellWorker.parseProcNetTcpListening(procTcp6Listening, 0))
    }
}
