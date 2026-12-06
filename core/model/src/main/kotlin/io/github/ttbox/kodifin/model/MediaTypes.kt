package io.github.ttbox.kodifin.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Partagée par tous les protocoles pour qu'un fichier soit annoncé partout de la même façon. */
object MediaTypes {
    private val BY_EXTENSION: Map<String, String> = mapOf(
        "mp3" to "audio/mpeg",
        "aac" to "audio/aac",
        "m4a" to "audio/mp4",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/ogg",
        "wav" to "audio/wav",
        "wma" to "audio/x-ms-wma",
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "avi" to "video/x-msvideo",
        "mov" to "video/quicktime",
        "ts" to "video/mp2t",
        "ogv" to "video/ogg",
        "wmv" to "video/x-ms-wmv",
        // RFC 8216 pour HLS
        "m3u8" to "application/vnd.apple.mpegurl",
        "mpd" to "application/dash+xml",
        "ism" to "application/vnd.ms-sstr+xml",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "gif" to "image/gif",
        "webp" to "image/webp",
    )

    /** Extension sans point, casse indifférente. */
    fun forExtension(extension: String): String? = BY_EXTENSION[extension.lowercase()]

    fun forUrl(url: String): String? = extension(url)?.let(::forExtension)

    /** Requête et fragment ignorés ; l'hôte jamais : « http://nas.local/stream » n'a pas d'extension. */
    fun extension(url: String): String? {
        val path = url.trim().toHttpUrlOrNull()?.encodedPath ?: pathOf(url.trim())
        val last = path.substringAfterLast('/')
        val ext = last.substringAfterLast('.', "")
        return ext.takeIf { it.isNotEmpty() }?.lowercase()
    }

    fun isAudio(mime: String?): Boolean = mime?.startsWith("audio/") == true
    fun isVideo(mime: String?): Boolean = mime?.startsWith("video/") == true
    fun isImage(mime: String?): Boolean = mime?.startsWith("image/") == true

    /** Schéma non HTTP, chemin relatif… */
    private fun pathOf(url: String): String {
        val noSuffix = url.substringBefore('#').substringBefore('?')
        val schemeEnd = noSuffix.indexOf("://")
        if (schemeEnd < 0) return noSuffix
        val afterAuthority = noSuffix.substring(schemeEnd + 3)
        val slash = afterAuthority.indexOf('/')
        return if (slash < 0) "" else afterAuthority.substring(slash)
    }
}
