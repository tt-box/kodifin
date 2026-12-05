package io.github.ttbox.kodifin.firetv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Connexion ADB classique : la poignée de main peut attendre l'acceptation de la clé (délai long),
 * mais une fois connectée, une commande sans réponse échoue au délai de lecture court.
 */
class AdbClassicConnectionTest {
    @Test
    fun `handshake waits for key approval but commands use the short read timeout`() {
        val executor = Executors.newSingleThreadExecutor()
        val keys = Files.createTempDirectory("adbkeys").toFile()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val release = CountDownLatch(1)
        try {
            executor.submit {
                server.accept().use { raw ->
                    val input = DataInputStream(raw.getInputStream())
                    assertEquals(AdbTlsConnection.CMD_CNXN, AdbTlsConnection.readHeader(input).command)
                    // Utilisateur qui accepte la clé après un moment : plus long que le délai de lecture.
                    Thread.sleep(HANDSHAKE_DELAY_MS)
                    val banner = "device::ro.product.name=tv;features=shell_v2".toByteArray()
                    AdbTlsConnection.writeMessage(raw.getOutputStream(), AdbTlsConnection.CMD_CNXN, 0x01000001, 256 * 1024, banner)
                    // Ensuite, plus aucune réponse (téléviseur en veille) jusqu'à la fin du test.
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            val dadb = AdbClassicConnection.open(
                "127.0.0.1", server.localPort, AdbKeys.load(keys),
                connectTimeoutMs = 2_000, handshakeTimeoutMs = 10_000, readTimeoutMs = READ_TIMEOUT_MS,
            )
            try {
                assertTrue(dadb.supportsFeature("shell_v2"))
                val start = System.nanoTime()
                try {
                    dadb.shell("echo")
                    fail("la commande sans réponse aurait dû échouer")
                } catch (e: AssertionError) {
                    throw e
                } catch (_: Exception) {
                    // Délai de lecture dépassé (exception de dadb ou du socket).
                }
                val elapsedMs = (System.nanoTime() - start) / 1_000_000
                assertTrue("échec après $elapsedMs ms", elapsedMs < 5_000)
            } finally {
                dadb.close()
            }
        } finally {
            release.countDown()
            server.close()
            executor.shutdownNow()
            keys.deleteRecursively()
        }
    }

    private companion object {
        const val READ_TIMEOUT_MS = 300
        const val HANDSHAKE_DELAY_MS = 1_000L
    }
}
