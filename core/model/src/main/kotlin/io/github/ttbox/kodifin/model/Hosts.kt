package io.github.ttbox.kodifin.model

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Casse, crochets, forme IPv6 compressée ; `null` si invalide. */
fun canonicalHost(host: String): String? = runCatching {
    HttpUrl.Builder().scheme("http").host(host.trim().removeSurrounding("[", "]")).build().host
}.getOrNull()

fun isHttpUrlOnHost(url: String, host: String): Boolean {
    val urlHost = url.toHttpUrlOrNull()?.host ?: return false
    return urlHost == canonicalHost(host)
}
