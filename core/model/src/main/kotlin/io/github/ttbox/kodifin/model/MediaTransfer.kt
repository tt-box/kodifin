package io.github.ttbox.kodifin.model

/**
 * [url] est lisible tel quel par un lecteur du réseau local ; elle peut porter l'accès au serveur
 * (jeton Jellyfin, identifiants Kodi) puisque l'appareil cible doit la télécharger.
 */
data class TransferableMedia(
    val url: String,
    val title: String? = null,
    val mimeType: String? = null,
    val positionMs: Long = 0,
    /**
     * Variante H.264 / AAC, qui démarre déjà à [positionMs] (une conversion à la volée ne se
     * parcourt pas toujours).
     */
    val transcodedUrl: String? = null,
    /** Jellyfin/Emby : un autre client du même serveur le reprend sans passer par [url]. */
    val itemId: String? = null,
)

interface SupportsTransferOut {
    /** `null` : rien en lecture, ou média non transférable (flux protégé, entrée TV…). */
    suspend fun currentMedia(): TransferableMedia?
}

/** Relance par [TransferableMedia.itemId], là où un client du serveur ne sait pas lire une adresse quelconque. */
interface SupportsTransferIn {
    /** [TransferableMedia.itemId] est obligatoire. */
    suspend fun resume(media: TransferableMedia, targetId: String)
}
