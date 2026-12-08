// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Seam 4 of #30: the segments of an HLS playlist, appended, decode as one song. */
@RunWith(AndroidJUnit4::class)
class AudioDecoderHlsTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "hls-test").apply { mkdirs() }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun everySegmentIsDecodedAndCountsForTheLength() {
        val song = hlsSong(dir, seconds = 35)
        val file = File(dir, "song").also(song::writeTo)
        var stated = -1L
        var decoded = 0L
        AudioDecoder.decode(
            file.path,
            object : AudioDecoder.Sink {
                override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) {
                    stated = estimatedFrames
                }

                override fun append(interleaved: FloatArray, frames: Int) {
                    decoded += frames
                }
            },
        )

        // A decoder may hold back its delay.
        val all = song.packets.size * 1024L
        assertEquals(4, song.segments.size)
        assertTrue("decoded $decoded of $all frames", decoded in all - 4096..all)
        assertTrue("stated $stated of $all frames", stated in all - 4096..all + 4096)
    }

    @Test
    fun itDecodesAsTheSamePacketsInAPlainFile() {
        val song = hlsSong(dir, seconds = 25)
        val hls = decodedStereo(File(dir, "song").also(song::writeTo))
        val plain = packetByPacket(File(dir, "song.m4a"))

        // The plain file may say how much of its start is the encoder's delay, so it can be a little shorter.
        val later = (hls.size - plain.size).coerceAtLeast(0)
        val from = 2 * 44_100
        assertTrue("${plain.size} of ${hls.size} samples", later <= 2 * 4096)
        assertTrue("differs", listOf(0, later).any { shift -> (from until plain.size - from).all { plain[it] == hls[it + shift] } })
    }

    @Test
    fun itsBitrateIsThatOfTheWholeSong() {
        val file = File(dir, "song").also(hlsSong(dir, seconds = 35)::writeTo)

        val bitrate = checkNotNull(LossyFiles.lossyBitrate(file))

        assertTrue("$bitrate", bitrate in 100_000..150_000)
    }
}
