// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.port.ExportFormat.Mp3.Bitrate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Seam 2 (#58): `AudioDecoder` hands the platform's decoder several MP3 packets at once. That must give the
 * very samples that packet by packet gives, or stems would no longer line up with the Original Audio (ADR 14).
 */
@RunWith(AndroidJUnit4::class)
class AudioDecoderMp3Test {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "mp3-test").apply { mkdirs() }
    private val random = Random(58)

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun variableBitRateDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(44_100, 20 * 44_100 + 777, Bitrate.VbrV2)

    @Test
    fun highBitRateDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(48_000, 20 * 48_000 + 1, Bitrate.Cbr320)

    @Test
    fun aFileShorterThanOneInputBufferDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(44_100, 5_000, Bitrate.VbrV2)

    private fun assertDecodesAsPacketByPacket(rate: Int, frames: Int, bitrate: Bitrate) {
        val file = File(dir, "audio") // no extension, as the Original Audio is stored
        // Silence, noise and a tone by turns: packets of very different sizes, so the input buffers hold different numbers of them.
        writeMp3(file, rate, frames, bitrate) {
            when (it / (rate * 3 / 2) % 3) {
                0 -> 0f
                1 -> random.nextFloat() - 0.5f
                else -> (0.3 * sin(2 * PI * 997 * it / rate)).toFloat()
            }
        }
        val expected = packetByPacket(file)
        val decoded = decodedStereo(file)

        // The encoder's delay and padding may stay in, but no more than a few packets of 1,152 frames.
        assertTrue("${expected.size / 2} of $frames frames", abs(expected.size / 2 - frames) < 4 * 1_152)
        assertEquals("frames", expected.size / 2, decoded.size / 2)
        assertEquals("first sample that differs", null, expected.indices.firstOrNull { expected[it] != decoded[it] })
    }
}
