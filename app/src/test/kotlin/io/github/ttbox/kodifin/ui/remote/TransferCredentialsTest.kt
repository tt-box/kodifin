package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.TransferableMedia
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class TransferCredentialsTest {
    @Test
    fun `une adresse Kodi avec identifiants est signalee`() {
        assertTrue(TransferableMedia("http://kodi:secret@bragi:8080/vfs/film.mkv").carriesCredentials())
    }

    @Test
    fun `la variante convertie est aussi examinee`() {
        val media = TransferableMedia("http://bragi:8080/a.mkv", transcodedUrl = "http://kodi:pw@bragi:8080/b.mp4")
        assertTrue(media.carriesCredentials())
    }

    @Test
    fun `un jeton en parametre de requete est signale quelle que soit la casse`() {
        assertTrue(TransferableMedia("http://bragi:8096/Videos/1/stream?api_key=x").carriesCredentials())
        assertTrue(TransferableMedia("http://bragi:8096/Videos/1/stream?Static=true&ApiKey=x").carriesCredentials())
        assertTrue(TransferableMedia("http://pms:32400/library/parts/1/file.mkv?x-plex-token=t").carriesCredentials())
        assertTrue(TransferableMedia("http://pms:32400/a.mkv?X-Plex-Token=t&download=1").carriesCredentials())
        assertTrue(TransferableMedia("http://pms:32400/a.mkv?X%2DPlex%2DToken=t").carriesCredentials())
    }

    @Test
    fun `une adresse non analysable est examinee telle quelle`() {
        assertTrue(TransferableMedia("http://bragi:8096/mon film.mkv?api_key=x").carriesCredentials())
        assertTrue(TransferableMedia("http://kodi:pw@bragi:8080/mon film.mkv").carriesCredentials())
        assertFalse(TransferableMedia("http://bragi:8096/mon film.mkv").carriesCredentials())
    }

    @Test
    fun `les identifiants d'un partage reseau servi par Kodi sont signales`() {
        assertTrue(TransferableMedia("http://bragi:8080/vfs/smb%3a%2f%2fuser%3apass%40nas%2ffilm.mkv").carriesCredentials())
        assertTrue(TransferableMedia("http://bragi:8080/vfs/zip%3a%2f%2fsmb%253a%252f%252fuser%253apass%2540nas%252fa.zip%2ffilm.mkv").carriesCredentials())
        assertFalse(TransferableMedia("http://bragi:8080/vfs/smb%3a%2f%2fnas%2fmoi%40ici%2f100%25.mkv").carriesCredentials())
    }

    @Test
    fun `une adresse sans secret ou invalide ne l'est pas`() {
        assertFalse(TransferableMedia("http://bragi:8096/Videos/1/stream?static=true&mykey=x").carriesCredentials())
        assertFalse(TransferableMedia("http://bragi:8096/Videos/api_key/stream").carriesCredentials())
        assertFalse(TransferableMedia("pas une url ::").carriesCredentials())
    }

    @Test
    fun `seul un lecteur trouve sur le reseau demande une confirmation pour un media porteur d'un secret`() {
        val saved = TransferTarget(Device("tv", "TV", DeviceKind.KODI, "10.0.0.2"))
        val found = TransferTarget(Device("cc", "Inconnu", DeviceKind.CHROMECAST, "10.0.0.80"))
        val secret = TransferableMedia("http://bragi:8096/a.mkv?api_key=x")
        val state = TransferState(open = true, media = secret, targets = listOf(saved), discovered = listOf(found))
        assertTrue(state.needsCredentialsConfirmation("cc"))
        assertFalse(state.needsCredentialsConfirmation("tv"))
        assertFalse(state.needsCredentialsConfirmation(null))
        assertFalse(state.copy(media = TransferableMedia("http://bragi:8096/a.mkv")).needsCredentialsConfirmation("cc"))
        assertFalse(TransferState(discovered = listOf(found)).needsCredentialsConfirmation("cc"))
    }
}
