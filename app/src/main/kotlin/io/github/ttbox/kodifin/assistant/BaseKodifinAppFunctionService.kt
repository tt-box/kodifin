package io.github.ttbox.kodifin.assistant

import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionDisabledException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionNotSupportedException
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import androidx.appfunctions.AppFunctionStringValueConstraint
import io.github.ttbox.kodifin.container

/** Appareil (télévision, lecteur, serveur multimédia) enregistré dans Kodifin. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RemoteDevice(
    /** Nom de l'appareil, à passer tel quel dans deviceName. */
    val name: String,
    /** Type d'appareil (Kodi, Jellyfin, Chromecast, Roku…). */
    val type: String,
)

/** Lecture en cours sur un appareil. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class NowPlaying(
    /** Appareil interrogé. */
    val deviceName: String,
    /** Titre du média en cours ; absent si rien n'est en lecture ou si l'appareil ne le publie pas. */
    val title: String?,
    /** Vrai si la lecture est en cours, faux si elle est en pause ou arrêtée. */
    val playing: Boolean,
    /** Position dans le média, en secondes. */
    val positionSeconds: Long,
    /** Durée du média, en secondes ; 0 si inconnue. */
    val durationSeconds: Long,
    /** Volume de 0 à 100 ; absent si inconnu. */
    val volumePercent: Int?,
)

/**
 * Service AppFunctions : commandes de Kodifin appelables par l'assistant du système (Gemini),
 * sur l'appareil. Toutes les fonctions sont désactivées par défaut ; [AssistantGate] les active
 * quand l'utilisateur coche « Pilotage par l'assistant », et chaque appel revérifie le réglage.
 * La logique est dans [AssistantCommands] ; ce service ne fait que traduire types et erreurs.
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(
    serviceName = "KodifinAppFunctionService",
    appFunctionXmlFileName = "kodifin_app_function_service",
)
abstract class BaseKodifinAppFunctionService : AppFunctionService() {
    private val commands: AssistantCommands get() = applicationContext.container.assistant

    /**
     * Liste les appareils enregistrés dans Kodifin (télévisions, lecteurs, serveurs multimédias)
     * que l'utilisateur peut piloter.
     *
     * @return Les appareils, avec leur nom et leur type.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun listDevices(): List<RemoteDevice> = call {
        commands.devices().map { RemoteDevice(it.name, it.type) }
    }

    /**
     * Indique ce qui est en lecture sur un appareil : titre, lecture ou pause, position, volume.
     *
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return L'état de lecture de l'appareil.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun getNowPlaying(deviceName: String? = null): NowPlaying = call {
        commands.nowPlaying(deviceName).let {
            NowPlaying(it.deviceName, it.title, it.playing, it.positionSeconds, it.durationSeconds, it.volumePercent)
        }
    }

    /**
     * Contrôle la lecture sur une télévision ou un lecteur : pause, reprise, arrêt, élément suivant
     * ou précédent.
     *
     * @param action PAUSE, RESUME, STOP, NEXT ou PREVIOUS.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun controlPlayback(
        @AppFunctionStringValueConstraint(enumValues = ["PAUSE", "RESUME", "STOP", "NEXT", "PREVIOUS"])
        action: String,
        deviceName: String? = null,
    ): String = call { commands.playback(action, deviceName) }

    /**
     * Appuie sur une touche de navigation de la télécommande (flèches, OK, retour, accueil, menu,
     * informations), éventuellement plusieurs fois.
     *
     * @param button UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, MENU ou INFO.
     * @param times Nombre d'appuis, de 1 à 10 ; 1 par défaut.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun pressRemoteButton(
        @AppFunctionStringValueConstraint(enumValues = ["UP", "DOWN", "LEFT", "RIGHT", "SELECT", "BACK", "HOME", "MENU", "INFO"])
        button: String,
        times: Int = 1,
        deviceName: String? = null,
    ): String = call { commands.navigate(button, times, deviceName) }

    /**
     * Règle le volume d'un appareil à une valeur précise.
     *
     * @param levelPercent Volume de 0 à 100.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun setVolume(levelPercent: Int, deviceName: String? = null): String =
        call { commands.setVolume(levelPercent, deviceName) }

    /**
     * Monte ou baisse le volume d'un appareil par pas, ou coupe et rétablit le son.
     *
     * @param direction UP, DOWN ou MUTE.
     * @param steps Nombre de pas, de 1 à 10 ; 1 par défaut. Ignoré pour MUTE.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun adjustVolume(
        @AppFunctionStringValueConstraint(enumValues = ["UP", "DOWN", "MUTE"])
        direction: String,
        steps: Int = 1,
        deviceName: String? = null,
    ): String = call { commands.adjustVolume(direction, steps, deviceName) }

    /**
     * Avance ou recule dans le média en cours.
     *
     * @param offsetSeconds Décalage en secondes : positif pour avancer, négatif pour reculer.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun seekPlayback(offsetSeconds: Int, deviceName: String? = null): String =
        call { commands.seek(offsetSeconds, deviceName) }

    /**
     * Cherche un film, un épisode ou un morceau dans la bibliothèque d'un appareil et le lance.
     * S'il y a plusieurs résultats, renvoie une erreur qui les liste.
     *
     * @param title Titre à lancer.
     * @param deviceName Nom de l'appareil ; facultatif s'il n'y en a qu'un.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun playMedia(title: String, deviceName: String? = null): String =
        call { commands.playMedia(title, deviceName) }

    /**
     * Transfère la lecture en cours d'un appareil vers un autre, à la même position, puis l'arrête
     * sur l'appareil d'origine.
     *
     * @param targetDeviceName Nom de l'appareil qui reprend la lecture.
     * @param sourceDeviceName Nom de l'appareil qui lit actuellement ; facultatif s'il n'y a qu'un
     *   autre appareil.
     * @return Le résultat de la commande.
     */
    @AppFunctionDeclaration(isEnabled = false, isDescribedByKDoc = true)
    suspend fun transferPlayback(targetDeviceName: String, sourceDeviceName: String? = null): String =
        call { commands.transferPlayback(targetDeviceName, sourceDeviceName) }

    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: AssistantException) {
        throw e.toAppFunctionException()
    }

    private fun AssistantException.toAppFunctionException(): AppFunctionException = when (kind) {
        AssistantException.Kind.DISABLED -> AppFunctionDisabledException(message)
        AssistantException.Kind.INVALID_ARGUMENT -> AppFunctionInvalidArgumentException(message)
        AssistantException.Kind.NOT_FOUND -> AppFunctionElementNotFoundException(message)
        AssistantException.Kind.NOT_SUPPORTED -> AppFunctionNotSupportedException(message)
        AssistantException.Kind.DEVICE_ERROR -> AppFunctionAppUnknownException(message)
    }
}
