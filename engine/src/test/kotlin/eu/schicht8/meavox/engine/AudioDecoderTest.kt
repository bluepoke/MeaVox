// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.AudioFormat
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioDecoderTest {
    @Test
    fun `a raw PCM track keeps its own encoding instead of being asked for float`() {
        // On Android 17 (Pixel 9 Pro XL) MediaExtractor decodes FLAC itself and hands out 16-bit
        // "audio/raw". Asking its pass-through decoder for float declared the 16-bit input as float,
        // so stems came out at half their length, full of Inf and NaN.
        assertNull(AudioDecoder.requestedPcmEncoding("audio/raw"))
    }

    @Test
    fun `a compressed track is decoded to float`() {
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, AudioDecoder.requestedPcmEncoding("audio/flac"))
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, AudioDecoder.requestedPcmEncoding("audio/opus"))
    }

    @Test
    fun `a FLAC file is known by its content, whatever its name`(@TempDir dir: File) {
        fun file(name: String, content: String) = File(dir, name).apply { writeText(content, Charsets.ISO_8859_1) }

        assertTrue(AudioDecoder.isFlac(file("original", "fLaC\u0000\u0000\u0000\"")))
        assertFalse(AudioDecoder.isFlac(file("named.flac", "OggS\u0000\u0002")))
        assertFalse(AudioDecoder.isFlac(file("short", "fLa")))
        assertFalse(AudioDecoder.isFlac(file("empty", "")))
        assertFalse(AudioDecoder.isFlac(File(dir, "missing")))
    }
}
