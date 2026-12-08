// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.model.AppDirectory
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.SeparationModelId
import eu.schicht8.meavox.core.model.Transpose
import eu.schicht8.meavox.core.port.MixRender
import eu.schicht8.meavox.core.port.SeparationProgress
import eu.schicht8.meavox.core.port.StemFormat
import eu.schicht8.meavox.core.port.StemLocation
import eu.schicht8.meavox.separation.ModelSeparator
import eu.schicht8.meavox.separation.ModelStore
import eu.schicht8.meavox.separation.SegmentSeparator
import eu.schicht8.meavox.separation.SegmentStems
import eu.schicht8.meavox.separation.SeparationModel
import eu.schicht8.meavox.separation.StereoFrames
import eu.schicht8.meavox.separation.audio.FlacCodec
import eu.schicht8.meavox.separation.audio.LossyCodec
import eu.schicht8.meavox.separation.audio.PcmDecoder
import eu.schicht8.meavox.separation.audio.PcmStream
import eu.schicht8.meavox.separation.audio.PcmWriter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Seam 4 of #38: a whole Separation with the device's own encoders and decoders (only the model is a plain
 * split) leaves compressed stems that decode to exactly the Original Audio's frames, without an offset.
 */
@RunWith(AndroidJUnit4::class)
class CompressedStemsTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "compressed-stems-test").apply { mkdirs() }
    private val keptAsFlac: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** When the last Separation began to compress its stems. */
    @Volatile
    private var compressingSince = 0L

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun opusStemsLineUpWithAnOpusOriginal() = assertLinesUp(StemFormat.Opus, rate = 48_000, seconds = 20)

    @Test
    fun aacStemsLineUpWithAnAacOriginal() = assertLinesUp(StemFormat.Aac, rate = 44_100, seconds = 20)

    /** A whole song, so a drift or lost packets would show; logs how long it takes. */
    @Test
    fun aWholeSongLinesUpToItsEnd() = assertLinesUp(StemFormat.Opus, rate = 48_000, seconds = 240)

    @Test
    fun stemsOfALosslessOriginalStayFlac() {
        val original = File(dir, "original")
        FlacFiles.writer(original, 2, 48_000).use { writer ->
            writeSong(48_000, 5 * 48_000, writer::write)
            writer.finish()
        }

        val stems = separate(original, 48_000)

        assertEquals(setOf("instrumental.flac", "vocals.flac"), File(stems.directory.path).list()?.toSet())
    }

    @Test
    fun theReaderGivesTheFramesTheDecoderGives() {
        val stem = File(separate(encodedSong(StemFormat.Opus, 48_000, 10), 48_000).vocalStem(StemFormat.Opus).path)
        val decoded = decode(stem)

        val read = mutableListOf<FloatArray>()
        AudioDecoder.reader(stem).use { reader ->
            assertEquals(2, reader.channels)
            assertEquals(48_000, reader.sampleRate)
            val block = FloatArray(2 * 777) // no multiple of a packet
            while (true) {
                val n = reader.read(block, 777)
                if (n == 0) break
                read += block.copyOf(2 * n)
            }
        }

        assertArrayEquals(decoded, joined(read), 0f)
    }

    @Test
    fun aCompressedVocalStemIsTheGuideVocalOfAMix() {
        val stem = separate(encodedSong(StemFormat.Opus, 48_000, 10), 48_000).vocalStem(StemFormat.Opus)
        val expected = decode(File(stem.path))
        val frames = expected.size / 2
        val silence = File(dir, "silence.flac")
        FlacFiles.writer(silence, 2, 48_000).use { writer ->
            writer.write(FloatArray(2 * frames), frames)
            writer.finish()
        }
        val render = MixRender(
            backing = AudioFile(silence.path), take = AudioFile(silence.path), sampleRate = 48_000, takeStartFrame = 0, alignmentFrames = 0,
            transpose = Transpose.None, backingGainDb = 0f, takeGainDb = 0f, fromFrame = 0, toFrame = 5L * 48_000,
            guideVocal = stem, guideVocalLevel = 1f,
        )
        val rendered = mutableListOf<FloatArray>()

        runBlocking { NativeOfflineRenderer().render(render) { interleaved, n -> rendered += interleaved.copyOf(2 * n) } }

        assertArrayEquals(expected.copyOf(2 * 5 * 48_000), joined(rendered), 1e-3f)
    }

    private fun assertLinesUp(format: StemFormat, rate: Int, seconds: Int) {
        val original = encodedSong(format, rate, seconds)
        val started = System.nanoTime()

        val stems = separate(original, rate)

        val ended = System.nanoTime()
        Log.i(TAG, "$seconds s of $format: separated in ${(compressingSince - started) / 1_000_000} ms, compressed in ${(ended - compressingSince) / 1_000_000} ms")
        assertEquals("every stem compressed", emptyList<String>(), keptAsFlac)
        assertEquals(setOf("instrumental.${format.extension}", "vocals.${format.extension}"), File(stems.directory.path).list()?.toSet())
        // A second near the start and one near the end; a whole song decoded wouldn't fit the memory.
        val starts = listOf(rate, (seconds - 2) * rate)
        val expected = Excerpts(starts, rate).also { Decoder.decode(original, it) }
        for (file in listOf(stems.instrumental(format), stems.vocalStem(format))) {
            val stem = Excerpts(starts, rate).also { Decoder.decode(File(file.path), it) }
            assertEquals("frames of ${file.path}", expected.frames, stem.frames)
            for (i in starts.indices) assertEquals("offset at frame ${starts[i]} of ${file.path}", 0, offset(expected.samples[i], stem.samples[i]))
        }
    }

    /** The offset, up to [MAX_OFFSET] frames, at which [stem] resembles [original] best. */
    private fun offset(original: FloatArray, stem: FloatArray): Int {
        // Differences of samples, so that bass doesn't make neighbouring offsets look alike.
        fun FloatArray.at(frame: Int) = (this[frame] - this[frame - 1]).toDouble()
        return (-MAX_OFFSET..MAX_OFFSET).maxBy { lag ->
            var product = 0.0
            var energy = 0.0
            for (i in MAX_OFFSET + 1 until original.size - MAX_OFFSET) {
                val s = stem.at(i + lag)
                product += original.at(i) * s
                energy += s * s
            }
            product / sqrt(energy + 1e-12)
        }
    }

    /** Counts the frames, and keeps the left channel of [length] frames from each of [starts] on. */
    private class Excerpts(private val starts: List<Int>, length: Int) : PcmStream {
        val samples = starts.map { FloatArray(length) }
        var frames = 0
            private set

        override fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long) = assertEquals(2, channelCount)

        override fun write(interleaved: FloatArray, frames: Int) {
            for (i in 0 until frames) for (e in starts.indices) {
                val at = this.frames + i - starts[e]
                if (at in samples[e].indices) samples[e][at] = interleaved[2 * i]
            }
            this.frames += frames
        }
    }

    /** A song as a download stores it: encoded, without a span, so it decodes to all the codec gives. */
    private fun encodedSong(format: StemFormat, rate: Int, seconds: Int): File {
        val original = File(dir, "original")
        LossyFiles.writer(original, format, 2, rate, 160_000).use { writer ->
            writeSong(rate, seconds * rate + 123, writer::write)
            writer.finish()
        }
        return original
    }

    /** Chords that change every second, with a drum on every half: something to line up everywhere. */
    private fun writeSong(rate: Int, frames: Int, write: (FloatArray, Int) -> Unit) {
        val random = Random(38)
        val block = FloatArray(2 * 4096)
        var done = 0
        while (done < frames) {
            val n = minOf(4096, frames - done)
            for (i in 0 until n) {
                val t = (done + i).toDouble() / rate
                val root = 110.0 * CHORDS[t.toInt() % CHORDS.size]
                val chord = listOf(1.0, 2.0, 2.5, 3.0, 8.0).sumOf { 0.08 * sin(2 * PI * root * it * t) }
                val drum = 0.3 * exp(-40 * (t % 0.5)) * (2 * random.nextDouble() - 1)
                block[2 * i] = (chord + drum).toFloat()
                block[2 * i + 1] = (0.7 * chord + drum).toFloat()
            }
            write(block, n)
            done += n
        }
    }

    private fun separate(original: File, rate: Int): StemLocation {
        val id = SeparationModelId("split")
        val model = SeparationModel(id, "Split", download = null) { Split(rate) }
        val stems = StemLocation(AppDirectory(File(dir, "stems").path))
        val separator = ModelSeparator(listOf(model), ModelStore(File(dir, "models")), Decoder, Flac, Lossy, onKeptAsFlac = { why, _ -> keptAsFlac += why })
        compressingSince = 0
        runBlocking {
            separator.separate(AudioFile(original.path), id, stems, AppDirectory(File(dir, "checkpoint").path)) {
                if (it.stage == SeparationProgress.Stage.CompressingStems && compressingSince == 0L) compressingSince = System.nanoTime()
            }
        }
        assertTrue("checkpoint removed", !File(dir, "checkpoint").exists())
        return stems
    }

    private fun decode(file: File): FloatArray {
        val blocks = mutableListOf<FloatArray>()
        Decoder.decode(file, object : PcmStream {
            override fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long) = assertEquals(2, channelCount)

            override fun write(interleaved: FloatArray, frames: Int) {
                blocks += interleaved.copyOf(2 * frames)
            }
        })
        return joined(blocks)
    }

    private fun joined(blocks: List<FloatArray>): FloatArray {
        val all = FloatArray(blocks.sumOf { it.size })
        var at = 0
        for (block in blocks) {
            block.copyInto(all, at)
            at += block.size
        }
        return all
    }

    /** Half of everything is the Instrumental, half the Vocal Stem. */
    private class Split(override val sampleRate: Int) : SegmentSeparator {
        override val segmentFrames = 1 shl 18

        override fun separate(input: StereoFrames): SegmentStems {
            fun half() = StereoFrames(FloatArray(input.size) { input.left[it] / 2 }, FloatArray(input.size) { input.right[it] / 2 })
            return SegmentStems(vocals = half(), instrumental = half())
        }

        override fun close() {}
    }

    // What the app wires to Separation (EngineAudioIo.kt).

    private object Decoder : PcmDecoder {
        override fun decode(file: File, sink: PcmStream) = AudioDecoder.decode(
            file.path,
            object : AudioDecoder.Sink {
                override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) = sink.begin(channels, sampleRate, estimatedFrames)

                override fun append(interleaved: FloatArray, frames: Int) = sink.write(interleaved, frames)
            },
        )
    }

    private object Flac : FlacCodec {
        override fun writer(file: File, channels: Int, sampleRate: Int): PcmWriter = FlacFiles.writer(file, channels, sampleRate).let {
            pcmWriter(it::write, it::finish, it::close)
        }

        override fun read(file: File, sink: PcmStream) = Decoder.decode(file, sink)
    }

    private object Lossy : LossyCodec {
        override fun lossyBitrate(file: File) = LossyFiles.lossyBitrate(file)

        override fun writer(file: File, format: StemFormat, channels: Int, sampleRate: Int, bitrate: Int): PcmWriter =
            LossyFiles.writer(file, format, channels, sampleRate, bitrate).let { pcmWriter(it::write, it::finish, it::close) }

        override fun trim(file: File, skip: Long, frames: Long) = LossyFiles.trim(file, skip, frames)
    }

    private companion object {
        const val TAG = "CompressedStemsTest"
        const val MAX_OFFSET = 50
        val CHORDS = listOf(1.0, 0.89, 1.19, 0.75, 1.33)

        fun pcmWriter(onWrite: (FloatArray, Int) -> Unit, onFinish: () -> Unit, onClose: () -> Unit) = object : PcmWriter {
            override fun write(interleaved: FloatArray, frames: Int) = onWrite(interleaved, frames)

            override fun finish() = onFinish()

            override fun close() = onClose()
        }
    }
}
