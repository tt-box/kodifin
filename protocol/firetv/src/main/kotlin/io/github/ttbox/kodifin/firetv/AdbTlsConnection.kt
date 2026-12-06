package io.github.ttbox.kodifin.firetv

import dadb.AdbKeyPair
import dadb.AdbStream
import dadb.Dadb
import okio.sink
import okio.source
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Port `_adb-tls-connect._tcp` d'un appareil appairé (AOSP `protocol.txt`, `adb.cpp`) : CNXN en clair, STLS
 * (`0x534C5453`, version `0x01000000`) dans les deux sens, TLS 1.3, puis ADB habituel confié à dadb.
 * dadb 2.0.0 ne gère pas STLS : [DadbBridge] atteint ses internes pour lui remettre un flux chiffré.
 */
internal object AdbTlsConnection {
    const val CMD_CNXN = 0x4E584E43
    const val CMD_AUTH = 0x48545541
    const val CMD_STLS = 0x534C5453
    const val STLS_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 1024 * 1024

    /** [onSocket] reçoit le socket avant sa connexion : le fermer d'un autre fil interrompt l'ouverture. */
    fun open(
        host: String,
        port: Int,
        identity: AdbIdentity,
        connectTimeoutMs: Int,
        socketTimeoutMs: Int,
        onSocket: (Socket) -> Unit = {},
    ): Dadb {
        val socket = AdbTls.connect(host, port, connectTimeoutMs, socketTimeoutMs, onSocket)
        try {
            startTls(socket.getInputStream(), socket.getOutputStream())
            val ssl = AdbTls.handshake(socket, host, port, identity, socketTimeoutMs)
            try {
                return BridgedDadb(DadbBridge.open(ssl.source(), ssl.sink(), ssl), "TlsDadb")
            } catch (e: Exception) {
                runCatching { ssl.close() }
                throw e
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** Échoue si l'appareil ne demande pas TLS. */
    internal fun startTls(input: InputStream, output: OutputStream) {
        writeMessage(output, CMD_CNXN, DadbBridge.connectVersion(), DadbBridge.connectMaxData(), DadbBridge.connectPayload())
        val reply = readHeader(DataInputStream(input))
        when (reply.command) {
            CMD_STLS -> writeMessage(output, CMD_STLS, STLS_VERSION, 0, ByteArray(0))
            CMD_AUTH, CMD_CNXN -> throw IOException(
                "Ce port n'utilise pas le débogage sans fil (TLS) : utilisez l'ADB classique ou refaites l'appairage",
            )
            else -> throw IOException("Réponse ADB inattendue (0x${reply.command.toString(16)})")
        }
    }

    internal data class Header(val command: Int, val arg0: Int, val arg1: Int, val length: Int)

    /** Ignore la charge utile ; STLS n'en a pas. */
    internal fun readHeader(input: DataInputStream): Header {
        val buffer = ByteArray(24).also(input::readFully)
        val b = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        val header = Header(b.int, b.int, b.int, b.int)
        b.int // somme de contrôle
        val magic = b.int
        if (magic != header.command.inv()) throw IOException("En-tête ADB invalide")
        if (header.length < 0 || header.length > MAX_PAYLOAD) throw IOException("Charge ADB invalide")
        input.skipNBytesCompat(header.length)
        return header
    }

    internal fun writeMessage(output: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(payload.sumOf { it.toInt() and 0xFF }).putInt(command.inv())
            .array()
        output.write(header + payload)
        output.flush()
    }

    /** `device::cle=valeur;features=a,b,c`. */
    @JvmStatic
    fun parseFeatures(banner: String): Set<String> =
        banner.substringAfter("::", "").trimEnd('\u0000').split(';')
            .firstOrNull { it.startsWith("features=") }
            ?.removePrefix("features=")?.split(',')?.filter { it.isNotBlank() }?.toSet()
            ?: emptySet()

    private fun DataInputStream.skipNBytesCompat(count: Int) {
        var remaining = count
        while (remaining > 0) {
            val skipped = skipBytes(remaining)
            if (skipped <= 0) {
                readByte()
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}

/**
 * Port 5555, ouverte par nos soins car `Dadb.create` applique un seul délai de lecture : [handshakeTimeoutMs]
 * laisse le temps d'accepter la clé, puis [readTimeoutMs], court, détecte vite une connexion morte (veille).
 */
internal object AdbClassicConnection {
    fun open(
        host: String,
        port: Int,
        keyPair: AdbKeyPair,
        connectTimeoutMs: Int,
        handshakeTimeoutMs: Int,
        readTimeoutMs: Int,
        onSocket: (Socket) -> Unit = {},
    ): Dadb {
        val socket = Socket()
        try {
            // Enregistré avant la connexion : le fermer d'un autre fil débloque connexion et poignée de main.
            onSocket(socket)
            socket.soTimeout = handshakeTimeoutMs
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            val connection = DadbBridge.connect(socket, keyPair)
            socket.soTimeout = readTimeoutMs
            return BridgedDadb(connection, "ClassicDadb")
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }
}

/** Les commandes de haut niveau sont celles de l'interface. */
private class BridgedDadb(private val connection: DadbBridge.Connection, private val label: String) : Dadb {
    override fun open(destination: String): AdbStream = connection.open(destination)
    override fun supportsFeature(feature: String): Boolean = connection.supportsFeature(feature)
    override fun close() = connection.close()
    override fun toString() = label
}
