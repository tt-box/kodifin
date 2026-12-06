package io.github.ttbox.kodifin.cast

/**
 * Le récepteur par défaut n'offre aucune commande pour plafonner le débit : la valeur part en
 * `customData.maxBitrate` (bit/s), exploitable par un récepteur personnalisé et ignorée sans
 * erreur par le récepteur par défaut.
 */
enum class CastMaxBitrate(val label: String, val bitsPerSecond: Long?) {
    AUTO("Automatique", null),
    P1080("1080p (≈ 8 Mb/s)", 8_000_000),
    P720("720p (≈ 4 Mb/s)", 4_000_000),
    P480("480p (≈ 1,5 Mb/s)", 1_500_000),
}

/** Facteur d'échelle du TextTrackStyle Cast. */
enum class SubtitleSize(val label: String, val fontScale: Float) {
    SMALL("Petite", 0.75f),
    NORMAL("Normale", 1.0f),
    LARGE("Grande", 1.25f),
    HUGE("Très grande", 1.5f),
}

enum class SubtitleColor(val label: String, val argb: Int) {
    WHITE("Blanc", 0xFFFFFFFF.toInt()),
    YELLOW("Jaune", 0xFFFFFF00.toInt()),
    CYAN("Cyan", 0xFF00FFFF.toInt()),
    GREEN("Vert", 0xFF00FF00.toInt()),
}

/** Sans fond, un contour garde le texte lisible. */
enum class SubtitleBackground(val label: String, val argb: Int) {
    NONE("Aucun", 0x00000000),
    TRANSLUCENT("Semi-transparent", 0x80000000.toInt()),
    OPAQUE("Noir opaque", 0xFF000000.toInt()),
}

data class CastSubtitleStyle(
    val size: SubtitleSize = SubtitleSize.NORMAL,
    val textColor: SubtitleColor = SubtitleColor.WHITE,
    val background: SubtitleBackground = SubtitleBackground.TRANSLUCENT,
) {
    val outlined: Boolean get() = background == SubtitleBackground.NONE
}

/**
 * [autoDisconnect] : fermer la session quand l'utilisateur quitte la télécommande (pas lors
 * d'une reconnexion) ; sinon la lecture continue.
 */
data class CastSettings(
    val maxBitrate: CastMaxBitrate = CastMaxBitrate.AUTO,
    val subtitles: CastSubtitleStyle = CastSubtitleStyle(),
    val autoDisconnect: Boolean = true,
)

data class CastLoadOptions(
    /** Bit/s, `null` = automatique. */
    val maxBitrate: Long? = null,
    val subtitles: CastSubtitleStyle = CastSubtitleStyle(),
) {
    companion object {
        fun from(settings: CastSettings) = CastLoadOptions(settings.maxBitrate.bitsPerSecond, settings.subtitles)
    }
}
