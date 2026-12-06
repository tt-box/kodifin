package io.github.ttbox.kodifin.controller

import io.github.ttbox.kodifin.data.Decryption
import io.github.ttbox.kodifin.data.SecretStore
import io.github.ttbox.kodifin.firetv.AdbKeyMaterial
import io.github.ttbox.kodifin.firetv.AdbKeyStorage
import io.github.ttbox.kodifin.firetv.FileAdbKeyStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Une paire en clair héritée (`adbkey`, `adbkey.pub`) est chiffrée à la première lecture, puis effacée. */
class EncryptedAdbKeyStorage(private val dir: File, private val secrets: SecretStore) : AdbKeyStorage {
    private val sealed = File(dir, SEALED)
    private val legacy = FileAdbKeyStorage(dir)

    override val id: String = legacy.id

    override fun read(): AdbKeyMaterial? {
        if (sealed.isFile) {
            open(sealed.readText())?.let { keys ->
                // Effacement interrompu lors d'une migration précédente.
                if (legacy.exists()) legacy.delete()
                return keys
            }
        }
        val plain = legacy.read() ?: return null
        try {
            write(plain)
        } catch (_: Exception) {
            // Keystore indisponible : la paire en clair reste utilisable et sera migrée plus tard.
        }
        return plain
    }

    override fun write(keys: AdbKeyMaterial) {
        val payload = keys.privatePem.toString(Charsets.US_ASCII) + SEPARATOR + keys.publicKey.toString(Charsets.US_ASCII)
        val encoded = secrets.encrypt(payload)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Impossible de créer $dir")
        val tmp = File(dir, "$SEALED.tmp")
        try {
            tmp.writeText(encoded)
            Files.move(tmp.toPath(), sealed.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        // Un échec ici n'invalide pas le chiffré : l'effacement sera retenté à la lecture suivante.
        if (legacy.exists()) legacy.delete()
    }

    /** `null` si la paire est perdue (Keystore effacé, chiffré abîmé) : elle sera régénérée. */
    private fun open(encoded: String): AdbKeyMaterial? = when (val result = secrets.open(encoded)) {
        is Decryption.Plain -> result.value.split(SEPARATOR).takeIf { it.size == 2 && it.none(String::isEmpty) }
            ?.let { (pem, adbPublic) -> AdbKeyMaterial(pem.toByteArray(Charsets.US_ASCII), adbPublic.toByteArray(Charsets.US_ASCII)) }
        Decryption.Lost -> null
        // Passager : surtout ne pas régénérer une clé déjà autorisée par les téléviseurs.
        Decryption.Unavailable -> throw IOException("Keystore indisponible")
    }

    private companion object {
        const val SEALED = "adbkey.enc"
        const val SEPARATOR = "\u0000"
    }
}
