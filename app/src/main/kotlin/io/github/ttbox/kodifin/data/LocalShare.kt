package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.LocalMedia
import io.github.ttbox.kodifin.model.LocalMediaServer
import io.github.ttbox.kodifin.model.MediaTypes
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.text.AppException
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

data class SharedFile(val url: String, val title: String)

interface LocalShare {
    /** [uri] : sélecteur de fichiers Android. Remplace le fichier partagé jusque-là. */
    suspend fun share(uri: String): SharedFile

    /** Retire [file] s'il est encore partagé (lecteur qui l'a refusé). */
    fun unshare(file: SharedFile)

    fun stop()

    /** Suivi par l'interface : le partage s'arrête aussi depuis la notification. */
    val sharing: StateFlow<Boolean>
}

/** Métadonnées d'un document ; `null` quand le fournisseur ne les donne pas. */
data class DocumentInfo(
    val displayName: String? = null,
    val size: Long? = null,
    val mimeType: String? = null,
    val lastPathSegment: String? = null,
)

/** Réseau du téléphone candidat au partage. */
data class LanCandidate(val local: Boolean, val vpn: Boolean, val addresses: List<InetAddress>)

/** Accès Android (documents, réseaux, service au premier plan), isolés pour tester [SharedFiles]. */
interface ShareBackend {
    /** `false` si le fournisseur ne propose pas d'accès persistant. */
    fun takePermission(uri: String): Boolean

    fun releasePermission(uri: String)

    fun describe(uri: String): DocumentInfo

    /** Flux positionné à [offset] si le document est un vrai fichier, sinon `null`. */
    fun openAt(uri: String, offset: Long): InputStream?

    fun openStream(uri: String): InputStream?

    /** Réseau actif en premier. */
    fun networks(): List<LanCandidate>

    fun startService(name: String)

    fun stopService()

    /** Garde Wi-Fi et processeur actifs écran éteint ; rendus d'eux-mêmes après [maxMs], un nouvel appel prolonge. */
    fun keepAwake(maxMs: Long)

    fun allowSleep()
}

/**
 * Téléphone gardé éveillé pendant les envois seulement, pas pendant tout le partage. Un lecteur en pause ne fait
 * plus rien lire : le maintien expire après [HOLD_MS] et reprend à la lecture suivante.
 */
internal class SendingGuard(
    private val backend: ShareBackend,
    private val clock: () -> Long,
) {
    private var sending = 0
    private var heldAt: Long? = null

    /** L'envoi dure jusqu'à la fermeture du flux rendu. */
    fun track(source: InputStream): InputStream {
        started()
        return object : FilterInputStream(source) {
            private val closed = AtomicBoolean()

            override fun read(): Int {
                renew()
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                renew()
                return super.read(b, off, len)
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    if (closed.compareAndSet(false, true)) finished()
                }
            }
        }
    }

    @Synchronized
    private fun started() {
        sending++
        renew()
    }

    @Synchronized
    private fun renew() {
        val now = clock()
        if (heldAt?.let { now - it < RENEW_MS } == true) return
        heldAt = now
        // Verrou refusé : l'envoi continue, au pire ralenti écran éteint.
        runCatching { backend.keepAwake(HOLD_MS) }
    }

    @Synchronized
    private fun finished() {
        if (--sending > 0) return
        heldAt = null
        runCatching { backend.allowSleep() }
    }

    companion object {
        /** Un lecteur qui a rempli son tampon peut ne rien demander pendant plusieurs minutes. */
        const val HOLD_MS = 10 * 60_000L
        const val RENEW_MS = 60_000L
    }
}

/**
 * Un seul fichier partagé à la fois : en publier un autre retire le précédent et rend sa
 * permission d'accès, pour que rien ne reste servi ni lisible au-delà de ce qui est en cours.
 */
class SharedFiles(
    private val backend: ShareBackend,
    private val server: LocalMediaServer = LocalMediaServer(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pickAddress: (List<LanCandidate>) -> InetAddress? = ::pickLanAddress,
) : LocalShare {
    private class Current(val uri: String, val url: String, val granted: Boolean)

    private val sending = SendingGuard(backend, clock)

    private val lock = Any()
    private var current: Current? = null

    private val _sharing = MutableStateFlow(false)
    override val sharing: StateFlow<Boolean> = _sharing.asStateFlow()

    override suspend fun share(uri: String): SharedFile {
        var published: SharedFile? = null
        try {
            return withContext(io) { publish(uri).also { published = it } }
        } catch (e: CancellationException) {
            // Publié mais jamais remis à l'appelant : personne d'autre ne le retirerait.
            published?.let(::unshare)
            throw e
        }
    }

    private suspend fun publish(uri: String): SharedFile {
        // Accès conservé tant que le partage dure, même si l'activité est recréée.
        val granted = backend.takePermission(uri)
        try {
            val info = backend.describe(uri)
            // Un fournisseur distant peut répondre longtemps après l'abandon : le partage en cours n'est pas remplacé.
            currentCoroutineContext().ensureActive()
            val name = displayName(info)
            val mime = mimeTypeOf(info.mimeType, name)
            val address = pickAddress(backend.networks()) ?: throw AppException(UiText.Res(R.string.sys_share_no_lan))
            server.start(address)
            val media = LocalMedia(name, mime, info.size ?: -1) { offset ->
                sending.track(openFrom(offset, { backend.openAt(uri, it) }, { backend.openStream(uri) }))
            }
            val url = synchronized(lock) {
                val previous = current
                // Même document repartagé : la permission (non comptée par Android) est gardée.
                val keep = granted || (previous?.uri == uri && previous.granted)
                previous?.let { retire(it, nextUri = uri) }
                server.publish(media).also {
                    current = Current(uri, it, keep)
                    _sharing.value = true
                }
            }
            backend.startService(name)
            return SharedFile(url, name.substringBeforeLast('.').ifBlank { name })
        } catch (e: Throwable) {
            // Changement d'adresse sans redémarrage possible : le fichier précédent n'est plus servi.
            synchronized(lock) { _sharing.value = server.isRunning && server.publishedCount > 0 }
            if (granted && synchronized(lock) { current?.uri != uri }) runCatching { backend.releasePermission(uri) }
            throw e
        }
    }

    override fun unshare(file: SharedFile) {
        val isCurrent = synchronized(lock) { current?.url == file.url }
        if (isCurrent) stop()
    }

    override fun stop() {
        server.stop()
        synchronized(lock) {
            current?.let { retire(it, nextUri = null) }
            _sharing.value = false
        }
        // Après l'état : un service pas encore démarré le relit pour s'arrêter de lui-même.
        backend.stopService()
    }

    private fun retire(item: Current, nextUri: String?) {
        server.unpublish(item.url)
        if (item.granted && item.uri != nextUri) runCatching { backend.releasePermission(item.uri) }
        current = null
    }
}

internal fun displayName(info: DocumentInfo): String =
    info.displayName?.takeIf { it.isNotBlank() }
        ?: info.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: "media"

/** Type générique ou mal formé du fournisseur : déduit de l'extension. [name] n'est pas une URL : `#` et `?` y sont permis. */
internal fun mimeTypeOf(provided: String?, name: String): String =
    provided?.takeIf { '/' in it && it != "application/octet-stream" }
        ?: MediaTypes.forExtension(name.substringAfterLast('.', "")) ?: "application/octet-stream"

/**
 * Jamais l'adresse du réseau mobile ni celle d'un tunnel VPN (inaccessible aux lecteurs) : un
 * VPN annonce souvent le transport Wi-Fi du réseau qu'il emprunte, d'où le critère [LanCandidate.vpn].
 */
internal fun pickLanAddress(networks: List<LanCandidate>): InetAddress? =
    networks.asSequence()
        .filter { it.local && !it.vpn }
        .flatMap { it.addresses }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }

/** [direct] : saut immédiat (vrai fichier) ; sinon lecture séquentielle jusqu'à [offset]. */
internal fun openFrom(offset: Long, direct: (Long) -> InputStream?, sequential: () -> InputStream?): InputStream {
    if (offset > 0) direct(offset)?.let { return it }
    val stream = sequential() ?: throw RemoteException(RemoteError.ItemNotFound)
    try {
        skipFully(stream, offset)
    } catch (e: Exception) {
        stream.close()
        throw e
    }
    return stream
}

/** `skip` peut ne rien sauter sans être en fin de flux : un octet est alors lu pour avancer. */
internal fun skipFully(stream: InputStream, offset: Long) {
    var remaining = offset
    while (remaining > 0) {
        val skipped = stream.skip(remaining)
        if (skipped <= 0) {
            if (stream.read() < 0) break
            remaining--
        } else {
            remaining -= skipped
        }
    }
}
