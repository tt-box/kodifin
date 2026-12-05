package io.github.ttbox.kodifin.ui.transfer

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Décodage des images de la caméra (ZXing core, pur Java, hors ligne) : QR code uniquement.
 * Indépendant d'Android, donc testable en JVM ; l'adaptateur CameraX (QrCameraScanner.kt) ne
 * fait que lui passer le plan de luminance (Y) de chaque image analysée.
 *
 * Un seul résultat est livré : une fois un QR code lu, les images suivantes (déjà en file
 * dans l'analyseur) sont ignorées, pour ne pas importer deux fois la même liste.
 */
class QrFrameDecoder {
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
    }
    private val delivered = AtomicBoolean(false)

    /** Vrai une fois un QR code livré : l'analyse peut s'arrêter. */
    val isDone: Boolean get() = delivered.get()

    /**
     * Décode une image en niveaux de gris : [luminance] contient [height] lignes de [rowStride]
     * octets, dont seuls les [width] premiers de chaque ligne sont des pixels (le reste est du
     * remplissage, fréquent dans le plan Y du format YUV_420_888). Renvoie le texte du QR code
     * la première fois qu'il est lu, null sinon (aucun code, image illisible, déjà livré).
     */
    @Synchronized
    fun decode(luminance: ByteArray, width: Int, height: Int, rowStride: Int = width): String? {
        if (delivered.get() || width <= 0 || height <= 0 || rowStride < width) return null
        if (luminance.size < rowStride.toLong() * (height - 1) + width) return null
        val text = decodeLuminance(luminance, width, height, rowStride) ?: return null
        return if (delivered.compareAndSet(false, true)) text else null
    }

    private fun decodeLuminance(luminance: ByteArray, width: Int, height: Int, rowStride: Int): String? {
        // La dernière ligne du plan Y peut être plus courte que rowStride : hauteur de données
        // calculée pour que PlanarYUVLuminanceSource ne lise jamais au-delà du tableau.
        val data = if (luminance.size >= rowStride * height) luminance else luminance.copyOf(rowStride * height)
        val source = PlanarYUVLuminanceSource(data, rowStride, height, 0, 0, width, height, false)
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: ReaderException) {
            // NotFoundException, ChecksumException, FormatException : image suivante.
            null
        } finally {
            reader.reset()
        }
    }
}

/** Octets restants du tampon (plan d'une image CameraX), sans modifier sa position. */
fun ByteBuffer.remainingBytes(): ByteArray {
    val copy = duplicate()
    return ByteArray(copy.remaining()).also { copy.get(it) }
}
