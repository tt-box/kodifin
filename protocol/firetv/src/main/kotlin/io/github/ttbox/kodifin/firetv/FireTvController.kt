package io.github.ttbox.kodifin.firetv

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaTypes
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.model.requireKey
import java.text.Normalizer

/** Abstraite pour les tests. */
interface AdbShell {
    suspend fun shell(command: String): String
    suspend fun close() {}
}

/** Port 5555 ; prérequis : débogage ADB activé et clé de Kodifin acceptée à la première connexion. */
class FireTvController(
    override val device: Device,
    private val shell: AdbShell,
) : RemoteController {

    // Pas de [Capability.VOLUME] : le volume ne se règle que par les touches VOLUME_UP/DOWN
    // (keyevents), il n'est ni lisible ni réglable en absolu (comme Roku).
    override val capabilities = setOf(
        Capability.NAVIGATION, Capability.PLAYBACK, Capability.PLAY_URL, Capability.TEXT_INPUT,
    )
    override val supportedKeys = KEYCODES.keys

    /** Voir [textCommands]. */
    @Volatile
    private var legacyInput = false

    override suspend fun connect() {
        // Version d'Android lue pour la saisie de texte.
        val sdk = shell.shell("getprop ro.build.version.sdk").trim().toIntOrNull()
        legacyInput = sdk != null && sdk <= LEGACY_INPUT_MAX_SDK
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        shell.shell("input keyevent ${KEYCODES.getValue(key)}")
    }

    override suspend fun sendText(text: String) {
        textCommands(text, legacyInput, device.kind).forEach { shell.shell(it) }
    }

    override suspend fun playUrl(url: String, title: String?) {
        if (url.isBlank()) throw RemoteException(RemoteError.InvalidAddress())
        val output = shell.shell(
            "am start -a android.intent.action.VIEW -d ${shellQuote(url)} -t ${shellQuote(mimeFor(url))}",
        )
        // `am start` renvoie 0 même quand aucune application ne sait ouvrir l'URL.
        output.lineSequence().firstOrNull { it.startsWith("Error") }?.let {
            throw RemoteException(RemoteError.DeviceRefused(detail = it.trim()))
        }
    }

    override suspend fun disconnect() = shell.close()

    companion object {
        val KEYCODES: Map<RemoteKey, Int> = mapOf(
            RemoteKey.UP to 19,
            RemoteKey.DOWN to 20,
            RemoteKey.LEFT to 21,
            RemoteKey.RIGHT to 22,
            RemoteKey.SELECT to 23,
            RemoteKey.BACK to 4,
            RemoteKey.HOME to 3,
            RemoteKey.MENU to 82,
            RemoteKey.INFO to 165,
            RemoteKey.PLAY_PAUSE to 85,
            RemoteKey.STOP to 86,
            RemoteKey.NEXT to 87,
            RemoteKey.PREVIOUS to 88,
            RemoteKey.REWIND to 89,
            RemoteKey.FAST_FORWARD to 90,
            RemoteKey.VOLUME_UP to 24,
            RemoteKey.VOLUME_DOWN to 25,
            RemoteKey.MUTE to 164,
        )

        private const val KEYCODE_ENTER = 66

        /** Quotes simples ; celles du texte sont échappées. */
        fun shellQuote(value: String): String {
            require('\u0000' !in value) { "Caractère nul interdit" }
            return "'" + value.replace("'", "'\\''") + "'"
        }

        /** Dernière version (Android 5.1) dont le script `input` développe `$*` sans guillemets. */
        const val LEGACY_INPUT_MAX_SDK = 22

        /**
         * Sous Android 5.x, `/system/bin/input` relance la classe Java avec `$*` non protégé (redécoupage et jokers) :
         * on appelle la classe directement avec un argument protégé.
         */
        private const val LEGACY_INPUT =
            "CLASSPATH=/system/framework/input.jar app_process /system/bin com.android.commands.input.Input"

        /**
         * Deux niveaux : `sh -c` (chaque morceau entre quotes simples via [shellQuote], la quote s'écrit `'\''`), puis
         * `input text` où seul `%s` est spécial (devient un espace) : l'espace s'écrit `%s` et un « %s » tapé est coupé
         * entre `%` et `s`. ASCII imprimable seulement : accents retirés, autres caractères refusés plutôt que perdus ;
         * un retour à la ligne devient Entrée.
         */
        fun textCommands(text: String, legacyInput: Boolean = false, kind: DeviceKind? = null): List<String> {
            val ascii = Normalizer.normalize(text, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
            val unsupported = ascii.filter { it != '\n' && it != '\r' && it != '\t' && it !in ' '..'~' }
            if (unsupported.isNotEmpty()) {
                throw UnsupportedActionException(
                    UnsupportedAction.Characters(unsupported.toSet().joinToString("")),
                    kind,
                )
            }
            val input = if (legacyInput) LEGACY_INPUT else "input"
            val commands = mutableListOf<String>()
            ascii.replace("\r\n", "\n").replace('\r', '\n').split('\n').forEachIndexed { index, line ->
                if (index > 0) commands += "input keyevent $KEYCODE_ENTER"
                inputTextChunks(line).forEach { commands += "$input text ${shellQuote(it)}" }
            }
            return commands
        }

        /** Nouvel argument chaque fois qu'un `%` littéral précède un `s` littéral. */
        internal fun inputTextChunks(line: String): List<String> {
            val chunks = mutableListOf<String>()
            val chunk = StringBuilder()
            var previous: Char? = null
            for (c in line.replace('\t', ' ')) {
                if (c == 's' && previous == '%') {
                    chunks += chunk.toString()
                    chunk.clear()
                }
                if (c == ' ') chunk.append("%s") else chunk.append(c)
                previous = c
            }
            if (chunk.isNotEmpty()) chunks += chunk.toString()
            return chunks
        }

        private val COMBINING_MARKS = Regex("\\p{Mn}+")

        // Sous-type joker, attendu par l'intention VIEW.
        fun mimeFor(url: String): String {
            val mime = MediaTypes.forUrl(url)
            return when {
                MediaTypes.isAudio(mime) -> "audio/*"
                MediaTypes.isImage(mime) -> "image/*"
                else -> "video/*"
            }
        }
    }
}
