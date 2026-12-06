package io.github.ttbox.kodifin.cast

import io.github.ttbox.kodifin.model.MediaTypes

object CastMedia {
    /** `video/mp4` si l'extension est inconnue. */
    fun contentType(url: String): String = MediaTypes.forUrl(url) ?: "video/mp4"

    fun isAudio(contentType: String) = contentType.startsWith("audio/")

    fun stepVolume(current: Double, step: Double): Double = (current + step).coerceIn(0.0, 1.0)

    /** Ignore crochets IPv6, zone (`%wlan0`) et casse : retrouve la route d'un Chromecast saisi à la main. */
    fun sameHost(a: String?, b: String?): Boolean {
        fun norm(h: String?) = h?.trim()?.removePrefix("[")?.removeSuffix("]")?.substringBefore('%')?.lowercase()
        val x = norm(a)
        return !x.isNullOrEmpty() && x == norm(b)
    }

    fun clampSeek(positionMs: Long, durationMs: Long): Long =
        if (durationMs > 0) positionMs.coerceIn(0, durationMs) else positionMs.coerceAtLeast(0)
}
