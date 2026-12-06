package io.github.ttbox.kodifin.kodi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Paquets du Kodi Event Server (UDP, port 9777), d'après le wiki Kodi « EventServer » et `xbmcclient.h`.
 * 
 * En-tête de 32 octets, gros-boutiste : signature `XBMC`, version 2.0 (2 × 1 octet), type (2), séquence 1..N (4),
 * N (4), taille de la charge utile (2), UID client (4), 10 octets réservés. Au-delà de [MAX_PACKET_SIZE],
 * la charge utile est découpée en paquets numérotés.
 */
object KodiEventPacket {
    const val HEADER_SIZE = 32
    const val MAX_PACKET_SIZE = 1024
    const val MAX_PAYLOAD_SIZE = MAX_PACKET_SIZE - HEADER_SIZE
    const val MAJOR_VERSION: Byte = 2
    const val MINOR_VERSION: Byte = 0
    private val SIGNATURE = byteArrayOf('X'.code.toByte(), 'B'.code.toByte(), 'M'.code.toByte(), 'C'.code.toByte())

    /** Valeurs de `xbmcclient.h`. */
    enum class Type(val code: Int) {
        HELO(0x01),
        BYE(0x02),
        BUTTON(0x03),
        PING(0x05),
    }

    object ButtonFlags {
        const val USE_NAME = 0x01
        const val DOWN = 0x02
        const val UP = 0x04
        const val QUEUE = 0x10
        const val NO_REPEAT = 0x20

        /** Sans répétition automatique : pas de relâchement à envoyer. */
        const val TAP = DOWN or NO_REPEAT or QUEUE
    }

    /** Rien n'est envoyé au-delà du nom. */
    const val ICON_NONE: Byte = 0x00

    /** Un message sans charge utile donne un paquet unique. */
    fun encode(type: Type, uid: Int, payload: ByteArray = ByteArray(0)): List<ByteArray> {
        val chunks = if (payload.isEmpty()) {
            listOf(payload)
        } else {
            (payload.indices step MAX_PAYLOAD_SIZE).map { payload.copyOfRange(it, minOf(it + MAX_PAYLOAD_SIZE, payload.size)) }
        }
        return chunks.mapIndexed { index, chunk ->
            ByteBuffer.allocate(HEADER_SIZE + chunk.size).apply {
                put(SIGNATURE)
                put(MAJOR_VERSION)
                put(MINOR_VERSION)
                putShort(type.code.toShort())
                putInt(index + 1)
                putInt(chunks.size)
                putShort(chunk.size.toShort())
                putInt(uid)
                put(ByteArray(10))
                put(chunk)
            }.array()
        }
    }

    /** Sans icône ; port et champs réservés à zéro. */
    fun helo(uid: Int, deviceName: String): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeString(deviceName.take(MAX_NAME_LENGTH))
            write(ICON_NONE.toInt())
            write(ByteArray(2)) // port (inutilisé)
            write(ByteArray(4)) // réservé 1
            write(ByteArray(4)) // réservé 2
        }.toByteArray()
        return encode(Type.HELO, uid, payload).single()
    }

    fun bye(uid: Int): ByteArray = encode(Type.BYE, uid).single()

    fun ping(uid: Int): ByteArray = encode(Type.PING, uid).single()

    /** [map] : `KB` clavier, `R1` télécommande… ; code et intensité nuls, [ButtonFlags.USE_NAME] ajouté. */
    fun buttonByName(uid: Int, map: String, name: String, flags: Int = ButtonFlags.TAP): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeShort(0) // code
            writeShort(flags or ButtonFlags.USE_NAME)
            writeShort(0) // intensité
            writeString(map)
            writeString(name)
        }.toByteArray()
        return encode(Type.BUTTON, uid, payload).single()
    }

    private fun ByteArrayOutputStream.writeShort(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    /** Terminée par un octet nul. */
    private fun ByteArrayOutputStream.writeString(value: String) {
        write(value.replace("\u0000", "").toByteArray(Charsets.UTF_8))
        write(0)
    }

    private const val MAX_NAME_LENGTH = 128
}
