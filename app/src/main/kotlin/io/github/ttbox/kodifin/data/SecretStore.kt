package io.github.ttbox.kodifin.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Isolé derrière une interface pour garder la logique testable en JVM. */
interface SecretStore {
    /** Lève une exception plutôt que de renvoyer le texte en clair. */
    fun encrypt(plain: String): String

    /**
     * Distingue un secret PERDU ([Decryption.Lost] : à purger) d'un échec du MOMENT
     * ([Decryption.Unavailable] : Keystore occupé, à conserver).
     */
    fun open(encoded: String): Decryption

    /** `null` si perdu ou indisponible. */
    fun decrypt(encoded: String): String? = (open(encoded) as? Decryption.Plain)?.value
}

sealed interface Decryption {
    /** [toString] ne le révèle pas (journaux). */
    class Plain(val value: String) : Decryption {
        override fun equals(other: Any?): Boolean = other is Plain && other.value == value
        override fun hashCode(): Int = value.hashCode()
        override fun toString(): String = "Plain(***)"
    }

    /** Clé perdue ou invalidée, chiffré abîmé : peut être purgé. */
    data object Lost : Decryption

    /** Le secret est peut-être intact : ne surtout pas l'effacer. */
    data object Unavailable : Decryption

    companion object {
        /**
         * Seules les exceptions qui prouvent que le chiffré ne sera plus jamais lisible donnent [Lost] ; tout
         * le reste est passager ([Unavailable]), pour ne jamais détruire un secret par erreur. Android signale
         * aussi une panne quelconque du Keystore par UnrecoverableKeyException, IllegalBlockSizeException ou
         * BadPaddingException : ces types ne prouvent rien.
         */
        fun ofFailure(e: Throwable): Decryption {
            val lost = generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH)
                .any { it is KeyPermanentlyInvalidatedException || it is AEADBadTagException }
            return if (lost || e is IllegalArgumentException) Lost else Unavailable
        }

        private const val MAX_CAUSE_DEPTH = 20
    }
}

/**
 * Clé AES-GCM non exportable de l'Android Keystore, disparaît avec l'application.
 * Format : Base64(IV de 12 octets ‖ texte chiffré + étiquette).
 */
class KeystoreSecretStore(private val alias: String = "kodifin_secrets") : SecretStore {
    /** `null` si elle a disparu (données effacées, restauration sur un autre téléphone). */
    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(alias, null) as? SecretKey
    }

    /**
     * Seul [encrypt] la crée : au déchiffrement, une clé absente signifie que les anciens chiffrés sont
     * perdus, et en recréer une sous le même alias masquerait cette perte.
     */
    private fun key(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    @Synchronized
    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    @Synchronized
    override fun open(encoded: String): Decryption = try {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        val key = existingKey()
        if (payload.size < IV_SIZE + TAG_BITS / 8 || key == null) {
            // Chiffré tronqué, ou clé disparue (données effacées, restauration ailleurs) : perdu.
            Decryption.Lost
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, payload, 0, IV_SIZE))
            Decryption.Plain(String(cipher.doFinal(payload, IV_SIZE, payload.size - IV_SIZE), Charsets.UTF_8))
        }
    } catch (e: GeneralSecurityException) {
        Decryption.ofFailure(e)
    } catch (e: IllegalArgumentException) {
        Decryption.ofFailure(e)
    } catch (e: java.io.IOException) {
        Decryption.ofFailure(e)
    } catch (e: ProviderException) {
        // Keystore occupé ou indisponible : passager, le secret est conservé.
        Decryption.ofFailure(e)
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
    }
}
