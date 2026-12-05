package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.RemoteKey
import java.text.Normalizer
import java.util.Locale

/**
 * Analyse des commandes vocales en français, sans réseau ni apprentissage : la phrase est
 * normalisée (minuscules, sans accents ni ponctuation), débarrassée des formules de politesse,
 * puis confrontée à une table de phrases et à quelques motifs (volume, saut, recherche, lecture).
 */
object VoiceCommandParser {

    fun parse(raw: String): VoiceCommand {
        val words = Words.of(raw).withoutPoliteness()
        if (words.isEmpty()) return VoiceCommand.Unknown(raw.trim())
        return phrase(words)
            ?: absoluteVolume(words)
            ?: seek(words)
            ?: search(words)
            ?: play(words)
            ?: VoiceCommand.Unknown(raw.trim())
    }

    // --- Table de phrases (touches, transport, pistes) ------------------------------------------

    private fun phrase(words: Words): VoiceCommand? {
        PHRASES[words.text]?.let { return it }
        // « bas trois fois », « suivant 2 fois » : répétition d'une touche.
        if (words.size >= 3 && words.norm.last() == "fois") {
            for (split in 1..words.size - 2) {
                val base = PHRASES[words.norm.subList(0, split).joinToString(" ")] as? VoiceCommand.Key ?: continue
                val times = parseNumber(words.norm.subList(split, words.size - 1)) ?: continue
                return base.copy(times = times.coerceIn(1, MAX_REPEAT))
            }
        }
        return null
    }

    // --- « volume à 30 », « mets le son à vingt-cinq pour cent » ---------------------------------

    private fun absoluteVolume(words: Words): VoiceCommand? {
        var rest = words.norm
            .dropWhile { it in VOLUME_VERBS }
            .dropWhile { it == "le" || it == "la" }
        if (rest.firstOrNull() != "volume" && rest.firstOrNull() != "son") return null
        rest = rest.drop(1).dropWhile { it in VOLUME_LINKS }
        if (rest.takeLast(2) == listOf("pour", "cent")) rest = rest.dropLast(2)
        if (rest.lastOrNull() == "pourcent" || rest.lastOrNull() == "%") rest = rest.dropLast(1)
        val value = parseNumber(rest) ?: return null
        return VoiceCommand.SetVolume(value.coerceIn(0, 100))
    }

    // --- « avance de 30 secondes », « recule d'une minute » --------------------------------------

    private fun seek(words: Words): VoiceCommand? {
        val n = words.norm
        val dir = when (n.first()) {
            in SEEK_FORWARD -> 1
            in SEEK_BACKWARD -> -1
            else -> return null
        }
        val unitIndex = n.indexOfLast { it in SECOND_WORDS || it in MINUTE_WORDS }
        if (unitIndex < 1) return null
        val numberWords = n.subList(1, unitIndex).filterNot { it in SEEK_FILLERS }
        val amount = (if (numberWords.isEmpty()) 1 else parseNumber(numberWords)) ?: return null
        val unitMs = if (n[unitIndex] in MINUTE_WORDS) 60_000L else 1_000L
        return VoiceCommand.Seek(dir * amount.coerceIn(1, MAX_SEEK_UNITS) * unitMs)
    }

    // --- « cherche Inception » -------------------------------------------------------------------

    private fun search(words: Words): VoiceCommand? {
        if (words.norm.first() !in SEARCH_VERBS || words.size < 2) return null
        val query = words.originalFrom(1).withoutLeadingFillers()
        return query.takeIf { it.isNotBlank() }?.let { VoiceCommand.Search(it) }
    }

    // --- « lance Inception », « mets la série Dark » ---------------------------------------------

    private fun play(words: Words): VoiceCommand? {
        if (words.norm.first() !in PLAY_VERBS || words.size < 2) return null
        val query = words.originalFrom(1).withoutLeadingFillers()
        return query.takeIf { it.isNotBlank() }?.let { VoiceCommand.Play(it) }
    }

    // --- Nombres ---------------------------------------------------------------------------------

    /**
     * Nombre écrit en chiffres (« 30 », « 30% ») ou en lettres (« vingt-cinq », « soixante et
     * onze », « quatre-vingt-dix »), jusqu'à cent. Renvoie null si un mot n'est pas un nombre.
     */
    fun parseNumber(tokens: List<String>): Int? {
        val words = tokens.filterNot { it == "et" }
        if (words.isEmpty()) return null
        if (words.size == 1) words[0].trimEnd('%').toIntOrNull()?.let { return it }
        var total = 0
        for (w in words) {
            val v = NUMBERS[w] ?: return null
            total = when {
                v == 100 -> (if (total == 0) 1 else total) * 100
                v == 20 && total == 4 -> 80
                else -> total + v
            }
        }
        return total
    }

    private const val MAX_REPEAT = 10
    private const val MAX_SEEK_UNITS = 600

    private val VOLUME_VERBS = setOf("mets", "met", "mettre", "regle", "regler", "fixe", "passe")
    private val VOLUME_LINKS = setOf("a", "au", "sur", "de")
    private val SEEK_FORWARD = setOf("avance", "avancer", "saute", "sauter")
    private val SEEK_BACKWARD = setOf("recule", "reculer", "rembobine", "retour", "reviens", "revenir")
    private val SEEK_FILLERS = setOf("de", "d", "arriere", "en", "rapide", "encore")
    private val SECOND_WORDS = setOf("seconde", "secondes", "sec", "s")
    private val MINUTE_WORDS = setOf("minute", "minutes", "min", "mn")
    private val SEARCH_VERBS = setOf("cherche", "chercher", "recherche", "rechercher", "trouve", "trouver")
    private val PLAY_VERBS = setOf("lance", "lancer", "joue", "jouer", "mets", "met", "mettre", "regarde", "regarder", "ecoute", "ecouter", "lis", "lire")

    private val NUMBERS = mapOf(
        "zero" to 0, "un" to 1, "une" to 1, "deux" to 2, "trois" to 3, "quatre" to 4, "cinq" to 5,
        "six" to 6, "sept" to 7, "huit" to 8, "neuf" to 9, "dix" to 10, "onze" to 11, "douze" to 12,
        "treize" to 13, "quatorze" to 14, "quinze" to 15, "seize" to 16, "vingt" to 20, "vingts" to 20,
        "trente" to 30, "quarante" to 40, "cinquante" to 50, "soixante" to 60, "cent" to 100,
    )

    private fun keys(key: RemoteKey, vararg phrases: String) = phrases.map { it to VoiceCommand.Key(key) }
    private fun cmd(command: VoiceCommand, vararg phrases: String) = phrases.map { it to command }

    /** Phrases normalisées (sans accents) vers leur commande. */
    private val PHRASES: Map<String, VoiceCommand> = (
        keys(RemoteKey.VOLUME_UP, "monte le son", "monte le volume", "augmente le son", "augmente le volume", "plus fort", "volume plus", "son plus fort", "plus de son") +
            keys(RemoteKey.VOLUME_DOWN, "baisse le son", "baisse le volume", "diminue le son", "diminue le volume", "moins fort", "volume moins", "son moins fort", "baisse", "moins de son") +
            keys(RemoteKey.MUTE, "muet", "mode muet", "coupe le son", "silence", "chut", "remets le son", "reactive le son", "active le son", "desactive le son", "mute", "sourdine") +
            cmd(VoiceCommand.Pause, "pause", "mets en pause", "met en pause", "mets pause", "fais pause", "fais une pause", "pause la lecture", "mettre en pause") +
            cmd(VoiceCommand.Resume, "lecture", "reprends", "reprendre", "reprends la lecture", "reprise", "continue", "continuer", "play", "lis", "joue", "relance", "relance la lecture", "lance la lecture") +
            keys(RemoteKey.STOP, "stop", "arrete", "arreter", "arrete la lecture", "stoppe", "stopper", "arrete tout") +
            keys(RemoteKey.NEXT, "suivant", "suivante", "piste suivante", "episode suivant", "chanson suivante", "morceau suivant", "titre suivant", "video suivante", "next", "passe au suivant") +
            keys(RemoteKey.PREVIOUS, "precedent", "precedente", "piste precedente", "episode precedent", "chanson precedente", "morceau precedent", "titre precedent", "video precedente") +
            keys(RemoteKey.FAST_FORWARD, "avance rapide", "avance") +
            keys(RemoteKey.REWIND, "retour rapide", "rembobine", "recule") +
            keys(RemoteKey.UP, "haut", "en haut", "monte", "vers le haut") +
            keys(RemoteKey.DOWN, "bas", "en bas", "descends", "descend", "vers le bas") +
            keys(RemoteKey.LEFT, "gauche", "a gauche", "vers la gauche") +
            keys(RemoteKey.RIGHT, "droite", "a droite", "vers la droite") +
            keys(RemoteKey.SELECT, "ok", "okay", "valide", "valider", "entree", "selectionne", "selectionner", "choisis", "confirme", "clique") +
            keys(RemoteKey.BACK, "retour", "reviens", "en arriere", "arriere", "retour en arriere") +
            keys(RemoteKey.HOME, "accueil", "menu principal", "maison", "home", "ecran d accueil") +
            keys(RemoteKey.MENU, "menu", "menu contextuel", "options") +
            keys(RemoteKey.INFO, "info", "infos", "information", "informations") +
            cmd(VoiceCommand.NextSubtitle, "sous titres suivants", "sous titre suivant", "change les sous titres", "change de sous titres", "change de sous titre", "changer de sous titres", "autres sous titres") +
            cmd(VoiceCommand.NextAudio, "langue suivante", "change de langue", "change la langue", "piste audio suivante", "audio suivant", "change l audio", "change de piste audio", "autre langue") +
            cmd(VoiceCommand.NextChapter, "chapitre suivant") +
            cmd(VoiceCommand.PreviousChapter, "chapitre precedent")
        ).toMap()
}

/**
 * Mots d'une phrase : forme d'origine (pour les titres envoyés au serveur) et forme normalisée
 * (pour l'analyse), alignées mot à mot.
 */
internal class Words private constructor(val original: List<String>, val norm: List<String>) {
    val size get() = norm.size
    val text: String get() = norm.joinToString(" ")
    fun isEmpty() = norm.isEmpty()

    /** Mots d'origine à partir du mot [index]. */
    fun originalFrom(index: Int): List<String> = original.drop(index)

    private fun dropFirst(n: Int) = Words(original.drop(n), norm.drop(n))
    private fun dropLast(n: Int) = Words(original.dropLast(n), norm.dropLast(n))

    /** Retire « s'il te plaît », « peux-tu », « je veux »… (seulement s'il reste une commande). */
    fun withoutPoliteness(): Words {
        var w = this
        var changed = true
        while (changed && w.size > 1) {
            changed = false
            PREFIXES.firstOrNull { p -> w.size > p.size && w.norm.subList(0, p.size) == p }?.let { w = w.dropFirst(it.size); changed = true }
            SUFFIXES.firstOrNull { s -> w.size > s.size && w.norm.takeLast(s.size) == s }?.let { w = w.dropLast(it.size); changed = true }
        }
        return w
    }

    companion object {
        /** Découpe sur tout ce qui n'est ni lettre ni chiffre (apostrophes, tirets, ponctuation). */
        fun of(raw: String): Words {
            val pairs = raw.split(SEPARATORS)
                .map { it to normalizeVoice(it) }
                .filter { it.second.isNotEmpty() }
            return Words(pairs.map { it.first }, pairs.map { it.second })
        }

        private val SEPARATORS = Regex("[^\\p{L}\\p{N}%]+")

        private val PREFIXES = listOf(
            "est ce que tu peux", "est ce que vous pouvez", "pourrais tu", "pourriez vous", "peux tu", "pouvez vous",
            "tu peux", "je voudrais", "je veux", "j aimerais", "kodifin", "s il te plait", "s il vous plait",
        ).map { it.split(' ') }
        private val SUFFIXES = listOf("s il te plait", "s il vous plait", "merci", "stp", "svp").map { it.split(' ') }
    }
}

/**
 * Retire en tête « moi », un article puis une catégorie (« la série », « le film ») et recolle
 * le texte d'origine. Un seul article est retiré : « le film Le Seigneur des anneaux » garde
 * l'article du titre. Le dernier mot n'est jamais retiré.
 */
internal fun List<String>.withoutLeadingFillers(): String {
    var rest = this
    for (group in LEADING_GROUPS) {
        if (rest.size > 1 && normalizeVoice(rest[0]) in group) rest = rest.drop(1)
    }
    return rest.joinToString(" ").trim()
}

private val LEADING_GROUPS = listOf(
    setOf("moi"),
    setOf("le", "la", "les", "l", "un", "une", "des", "du", "de"),
    setOf("film", "serie", "episode", "album", "chanson", "musique", "morceau", "video"),
)

/** Minuscules, sans accents ni ponctuation, espaces simples (« Œuvre » donne « oeuvre »). */
fun normalizeVoice(text: String): String =
    Normalizer.normalize(text.lowercase(Locale.ROOT).replace("œ", "oe").replace("æ", "ae"), Normalizer.Form.NFD)
        .replace(DIACRITICS, "")
        .replace(NON_WORD, " ")
        .trim()
        .replace(SPACES, " ")

private val DIACRITICS = Regex("\\p{M}+")
private val NON_WORD = Regex("[^a-z0-9%]+")
private val SPACES = Regex("\\s+")
