package io.github.ttbox.kodifin.controller

import io.github.ttbox.kodifin.data.FakeSecretStore
import io.github.ttbox.kodifin.firetv.AdbIdentity
import io.github.ttbox.kodifin.firetv.AdbKeyMaterial
import io.github.ttbox.kodifin.firetv.FileAdbKeyStorage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class EncryptedAdbKeyStorageTest {
    private val dir: File = Files.createTempDirectory("adbkeys").toFile()
    private val secrets = FakeSecretStore()
    private val storage = EncryptedAdbKeyStorage(dir, secrets)
    private val sealed = File(dir, "adbkey.enc")
    private val legacyPrivate = File(dir, "adbkey")
    private val legacyPublic = File(dir, "adbkey.pub")
    private val keys = AdbKeyMaterial("-----BEGIN PRIVATE KEY-----\nsecret\n-----END PRIVATE KEY-----".toByteArray(), "QUFB unknown@unknown".toByteArray())

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun writeLegacy() {
        legacyPrivate.writeBytes(keys.privatePem)
        legacyPublic.writeBytes(keys.publicKey)
    }

    private fun assertSameKeys(actual: AdbKeyMaterial?) {
        assertArrayEquals(keys.privatePem, actual!!.privatePem)
        assertArrayEquals(keys.publicKey, actual.publicKey)
    }

    @Test
    fun `the private key is never written in clear`() {
        storage.write(keys)
        assertFalse(sealed.readText().contains("secret"))
        assertFalse(legacyPrivate.exists())
        assertSameKeys(storage.read())
    }

    @Test
    fun `a plaintext pair is encrypted then deleted on first read`() {
        writeLegacy()
        assertSameKeys(storage.read())
        assertTrue(sealed.isFile)
        assertFalse(legacyPrivate.exists())
        assertFalse(legacyPublic.exists())
        assertSameKeys(storage.read())
    }

    @Test
    fun `the plaintext pair is kept and still used when encryption fails`() {
        writeLegacy()
        secrets.failEncrypt = true
        assertSameKeys(storage.read())
        assertTrue(legacyPrivate.exists())
        assertFalse(sealed.exists())
        secrets.failEncrypt = false
        assertSameKeys(storage.read())
        assertFalse(legacyPrivate.exists())
    }

    @Test
    fun `a plaintext pair left by an interrupted migration is deleted`() {
        storage.write(keys)
        writeLegacy()
        assertSameKeys(storage.read())
        assertFalse(legacyPrivate.exists())
    }

    @Test
    fun `a pair lost with the keystore reads as absent`() {
        sealed.writeText("chiffré d'une clé effacée")
        assertNull(storage.read())
    }

    @Test
    fun `a temporarily unavailable keystore fails without losing the pair`() {
        storage.write(keys)
        secrets.unavailable = true
        try {
            storage.read()
            fail("l'indisponibilité devait remonter")
        } catch (_: IOException) {
        }
        secrets.unavailable = false
        assertSameKeys(storage.read())
    }

    @Test
    fun `shares its lock with the plaintext storage of the same directory`() {
        assertEquals(FileAdbKeyStorage(dir).id, storage.id)
    }

    @Test
    fun `identity is generated encrypted, reused, and regenerated when the keystore was wiped`() {
        val first = AdbIdentity.load(storage).adbPublicKey
        assertFalse(legacyPrivate.exists())
        assertEquals(first, AdbIdentity.load(EncryptedAdbKeyStorage(dir, secrets)).adbPublicKey)
        sealed.writeText("chiffré d'une clé effacée")
        assertNotEquals(first, AdbIdentity.load(storage).adbPublicKey)
        assertTrue(sealed.isFile)
    }
}
