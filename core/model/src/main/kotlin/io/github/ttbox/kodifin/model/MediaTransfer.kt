package io.github.ttbox.kodifin.model

/**
 * Média en cours, décrit pour être relu par un autre appareil (transfert de la lecture).
 * [url] est lisible tel quel par un lecteur du réseau local ; elle peut porter l'accès au serveur
 * (jeton Jellyfin, identifiants Kodi) puisque l'appareil cible doit pouvoir la télécharger.
 */
data class TransferableMedia(
    val url: String,
    val title: String? = null,
    val mimeType: String? = null,
    val positionMs: Long = 0,
    /**
     * Variante convertie par le serveur (H.264 / AAC), pour un lecteur qui ne lit pas l'original ;
     * elle démarre déjà à [positionMs] (une conversion à la volée ne se parcourt pas toujours).
     */
    val transcodedUrl: String? = null,
    /**
     * Identifiant de l'élément sur le serveur source (Jellyfin/Emby) : un autre client du même
     * serveur le reprend directement, sans passer par [url] ([SupportsTransferIn]).
     */
    val itemId: String? = null,
)

/** L'appareil sait décrire le média en cours pour qu'un autre le reprenne. */
interface SupportsTransferOut {
    /** `null` : rien en lecture, ou média non transférable (flux protégé, entrée TV…). */
    suspend fun currentMedia(): TransferableMedia?
}

/**
 * Reprise d'un média du même serveur sur une autre de ses cibles (sessions Jellyfin/Emby, voir
 * [SupportsTargets]) : l'élément est relancé par son identifiant ([TransferableMedia.itemId]), à
 * la même position, là où un client du serveur ne sait pas lire une adresse quelconque.
 */
interface SupportsTransferIn {
    /** Lance [media] sur la cible [targetId] ; [TransferableMedia.itemId] est obligatoire. */
    suspend fun resume(media: TransferableMedia, targetId: String)
}
