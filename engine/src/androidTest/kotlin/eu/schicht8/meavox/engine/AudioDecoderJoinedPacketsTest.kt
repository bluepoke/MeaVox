// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.port.StemFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Seam 4 of #38: `AudioDecoder` joins Opus packets, and the AAC packets of stems, into fewer input buffers. As
 * with MP3 (#58) that must give the very samples that packet by packet gives, or nothing would line up any more.
 */
@RunWith(AndroidJUnit4::class)
class AudioDecoderJoinedPacketsTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "joined-packets-test").apply { mkdirs() }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun opusDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(StemFormat.Opus, 48_000, 160_000)

    @Test
    fun opusOfAHighBitRateDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(StemFormat.Opus, 48_000, 320_000)

    @Test
    fun opusOfALowBitRateDecodesAsPacketByPacket() = assertDecodesAsPacketByPacket(StemFormat.Opus, 48_000, 32_000)

    @Test
    fun aacStemsDecodeAsPacketByPacket() = assertDecodesAsPacketByPacket(StemFormat.Aac, 44_100, 128_000)

    @Test
    fun aacStemsOfAHighBitRateDecodeAsPacketByPacket() = assertDecodesAsPacketByPacket(StemFormat.Aac, 44_100, 320_000)

    private fun assertDecodesAsPacketByPacket(format: StemFormat, rate: Int, bitrate: Int) {
        val file = File(dir, "audio")
        val frames = 20 * rate + 777
        val random = Random(38)
        LossyFiles.writer(file, format, 2, rate, bitrate).use { writer ->
            // Silence, noise and a tone by turns: packets of different sizes and, in Opus, of different kinds.
            val audio = FloatArray(2 * frames)
            for (i in 0 until frames) {
                audio[2 * i] = when (i / (rate * 3 / 2) % 3) {
                    0 -> 0f
                    1 -> random.nextFloat() - 0.5f
                    else -> (0.3 * sin(2 * PI * 997 * i / rate)).toFloat()
                }
                audio[2 * i + 1] = audio[2 * i] / 2
            }
            writer.write(audio, frames)
            writer.finish()
        }
        val expected = packetByPacket(file)
        val decoded = decodedStereo(file)

        assertTrue("${expected.size / 2} of $frames frames", expected.size / 2 >= frames - 1_000)
        assertEquals("frames", expected.size / 2, decoded.size / 2)
        assertEquals("first sample that differs", null, expected.indices.firstOrNull { expected[it] != decoded[it] })
    }
}
