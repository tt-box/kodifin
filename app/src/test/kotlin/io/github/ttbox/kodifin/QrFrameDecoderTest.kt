package io.github.ttbox.kodifin

import io.github.ttbox.kodifin.ui.transfer.QrFrameDecoder
import io.github.ttbox.kodifin.ui.transfer.qrMatrix
import io.github.ttbox.kodifin.ui.transfer.remainingBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class QrFrameDecoderTest {

    /**
     * Plan de luminance simulant une image caméra : QR code agrandi ([scale] pixels par module),
     * centré sur fond gris clair, lignes de [rowStride] octets (remplissage aléatoire en fin de ligne).
     */
    private fun frame(payload: String, scale: Int = 4, border: Int = 40, padding: Int = 0): Frame {
        val matrix = qrMatrix(payload)
        val width = matrix.width * scale + 2 * border
        val height = matrix.height * scale + 2 * border
        val rowStride = width + padding
        val data = ByteArray(rowStride * height) { (it * 31).toByte() }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val mx = (x - border) / scale
                val my = (y - border) / scale
                val inside = x >= border && y >= border && mx < matrix.width && my < matrix.height
                val dark = inside && matrix.get(mx, my)
                data[y * rowStride + x] = (if (dark) 20 else 220).toByte()
            }
        }
        return Frame(data, width, height, rowStride)
    }

    private class Frame(val data: ByteArray, val width: Int, val height: Int, val rowStride: Int)

    @Test
    fun `qr code lu dans une image en niveaux de gris`() {
        val f = frame("kodifin:liste d'appareils é€")
        assertEquals("kodifin:liste d'appareils é€", QrFrameDecoder().decode(f.data, f.width, f.height, f.rowStride))
    }

    @Test
    fun `remplissage en fin de ligne ignoré`() {
        val f = frame("https://example.invalid/kodifin", padding = 48)
        assertEquals("https://example.invalid/kodifin", QrFrameDecoder().decode(f.data, f.width, f.height, f.rowStride))
    }

    @Test
    fun `dernière ligne plus courte que le pas accepté`() {
        val f = frame("dernière ligne", padding = 16)
        val trimmed = f.data.copyOf(f.rowStride * (f.height - 1) + f.width)
        assertEquals("dernière ligne", QrFrameDecoder().decode(trimmed, f.width, f.height, f.rowStride))
    }

    @Test
    fun `image sans qr code renvoie null`() {
        val decoder = QrFrameDecoder()
        assertNull(decoder.decode(ByteArray(320 * 240) { 128.toByte() }, 320, 240))
        assertFalse(decoder.isDone)
    }

    @Test
    fun `un seul résultat livré`() {
        val f = frame("une fois")
        val decoder = QrFrameDecoder()
        assertEquals("une fois", decoder.decode(f.data, f.width, f.height, f.rowStride))
        assertTrue(decoder.isDone)
        assertNull(decoder.decode(f.data, f.width, f.height, f.rowStride))
    }

    @Test
    fun `dimensions incohérentes refusées sans exception`() {
        val decoder = QrFrameDecoder()
        assertNull(decoder.decode(ByteArray(10), 0, 10))
        assertNull(decoder.decode(ByteArray(100), 10, 10, rowStride = 5))
        assertNull(decoder.decode(ByteArray(50), 10, 10))
    }

    @Test
    fun `copie du tampon sans déplacer sa position`() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)).apply { position(1) }
        assertArrayEquals(byteArrayOf(2, 3, 4), buffer.remainingBytes())
        assertEquals(1, buffer.position())
    }
}
