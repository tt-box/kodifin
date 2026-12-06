package io.github.ttbox.kodifin.upnp

import org.junit.Assert.assertTrue

internal suspend inline fun <reified T : Throwable> expectFailure(block: suspend () -> Unit): T {
    val error = try {
        block()
        null
    } catch (t: Throwable) {
        t
    }
    assertTrue("${T::class.simpleName} attendue, obtenu : $error", error is T)
    return error as T
}
