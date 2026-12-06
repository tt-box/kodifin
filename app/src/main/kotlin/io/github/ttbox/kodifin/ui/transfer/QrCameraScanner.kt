package io.github.ttbox.kodifin.ui.transfer

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Aperçu de la caméra (CameraX, PreviewView) qui lit un QR code, entièrement sur l'appareil :
 * ni ML Kit ni Play Services, aucune image conservée ni transmise. Adaptateur Android sans
 * logique propre (exclu de la couverture) : le décodage est fait par [QrFrameDecoder].
 *
 * [onResult] est appelé une seule fois, sur le fil principal, avec le texte du QR code ;
 * [onError] si aucune caméra ne peut être ouverte. La permission CAMERA doit être accordée.
 */
@Composable
fun QrCameraScanner(onResult: (String) -> Unit, onError: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnResult by rememberUpdatedState(onResult)
    val currentOnError by rememberUpdatedState(onError)
    val controller = remember { LifecycleCameraController(context) }

    DisposableEffect(controller, lifecycleOwner) {
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val decoder = QrFrameDecoder()
        // Un résultat déjà posté sur le fil principal peut y arriver après Annuler : ignoré.
        val disposed = AtomicBoolean(false)
        controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
        controller.imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
        controller.setImageAnalysisAnalyzer(analysisExecutor, QrCameraAnalyzer(decoder) { text ->
            mainExecutor.execute { if (!disposed.get()) currentOnResult(text) }
        })
        controller.initializationFuture.addListener({
            if (disposed.get()) return@addListener
            // Caméra arrière de préférence ; caméra avant si l'appareil n'a qu'elle (tablettes).
            val selector = when {
                runCatching { controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false) ->
                    CameraSelector.DEFAULT_BACK_CAMERA
                runCatching { controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false) ->
                    CameraSelector.DEFAULT_FRONT_CAMERA
                else -> null
            }
            if (selector == null) currentOnError() else controller.cameraSelector = selector
        }, mainExecutor)
        controller.bindToLifecycle(lifecycleOwner)
        onDispose {
            disposed.set(true)
            controller.clearImageAnalysisAnalyzer()
            controller.unbind()
            analysisExecutor.shutdown()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                this.controller = controller
            }
        },
    )
}

/** Passe le plan de luminance (Y) de chaque image YUV_420_888 au décodeur. */
private class QrCameraAnalyzer(
    private val decoder: QrFrameDecoder,
    private val onDecoded: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    override fun analyze(image: ImageProxy) {
        image.use {
            if (decoder.isDone) return
            val plane = it.planes.firstOrNull() ?: return
            val text = decoder.decode(plane.buffer.remainingBytes(), it.width, it.height, plane.rowStride)
            if (text != null) onDecoded(text)
        }
    }
}
