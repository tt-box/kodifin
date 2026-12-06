package io.github.ttbox.kodifin

object SharedLink {
    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

    /** « voir https://x.y/z. » */
    private const val TRAILING = ".,;:!?)]}>\"'»…"

    /** [launchedFromHistory] : relance depuis « Récents » avec l'intent d'origine, lien déjà proposé. */
    fun extract(action: String?, text: CharSequence?, launchedFromHistory: Boolean = false): String? {
        if (action != ACTION_SEND || launchedFromHistory || text == null) return null
        var url = URL_REGEX.find(text)?.value ?: return null
        while (url.isNotEmpty() && url.last() in TRAILING) {
            // Parenthèse fermante conservée si elle équilibre une ouvrante (liens Wikipédia).
            if (url.last() == ')' && url.count { it == '(' } >= url.count { it == ')' }) break
            url = url.dropLast(1)
        }
        return url.takeIf { it.substringAfter("://").isNotEmpty() }
    }

    /** Dupliquée pour rester testable sans Android. */
    const val ACTION_SEND = "android.intent.action.SEND"
}
