package io.github.ttbox.kodifin.text

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Produit hors de Compose : la langue n'est choisie qu'à l'affichage, les tests comparent des valeurs
 * sans contexte Android. Les arguments [UiText] sont résolus avant d'être insérés.
 */
sealed interface UiText {
    data class Res(@param:StringRes val id: Int, val args: List<Any> = emptyList()) : UiText {
        constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())
    }

    /** [count] choisit la forme, [args] remplit le format (par défaut le nombre). */
    data class Plural(@param:PluralsRes val id: Int, val count: Int, val args: List<Any> = listOf(count)) : UiText

    /** Nom d'appareil, titre, message du serveur. Jamais pour un libellé de l'application. */
    data class Raw(val value: String) : UiText
}

interface TextResources {
    fun string(@StringRes id: Int, args: Array<Any>): String
    fun plural(@PluralsRes id: Int, count: Int, args: Array<Any>): String
}

fun UiText.resolve(res: TextResources): String = when (this) {
    is UiText.Raw -> value
    is UiText.Res -> res.string(id, resolveArgs(args, res))
    is UiText.Plural -> res.plural(id, count, resolveArgs(args, res))
}

private fun resolveArgs(args: List<Any>, res: TextResources): Array<Any> =
    args.map { if (it is UiText) it.resolve(res) else it }.toTypedArray()
