package io.github.ttbox.kodifin.firetv

import io.github.ttbox.kodifin.model.RemoteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test
    fun `an opening waiting for key approval is interrupted by the cancelled caller`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val keys = Files.createTempDirectory("adbkeys").toFile()
        val server = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        val handshakeStarted = CountDownLatch(1)
        val clientGone = CountDownLatch(1)
        try {
            executor.submit {
                server.accept().use { raw ->
                    val input = DataInputStream(raw.getInputStream())
                    assertEquals(AdbTlsConnection.CMD_CNXN, AdbTlsConnection.readHeader(input).command)
                    // Le téléviseur attend que l'utilisateur accepte la clé : aucune réponse.
                    handshakeStarted.countDown()
                    // Fin de flux ou connexion réinitialisée : le client a fermé son socket.
                    if (runCatching { input.read() < 0 }.getOrDefault(true)) clientGone.countDown()
                }
                // Connexion suivante refusée aussitôt : la commande doit échouer vite, pas attendre.
                server.accept().close()
            }
            val shell = DadbShell("127.0.0.1", server.localPort, keys, timeoutMs = 2_000)
            val pending = async(Dispatchers.IO) { shell.shell("echo") }
            assertTrue(handshakeStarted.await(5, TimeUnit.SECONDS))
            // Bien avant les 30 s de la poignée de main : appelant rendu et socket fermé.
            withTimeout(2_000) { pending.cancelAndJoin() }
            assertTrue("socket de la poignée de main fermé", clientGone.await(2, TimeUnit.SECONDS))
            val start = System.nanoTime()
            try {
                shell.shell("echo")
                fail("la connexion refusée aurait dû échouer")
            } catch (_: RemoteException) {
                // Attendu : connexion fermée par l'appareil.
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("échec après $elapsedMs ms", elapsedMs < 5_000)
            shell.close()
        } finally {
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
