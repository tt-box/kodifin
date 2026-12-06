package io.github.ttbox.kodifin.firetv

import dadb.AdbKeyPair
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Clé privée PEM (PKCS#8) et clé publique au format texte d'ADB (`<base64> nom`). */
class AdbKeyMaterial(val privatePem: ByteArray, val publicKey: ByteArray)

/** Stockage de la paire de clés ADB ; l'application le remplace pour chiffrer la clé privée au repos. */
interface AdbKeyStorage {
    /** Les stockages de même [id] désignent la même paire : leurs accès sont sérialisés. */
    val id: String

    /**
     * Paire enregistrée, ou `null` si elle est absente ou perdue pour de bon (elle sera régénérée,
     * donc un nouvel appairage demandé). Une indisponibilité passagère doit lever une
     * [IOException] : régénérer détruirait une clé déjà autorisée par les téléviseurs.
     */
    fun read(): AdbKeyMaterial?

    /** D'un bloc : jamais de clé privée et publique dépareillées. */
    fun write(keys: AdbKeyMaterial)
}

/** Paire en clair dans [dir] (`adbkey`, `adbkey.pub`, noms de l'outil adb et de dadb). */
class FileAdbKeyStorage(private val dir: File) : AdbKeyStorage {
    private val privateFile = File(dir, PRIVATE)
    private val publicFile = File(dir, PUBLIC)

    override val id: String = dir.canonicalPath

    fun exists(): Boolean = privateFile.isFile && publicFile.isFile

    override fun read(): AdbKeyMaterial? =
        if (exists()) AdbKeyMaterial(privateFile.readBytes(), publicFile.readBytes()) else null

    /** Écrit dans des fichiers temporaires puis renomme : jamais de paire à moitié écrite. */
    override fun write(keys: AdbKeyMaterial) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Impossible de créer $dir")
        val tmpPrivate = File(dir, "$PRIVATE.tmp")
        val tmpPublic = File(dir, "$PUBLIC.tmp")
        try {
            tmpPrivate.writeBytes(keys.privatePem)
            tmpPublic.writeBytes(keys.publicKey)
            Files.move(tmpPublic.toPath(), publicFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmpPrivate.toPath(), privateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmpPrivate.delete()
            tmpPublic.delete()
        }
    }

    /** Faux si un fichier n'a pas pu être effacé ; les temporaires d'une écriture interrompue partent aussi. */
    fun delete(): Boolean = listOf(privateFile, publicFile, File(dir, "$PRIVATE.tmp"), File(dir, "$PUBLIC.tmp"))
        .map { !it.exists() || it.delete() }.all { it }

    private companion object {
        const val PRIVATE = "adbkey"
        const val PUBLIC = "adbkey.pub"
    }
}

/** Partagée par toutes les connexions Fire TV et l'appairage. */
internal object AdbKeys {
    private val locks = ConcurrentHashMap<String, Any>()

    /**
     * Charge la paire, ou la (re)génère si elle est absente ou illisible. Sérialisé par stockage :
     * deux appareils connectés en même temps ne doivent pas générer deux paires différentes.
     */
    fun material(storage: AdbKeyStorage, generator: () -> AdbKeyMaterial = ::generate): AdbKeyMaterial =
        synchronized(locks.computeIfAbsent(storage.id) { Any() }) {
            storage.read()?.takeIf(::isValid) ?: generator().also(storage::write)
        }

    fun load(storage: AdbKeyStorage): AdbKeyPair = material(storage).toKeyPair()

    /** Comme `AdbKeyPair.read` de dadb, qui envoie le contenu du fichier public terminé par un NUL. */
    fun AdbKeyMaterial.toKeyPair(): AdbKeyPair =
        AdbKeyPair(AdbIdentity.readPrivateKey(privatePem.toString(Charsets.US_ASCII)), publicKey + 0.toByte())

    private fun isValid(keys: AdbKeyMaterial): Boolean = keys.publicKey.isNotEmpty() &&
        runCatching { AdbIdentity.readPrivateKey(keys.privatePem.toString(Charsets.US_ASCII)) }.isSuccess

    /** Même format que `AdbKeyPair.generate` de dadb, mais en mémoire : la clé privée n'est jamais écrite en clair. */
    fun generate(): AdbKeyMaterial {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.genKeyPair()
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded)
        val pem = "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----"
        val adbPublic = Base64.getEncoder().encodeToString(adbPublicKey(pair.public as RSAPublicKey)) + " unknown@unknown"
        return AdbKeyMaterial(pem.toByteArray(Charsets.US_ASCII), adbPublic.toByteArray(Charsets.US_ASCII))
    }

    /**
     * Structure `RSAPublicKey` d'AOSP (`libcrypto_utils/android_pubkey.c`), entiers 32 bits
     * petit-boutistes : nombre de mots, -1/n mod 2^32, module, R² mod n (R = 2^2048), exposant.
     */
    internal fun adbPublicKey(key: RSAPublicKey): ByteArray {
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n = key.modulus
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
        val rr = BigInteger.ONE.shiftLeft(KEY_BITS).modPow(BigInteger.valueOf(2), n)
        val buffer = ByteBuffer.allocate(4 * (3 + 2 * KEY_WORDS)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(KEY_WORDS).putInt(n0inv.toInt())
        for (value in listOf(n, rr)) {
            for (i in 0 until KEY_WORDS) buffer.putInt(value.shiftRight(32 * i).mod(r32).toInt())
        }
        buffer.putInt(key.publicExponent.toInt())
        return buffer.array()
    }

    private const val KEY_BITS = 2048
    private const val KEY_WORDS = KEY_BITS / 32
}
