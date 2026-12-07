// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.random.Random

/**
 * Seam 2 (#41): FLAC files as stems and Takes are stored decode to exactly the frames written, to the
 * last one. libFLAC writes blocks of 4,096 frames, so a length that isn't a multiple ends in a short block.
 * Silence makes tiny blocks; a Galaxy Tab S6 Lite's own decoder lost 3 s of them at the end of a file, but
 * only of larger files (several MB), so the tests ending in silence are long.
 */
@RunWith(AndroidJUnit4::class)
class AudioDecoderFlacTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "decoder-test").apply { mkdirs() }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun aStemEndingInAShortBlockKeepsEveryFrame() = assertDecodesAsWritten(channels = 2, frames = 30 * RATE / BLOCK * BLOCK + 1_352)

    @Test
    fun aStemEndingInAFullBlockKeepsEveryFrame() = assertDecodesAsWritten(channels = 2, frames = 30 * RATE / BLOCK * BLOCK)

    @Test
    fun aStemEndingInASingleFrameKeepsIt() = assertDecodesAsWritten(channels = 2, frames = 10 * BLOCK + 1)

    @Test
    fun aMonoTakeKeepsEveryFrame() = assertDecodesAsWritten(channels = 1, frames = 20 * RATE + 777)

    @Test
    fun aStemEndingInSilenceKeepsEveryFrame() = assertDecodesAsWritten(channels = 2, frames = 40 * RATE + 1_352, silentFrames = 3 * RATE)

    @Test
    fun aMonoTakeEndingInSilenceKeepsEveryFrame() = assertDecodesAsWritten(channels = 1, frames = 80 * RATE + 777, silentFrames = 3 * RATE)

    @Test
    fun aFileShorterThanOneBlockKeepsEveryFrame() = assertDecodesAsWritten(channels = 1, frames = 1_000)

    @Test
    fun decodingFromAFrameDeliversExactlyTheRest() {
        val frames = 20 * BLOCK + 1_352
        val samples = noise(2, frames)
        val file = write(samples, 2)
        for (start in listOf(1, BLOCK, 7 * BLOCK + 123, 20 * BLOCK + 5, frames - 1)) {
            assertSamples(samples.copyOfRange(start * 2, samples.size), decode(file, start.toLong()))
        }
    }

    @Test
    fun decodingFromTheEndOrLaterDeliversNothing() {
        val file = write(noise(2, 3 * BLOCK + 10), 2)
        for (start in listOf(3L * BLOCK + 10, 100L * BLOCK)) {
            val decoded = decode(file, start)

            assertEquals(2, decoded.channels)
            assertEquals(0, decoded.size)
        }
    }

    @Test
    fun bytesAfterTheAudioAreNotDecoded() {
        val samples = noise(2, 5 * BLOCK + 100)
        val file = write(samples, 2)
        file.appendBytes("TAG".toByteArray() + ByteArray(125)) // an ID3v1 tag, as some taggers leave on FLAC files

        assertSamples(samples, decode(file))
    }

    @Test
    fun aFileCutOffInItsHeaderIsReportedAsUnsupported() {
        val file = write(noise(2, 5 * BLOCK), 2)
        RandomAccessFile(file, "rw").use { it.setLength(20) }

        assertThrows(UnsupportedAudioException::class.java) { decode(file) }
    }

    private fun assertDecodesAsWritten(channels: Int, frames: Int, silentFrames: Int = 0) {
        val samples = noise(channels, frames)
        samples.fill(0f, (frames - silentFrames) * channels)
        val decoded = decode(write(samples, channels))

        assertEquals(channels, decoded.channels)
        assertEquals(RATE, decoded.sampleRate)
        assertSamples(samples, decoded)
        assertEquals("stated length", frames.toLong(), decoded.estimatedFrames)
        assertEquals(1f, decoded.progress, 0f)
    }

    private fun assertSamples(written: FloatArray, decoded: Decoded) {
        assertEquals("frames", written.size / decoded.channels, decoded.size / decoded.channels)
        val wrong = written.indices.firstOrNull { abs(written[it] - decoded.samples[it]) > TOLERANCE }
        assertEquals("first sample that differs", null, wrong)
    }

    /** Noise, so a lost, repeated or shifted block can't go unnoticed. */
    private fun noise(channels: Int, frames: Int): FloatArray {
        val random = Random(41)
        return FloatArray(frames * channels) { random.nextFloat() - 0.5f }
    }

    private fun write(samples: FloatArray, channels: Int): File {
        val file = File(dir, "audio") // no extension, as the Original Audio is stored
        FlacFiles.writer(file, channels, RATE).use { writer ->
            writer.write(samples, samples.size / channels)
            writer.finish()
        }
        return file
    }

    private class Decoded(capacity: Int) : AudioDecoder.Sink {
        var channels = 0
        var sampleRate = 0
        var estimatedFrames = 0L
        var progress = 0f
        var samples = FloatArray(capacity)
        var size = 0

        override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) {
            this.channels = channels
            this.sampleRate = sampleRate
            this.estimatedFrames = estimatedFrames
        }

        override fun append(interleaved: FloatArray, frames: Int) {
            val count = frames * channels
            if (size + count > samples.size) samples = samples.copyOf((size + count) * 2)
            interleaved.copyInto(samples, size, 0, count)
            size += count
        }

        override fun progress(fraction: Float) {
            progress = fraction
        }
    }

    private fun decode(file: File, startFrame: Long = 0) = Decoded(capacity = 1 shl 16).also { AudioDecoder.decode(file.path, it, startFrame) }

    private companion object {
        const val RATE = 48_000
        const val BLOCK = 4_096

        /** Two steps of the 24 bits stored: the writer rounds and scales by 2^23 − 1, the reader by 2^23. */
        const val TOLERANCE = 2f / (1 shl 23)
    }
}
