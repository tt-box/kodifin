package io.github.ttbox.kodifin.text

import android.content.Context
import android.content.res.Resources

class AndroidTextResources(private val resources: Resources) : TextResources {
    override fun string(id: Int, args: Array<Any>): String =
        if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)

    override fun plural(id: Int, count: Int, args: Array<Any>): String =
        resources.getQuantityString(id, count, *args)
}

/** En Compose, `LocalResources.current` est à capturer avant un rappel `onClick` ou une coroutine. */
fun UiText.resolve(resources: Resources): String = resolve(AndroidTextResources(resources))

/** Hors Compose (notification, partage…). */
fun UiText.resolve(context: Context): String = resolve(context.resources)
