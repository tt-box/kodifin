package io.github.ttbox.kodifin.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Adaptateur Android du [SpeechRecognizerPort] (exclu de la couverture : appels système).
 *
 * Mode local : uniquement SpeechRecognizer.createOnDeviceSpeechRecognizer, à partir
 * d'Android 13 (vérification du pack de langue installé). Le moteur système par défaut
 * (createSpeechRecognizer, souvent en ligne) n'est créé que pour [VoiceEngine.CLOUD], c'est-à-dire
 * si l'utilisateur l'a explicitement autorisé dans les réglages.
 */
class AndroidSpeechRecognizer(context: Context) : SpeechRecognizerPort {
    private val context = context.applicationContext

    /**
     * Recognizer local ayant servi à vérifier le pack de langue, gardé pour l'écoute qui suit.
     * Détruire un recognizer local puis en créer aussitôt un autre coupe le service système
     * (Android System Intelligence) pendant que la nouvelle session démarre : l'écoute échoue
     * alors immédiatement (« no recognition session found »). Manipulé sur le thread principal.
     * Détruit après [WARM_TTL_MS] si aucune écoute ne le reprend (écoute annulée, écran quitté).
     */
    private var warmOnDevice: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val releaseIdleWarm = Runnable { releaseWarm() }

    private fun releaseWarm() {
        mainHandler.removeCallbacks(releaseIdleWarm)
        warmOnDevice?.destroy()
        warmOnDevice = null
    }

    private fun keepWarm(recognizer: SpeechRecognizer) {
        releaseWarm()
        warmOnDevice = recognizer
        mainHandler.postDelayed(releaseIdleWarm, WARM_TTL_MS)
    }

    private fun takeWarm(): SpeechRecognizer? {
        mainHandler.removeCallbacks(releaseIdleWarm)
        return warmOnDevice.also { warmOnDevice = null }
    }

    override suspend fun availability(language: String): VoiceAvailability = withContext(Dispatchers.Main.immediate) {
        val cloud = SpeechRecognizer.isRecognitionAvailable(context)
        val onDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            onDeviceStatus(language)
        } else {
            OnDeviceStatus.UNSUPPORTED
        }
        VoiceAvailability(onDevice, cloud)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun onDeviceStatus(language: String): OnDeviceStatus = suspendCancellableCoroutine { cont ->
        val recognizer = takeWarm()
            ?: runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrNull()
        if (recognizer == null) {
            cont.resume(OnDeviceStatus.UNSUPPORTED)
            return@suspendCancellableCoroutine
        }
        recognizer.checkRecognitionSupport(
            recognizeIntent(language, VoiceEngine.ON_DEVICE),
            context.mainExecutor,
            object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) {
                    val status = statusOf(support, language)
                    // Prêt : on garde ce recognizer pour l'écoute (voir warmOnDevice).
                    if (status == OnDeviceStatus.READY && cont.isActive) {
                        keepWarm(recognizer)
                    } else {
                        recognizer.destroy()
                    }
                    if (cont.isActive) cont.resume(status)
                }

                override fun onError(error: Int) {
                    recognizer.destroy()
                    if (cont.isActive) cont.resume(OnDeviceStatus.UNSUPPORTED)
                }
            },
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun statusOf(support: RecognitionSupport, language: String): OnDeviceStatus {
        val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) support.pendingOnDeviceLanguages else emptyList()
        return when {
            matches(support.installedOnDeviceLanguages, language) -> OnDeviceStatus.READY
            matches(support.supportedOnDeviceLanguages + pending, language) -> OnDeviceStatus.NEEDS_DOWNLOAD
            else -> OnDeviceStatus.UNSUPPORTED
        }
    }

    override fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent> = callbackFlow {
        val recognizer = when {
            engine == VoiceEngine.CLOUD -> SpeechRecognizer.createSpeechRecognizer(context)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                takeWarm() ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else -> {
                // Jamais choisi avant Android 13 (availability renvoie UNSUPPORTED) : refus explicite.
                trySend(VoiceEvent.Error(VoiceError.LANGUAGE_UNAVAILABLE))
                close()
                return@callbackFlow
            }
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                trySend(VoiceEvent.Ready)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults.texts().firstOrNull()?.let { trySend(VoiceEvent.Partial(it)) }
            }

            override fun onResults(results: Bundle?) {
                trySend(VoiceEvent.Result(results.texts()))
                close()
            }

            override fun onError(error: Int) {
                trySend(VoiceEvent.Error(voiceErrorOf(error)))
                close()
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        recognizer.startListening(recognizeIntent(language, engine))
        awaitClose {
            recognizer.cancel()
            recognizer.destroy()
        }
    }.flowOn(Dispatchers.Main.immediate)

    override fun requestLanguagePack(language: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            recognizer.triggerModelDownload(recognizeIntent(language, VoiceEngine.ON_DEVICE))
            recognizer.destroy()
        }
    }

    private fun recognizeIntent(language: String, engine: VoiceEngine) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_RESULTS)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, engine == VoiceEngine.ON_DEVICE)

    private fun Bundle?.texts(): List<String> =
        this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }

    private companion object {
        const val MAX_RESULTS = 5
        const val WARM_TTL_MS = 30_000L

        /** « fr-FR » installé, ou à défaut une variante de la même langue (« fr-CA »…). */
        fun matches(tags: List<String>, language: String): Boolean {
            val base = language.substringBefore('-')
            return tags.any { it.equals(language, ignoreCase = true) } ||
                tags.any { it.substringBefore('-').equals(base, ignoreCase = true) }
        }

        fun voiceErrorOf(code: Int): VoiceError = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH -> VoiceError.NO_MATCH
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceError.TIMEOUT
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> VoiceError.PERMISSION
            ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE -> VoiceError.LANGUAGE_UNAVAILABLE
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER, ERROR_SERVER_DISCONNECTED -> VoiceError.NETWORK
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, ERROR_TOO_MANY_REQUESTS -> VoiceError.BUSY
            else -> VoiceError.OTHER
        }

        // Codes ajoutés en API 31 (valeurs fixes), repris ici pour rester compatibles minSdk 26.
        const val ERROR_TOO_MANY_REQUESTS = 10
        const val ERROR_SERVER_DISCONNECTED = 11
        const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        const val ERROR_LANGUAGE_UNAVAILABLE = 13
    }
}
