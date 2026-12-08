// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.separation

import eu.schicht8.meavox.core.model.AppDirectory
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.SeparationModelId
import eu.schicht8.meavox.core.port.SeparationProgress
import eu.schicht8.meavox.core.port.StemFormat
import eu.schicht8.meavox.core.port.StemLocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelSeparatorTest {
    @TempDir
    lateinit var dir: File

    /** Vocals are a quarter of the input, the Instrumental the rest. Fails like a killed process at [failAtCall]. */
    private class LinearSeparator(private val failAtCall: Int? = null) : SegmentSeparator {
        override val sampleRate = 44_100
        override val segmentFrames = 4_000
        var calls = 0

        override fun separate(input: StereoFrames): SegmentStems {
            if (calls == failAtCall) throw ProcessKilled()
            calls++
            return SegmentStems(
                vocals = StereoFrames(FloatArray(input.size) { input.left[it] * 0.25f }, FloatArray(input.size) { input.right[it] * 0.25f }),
                instrumental = StereoFrames(FloatArray(input.size) { input.left[it] * 0.75f }, FloatArray(input.size) { input.right[it] * 0.75f }),
            )
        }

        override fun close() {}
    }

    private class ProcessKilled : Error("killed")

    private val files = RawPcmFiles()
    private val model = SeparationModelId("linear")
    private var separator = LinearSeparator()
    private val catalogue = listOf(SeparationModel(model, "Linear", download = null) { separator })

    private val lossy = FakeLossyCodec(files)
    private val keptAsFlac: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun modelSeparator() =
        ModelSeparator(catalogue, ModelStore(File(dir, "models")), files, files, lossy, onKeptAsFlac = { why, _ -> keptAsFlac += why })

    /**
     * 48 kHz stereo, as most YouTube audio, so Separation resamples there and back. Tones below
     * 15 kHz: they pass 44.1 kHz unchanged.
     */
    private val original by lazy { song("original", 50_001, 48_000) }

    private fun song(name: String, frames: Int, rate: Int): File {
        val random = java.util.Random(5)
        val tones = List(20) { Triple(50 + random.nextDouble() * 14_950, random.nextDouble() * 6.28, 0.05 * random.nextDouble()) }
        val samples = FloatArray(2 * frames) { i ->
            val t = (i / 2) / rate.toDouble() + (i % 2) * 0.001 // right channel slightly shifted
            tones.sumOf { (f, phase, a) -> a * kotlin.math.sin(2 * Math.PI * f * t + phase) }.toFloat()
        }
        return File(dir, name).also { files.write(it, RawPcmFiles.Audio(2, rate, samples)) }
    }

    private fun stemsIn(name: String) = StemLocation(AppDirectory(File(dir, name).path))

    private fun StemLocation.both(format: StemFormat) = listOf(instrumental(format), vocalStem(format)).map { File(it.path) }

    @Test
    fun `a Separation killed part-way continues from its checkpoint and stores the same stems`() = runTest {
        val expected = stemsIn("expected")
        modelSeparator().separate(AudioFile(original.path), model, expected, AppDirectory(File(dir, "cp-a").path))
        val stems = stemsIn("resumed")
        val checkpoint = AppDirectory(File(dir, "cp-b").path)
        separator = LinearSeparator(failAtCall = 7)
        assertFailsWith<ProcessKilled> { modelSeparator().separate(AudioFile(original.path), model, stems, checkpoint) }
        separator = LinearSeparator()

        modelSeparator().separate(AudioFile(original.path), model, stems, checkpoint)

        for ((wanted, stored) in expected.both(StemFormat.Flac) zip stems.both(StemFormat.Flac)) {
            val want = files.read(wanted)
            val got = files.read(stored)
            assertEquals(48_000, got.sampleRate)
            assertContentEquals(want.interleaved, got.interleaved)
        }
        // 16 segments at 44.1 kHz; 7 were stored, segment 6 runs again for its overlap with 7.
        assertEquals(10, separator.calls)
        assertFalse(File(checkpoint.path).exists(), "checkpoint removed once the stems are stored")
    }

    @Test
    fun `stems are sample-aligned with and as long as the Original Audio`() = runTest {
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(original.path), model, stems, AppDirectory(File(dir, "cp").path))

        val input = files.read(original)
        val (instrumental, vocals) = stems.both(StemFormat.Flac).map(files::read)
        assertEquals(input.frames, instrumental.frames)
        assertEquals(input.frames, vocals.frames)
        // The stems add up to the input and keep the model's 3:1 split, at the same positions.
        for (c in 0..1) {
            val x = input.channel(c)
            val inst = instrumental.channel(c)
            val voc = vocals.channel(c)
            var error = 0.0
            var energy = 0.0
            for (i in 2_000 until input.frames - 2_000) {
                val sum = inst[i] + voc[i]
                error += (sum - x[i]) * (sum - x[i])
                energy += x[i] * x[i]
                assertEquals(inst[i], 3 * voc[i], 1e-4f, "split at $i")
            }
            assertTrue(error / energy < 1e-4, "stems add up to the input (relative error ${error / energy})")
        }
    }

    @Test
    fun `stems of a 48 kHz lossy Original Audio are stored as Opus, as long as it and without an offset`() = runTest {
        val song = song("song", 6 * 48_000 + 77, 48_000)
        lossy.originalBitrate = 160_000
        val stems = stemsIn("stems")
        val checkpoint = File(dir, "cp")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(checkpoint.path))

        assertEquals(List(2) { FakeLossyCodec.Encoded(StemFormat.Opus, 48_000, 160_000) }, lossy.encoded)
        assertEquals(setOf("instrumental.webm", "vocals.webm"), File(stems.directory.path).list()?.toSet(), "nothing but the compressed stems")
        assertFalse(checkpoint.exists(), "checkpoint removed once the stems are stored")
        assertAligned(song, stems, StemFormat.Opus)
    }

    @Test
    fun `stems of a 44,1 kHz lossy Original Audio are stored as AAC at 44,1 kHz, at no less than 128 kbps`() = runTest {
        val song = song("song", 5 * 44_100 + 1, 44_100)
        lossy.originalBitrate = 96_000
        lossy.delay = 2_112
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertEquals(List(2) { FakeLossyCodec.Encoded(StemFormat.Aac, 44_100, 128_000) }, lossy.encoded)
        assertEquals(setOf("instrumental.m4a", "vocals.m4a"), File(stems.directory.path).list()?.toSet())
        assertAligned(song, stems, StemFormat.Aac)
    }

    @Test
    fun `stems of a lossless Original Audio stay FLAC`() = runTest {
        val song = song("song", 4 * 48_000, 48_000)
        lossy.originalBitrate = null
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertEquals(emptyList(), lossy.encoded)
        assertEquals(emptyList(), keptAsFlac)
        assertFlacKept(song, stems)
    }

    @Test
    fun `a codec that loses audio on the way leaves the stems FLAC`() = staysFlac { it.copyOfRange(0, 2 * 100_000) + it.copyOfRange(2 * 100_960, it.size) + FloatArray(2 * 960) }

    @Test
    fun `a decoder that cuts off the start leaves the stems FLAC`() = staysFlac { it.copyOfRange(2 * 1_000, it.size) }

    @Test
    fun `a decoder that loses the end leaves the stems FLAC`() = staysFlac { it.copyOfRange(0, 2 * (5 * 48_000)) }

    @Test
    fun `a codec that gives hardly more than noise leaves the stems FLAC`() = staysFlac { samples ->
        val random = java.util.Random(9)
        FloatArray(samples.size) { samples[it] + 0.5f * (random.nextFloat() - 0.5f) }
    }

    private fun staysFlac(damage: (FloatArray) -> FloatArray) = runTest {
        val song = song("song", 5 * 48_000, 48_000)
        lossy.originalBitrate = 130_000
        lossy.damage = damage
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertFlacKept(song, stems)
        assertEquals(2, keptAsFlac.size, "each stem says why: $keptAsFlac")
    }

    @Test
    fun `a device without the encoder keeps the stems as FLAC`() = runTest {
        val song = song("song", 4 * 48_000, 48_000)
        lossy.originalBitrate = 130_000
        lossy.onEncode = { throw IllegalStateException("no encoder") }
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertFlacKept(song, stems)
        assertEquals(2, keptAsFlac.size)
    }

    @Test
    fun `a stem without audio to compare stays FLAC`() = runTest {
        val song = File(dir, "silence").also { files.write(it, RawPcmFiles.Audio(2, 48_000, FloatArray(2 * 3 * 48_000))) }
        lossy.originalBitrate = 130_000
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertFlacKept(song, stems)
    }

    @Test
    fun `no stem is in its place before both are ready`() = runTest {
        val song = song("song", 4 * 48_000, 48_000)
        lossy.originalBitrate = 130_000
        val stems = stemsIn("stems")
        val meanwhile = mutableListOf<List<String>>()
        lossy.onEncode = { meanwhile += File(stems.directory.path).list().orEmpty().toList() }

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertEquals(listOf(emptyList(), emptyList()), meanwhile)
    }

    @Test
    fun `a stem that can be compared in one place only stays FLAC`() = runTest {
        val song = song("song", 72_000, 48_000)
        lossy.originalBitrate = 130_000
        val stems = stemsIn("stems")

        modelSeparator().separate(AudioFile(song.path), model, stems, AppDirectory(File(dir, "cp").path))

        assertFlacKept(song, stems)
    }

    @Test
    fun `a process killed while compressing compresses again, without separating again`() = runTest {
        val song = song("song", 4 * 48_000 + 5, 48_000)
        lossy.originalBitrate = 130_000
        val stems = stemsIn("stems")
        val checkpoint = AppDirectory(File(dir, "cp").path)
        lossy.onEncode = { if (it == 1) throw ProcessKilled() } // one stem may be compressed, the other isn't
        assertFailsWith<ProcessKilled> { modelSeparator().separate(AudioFile(song.path), model, stems, checkpoint) }
        File(checkpoint.path, "vocals.webm.part").writeText("cut short")
        lossy.onEncode = {}
        separator = LinearSeparator()

        modelSeparator().separate(AudioFile(song.path), model, stems, checkpoint)

        assertEquals(0, separator.calls)
        assertEquals(setOf("instrumental.webm", "vocals.webm"), File(stems.directory.path).list()?.toSet())
        assertFalse(File(checkpoint.path).exists())
        assertAligned(song, stems, StemFormat.Opus)
    }

    @Test
    fun `cancelling while compressing stops it, and the next run compresses without separating again`() = runBlocking<Unit> {
        val song = song("song", 4 * 48_000, 48_000)
        lossy.originalBitrate = 130_000
        val stems = stemsIn("stems")
        val checkpoint = AppDirectory(File(dir, "cp").path)
        val encoding = CompletableDeferred<Unit>()
        val stopped = AtomicBoolean()
        lossy.onEncode = {
            encoding.complete(Unit)
            try {
                Thread.sleep(60_000)
            } catch (e: InterruptedException) {
                stopped.set(true)
                throw e
            }
        }
        val job = launch(Dispatchers.Default) { modelSeparator().separate(AudioFile(song.path), model, stems, checkpoint) }
        encoding.await()

        withTimeout(10_000) { job.cancelAndJoin() }

        assertTrue(stopped.get(), "the encoder stopped before the Separation ended")
        assertEquals(emptyList(), File(stems.directory.path).list().orEmpty().toList())
        assertEquals(emptyList(), keptAsFlac.toList(), "cancelling is no reason to keep FLAC")
        lossy.onEncode = {}
        separator = LinearSeparator()
        modelSeparator().separate(AudioFile(song.path), model, stems, checkpoint)
        assertEquals(0, separator.calls)
        assertAligned(song, stems, StemFormat.Opus)
    }

    @Test
    fun `stems already stored, compressed or not, are not made again`() = runTest {
        lossy.originalBitrate = 130_000
        for (format in StemFormat.entries) {
            val stems = stemsIn("stored-$format")
            File(stems.directory.path).mkdirs()
            stems.both(format).forEach { it.writeText("stored") }

            modelSeparator().separate(AudioFile(original.path), model, stems, AppDirectory(File(dir, "cp").path))

            stems.both(format).forEach { assertEquals("stored", it.readText()) }
        }
        assertEquals(0, separator.calls)
    }

    @Test
    fun `compressing shows its own progress after that of separating`() = runTest {
        val song = song("song", 4 * 48_000, 48_000)
        lossy.originalBitrate = 130_000
        val shown = mutableListOf<SeparationProgress>()

        modelSeparator().separate(AudioFile(song.path), model, stemsIn("stems"), AppDirectory(File(dir, "cp").path)) { shown += it }

        val (separating, compressing) = shown.partition { it.stage == SeparationProgress.Stage.Separating }
        assertEquals(separating + compressing, shown)
        assertEquals(compressing.map { it.fraction }.sorted(), compressing.map { it.fraction })
        assertEquals(1f, compressing.last().fraction)
    }

    private fun assertFlacKept(song: File, stems: StemLocation) {
        assertEquals(setOf("instrumental.flac", "vocals.flac"), File(stems.directory.path).list()?.toSet())
        assertAligned(song, stems, StemFormat.Flac)
    }

    /** The stems are the 3:1 split of [song] at the very same frames. */
    private fun assertAligned(song: File, stems: StemLocation, format: StemFormat) {
        val input = files.read(song)
        for ((stem, share) in stems.both(format) zip listOf(0.75f, 0.25f)) {
            val audio = files.read(stem)
            assertEquals(input.frames, audio.frames, "frames of $stem")
            assertEquals(input.sampleRate, audio.sampleRate)
            // The tones reach 15 kHz, so an offset of one frame would be far off this.
            for (i in 4_000 until input.interleaved.size - 4_000) assertEquals(share * input.interleaved[i], audio.interleaved[i], 0.004f, "sample $i of $stem")
        }
    }
}
