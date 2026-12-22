package io.github.ttbox.kodifin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.IllegalBlockSizeException

class DecryptionTest {

    @Test
    fun `only failures proving the secret is gone for good are classified as lost`() {
        assertEquals(Decryption.Lost, Decryption.ofFailure(AEADBadTagException("étiquette")))
        assertEquals(Decryption.Lost, Decryption.ofFailure(ProviderException(AEADBadTagException("étiquette"))))
        assertEquals(Decryption.Lost, Decryption.ofFailure(IllegalArgumentException("base64")))
    }

    @Test
    fun `transient keystore failures keep the secret`() {
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(ProviderException("Keystore occupé")))
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(IOException("chargement")))
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(KeyStoreException("binder")))
    }

    @Test
    fun `generic keystore errors reported as key or block failures keep the secret`() {
        val systemError = KeyStoreException("erreur système")
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(UnrecoverableKeyException("clé").initCause(systemError)))
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(IllegalBlockSizeException().initCause(systemError)))
        assertEquals(Decryption.Unavailable, Decryption.ofFailure(BadPaddingException().initCause(systemError)))
    }

    @Test
    fun `plain result hides its value and decrypt maps failures to null`() {
        assertEquals("Plain(***)", Decryption.Plain("secret").toString())
        assertEquals(Decryption.Plain("a"), Decryption.Plain("a"))
        assertEquals(Decryption.Plain("a").hashCode(), Decryption.Plain("a").hashCode())
        assertFalse(Decryption.Plain("a") == Decryption.Plain("b"))
        val secrets = FakeSecretStore()
        assertEquals("pw", secrets.decrypt(secrets.encrypt("pw")))
        assertEquals(null, secrets.decrypt("illisible"))
        secrets.unavailable = true
        assertEquals(null, secrets.decrypt(secrets.encrypt("pw")))
    }
}
