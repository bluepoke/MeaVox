// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.model.AudioFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Seam 2 (#44): the loudness measurement on FLAC files as Takes and stems are stored, against
 * reference signals of known loudness (EBU Tech 3341): a 997 Hz sine at −23 dBFS on both channels
 * reads −23 LUFS.
 */
@RunWith(AndroidJUnit4::class)
class NativeLoudnessMeterTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "loudness-test").apply { mkdirs() }
    private val meter = NativeLoudnessMeter()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun flac(name: String, channels: Int, frames: Int, sample: (frame: Int) -> Float): AudioFile {
        val file = File(dir, "$name.flac")
        FlacFiles.writer(file, channels, RATE).use { writer ->
            val block = FloatArray(4096 * channels)
            var done = 0
            while (done < frames) {
                val n = minOf(4096, frames - done)
                for (i in 0 until n) for (c in 0 until channels) block[i * channels + c] = sample(done + i)
                writer.write(block, n)
                done += n
            }
            writer.finish()
        }
        return AudioFile(file.path)
    }

    /** A stereo AAC file (M4A), as Original Audio often is. */
    private fun aac(name: String, frames: Int, sample: (frame: Int) -> Float): AudioFile {
        val file = File(dir, "$name.m4a")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var fed = 0
        var ended = false
        var track = -1
        while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
            val input = if (ended) -1 else codec.dequeueInputBuffer(0)
            if (input >= 0) {
                val pcm = codec.getInputBuffer(input)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                val n = minOf(pcm.remaining() / 2, frames - fed)
                repeat(n) { i -> (sample(fed + i) * 32_767).toInt().toShort().let { pcm.put(it).put(it) } }
                ended = n == 0
                codec.queueInputBuffer(input, 0, n * 4, fed * 1_000_000L / RATE, if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                fed += n
            }
            val output = codec.dequeueOutputBuffer(info, 1_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (output >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(output)!!, info)
                codec.releaseOutputBuffer(output, false)
            } else {
                info.flags = 0
            }
        }
        codec.release()
        muxer.stop()
        muxer.release()
        return AudioFile(file.path)
    }

    private fun mp3(name: String, frames: Int, sample: (frame: Int) -> Float) =
        AudioFile(File(dir, "$name.mp3").also { writeMp3(it, RATE, frames, sample = sample) }.path)

    private fun measure(audio: AudioFile, from: Long = 0, to: Long = Long.MAX_VALUE) = runBlocking { meter.integratedLoudness(audio, from, to) }

    @Test
    fun aStereoSineAtMinus23DbfsReadsMinus23Lufs() {
        val sine = flac("stereo", 2, 20 * RATE) { sine(-23.0, it) }

        assertEquals(-23f, checkNotNull(measure(sine)), 0.1f)
    }

    @Test
    fun aMonoTakeCountsOnBothChannelsAsItPlaysInAMix() {
        val take = flac("take", 1, 20 * RATE) { sine(-23.0, it) }

        assertEquals(-23f, checkNotNull(measure(take)), 0.1f)
    }

    @Test
    fun onlyTheAskedSpanIsMeasured() {
        // −33 dBFS for 10 s, then −18 dBFS for 10 s.
        val backing = flac("backing", 2, 20 * RATE) { sine(if (it < 10 * RATE) -33.0 else -18.0, it) }

        assertEquals(-33f, checkNotNull(measure(backing, 0, 10L * RATE)), 0.1f)
        assertEquals(-18f, checkNotNull(measure(backing, 10L * RATE, 20L * RATE)), 0.1f)
    }

    /** Loud only where it is measured, late in the file: a span read from the wrong place would be quieter. */
    private fun loudFrom60To70(frame: Int) = sine(if (frame in 60 * RATE until 70 * RATE) -18.0 else -48.0, frame)

    @Test
    fun aSpanLateInAnInstrumentalIsMeasuredWhereItIs() {
        val instrumental = flac("late", 2, 80 * RATE + 777, ::loudFrom60To70)

        assertEquals(-18f, checkNotNull(measure(instrumental, 60L * RATE, 70L * RATE)), 0.1f)
        assertEquals(-48f, checkNotNull(measure(instrumental, 71L * RATE, 79L * RATE)), 0.1f)
    }

    @Test
    fun aSpanLateInCompressedOriginalAudioIsMeasuredWhereItIs() {
        val original = aac("late", 80 * RATE, ::loudFrom60To70)

        assertEquals(-18f, checkNotNull(measure(original, 60L * RATE, 70L * RATE)), 0.1f)
        assertEquals(-48f, checkNotNull(measure(original, 71L * RATE, 79L * RATE)), 0.2f)
    }

    @Test
    fun aSpanLateInAnMp3IsMeasuredWhereItIs() {
        val original = mp3("late", 80 * RATE, ::loudFrom60To70)

        assertEquals(-18f, checkNotNull(measure(original, 60L * RATE, 70L * RATE)), 0.1f)
        assertEquals(-48f, checkNotNull(measure(original, 71L * RATE, 79L * RATE)), 0.2f)
    }

    @Test
    fun aSpanBeyondTheEndHasNoMeasurableLoudness() {
        assertNull(measure(flac("short-flac", 2, 5 * RATE) { sine(-18.0, it) }, 60L * RATE, 70L * RATE))
        assertNull(measure(aac("short-aac", 5 * RATE) { sine(-18.0, it) }, 60L * RATE, 70L * RATE))
        assertNull(measure(mp3("short-mp3", 5 * RATE) { sine(-18.0, it) }, 60L * RATE, 70L * RATE))
    }

    @Test
    fun gatingLeavesQuietPartsOut() {
        // EBU Tech 3341, case 3: −36 / −23 / −36 dBFS for 10 / 60 / 10 s reads −23 LUFS.
        val signal = flac("gated", 2, 80 * RATE) { sine(if (it in 10 * RATE until 70 * RATE) -23.0 else -36.0, it) }

        assertEquals(-23f, checkNotNull(measure(signal)), 0.1f)
    }

    @Test
    fun silenceAndAudioShorterThanOneGatingBlockHaveNoMeasurableLoudness() {
        assertNull(measure(flac("silent", 1, 5 * RATE) { 0f }))
        assertNull(measure(flac("short", 1, RATE * 3 / 10) { sine(-10.0, it) }))
    }

    private companion object {
        const val RATE = 48_000

        /** A 997 Hz sine whose peak is at [dbfs]. */
        fun sine(dbfs: Double, frame: Int): Float = (10.0.pow(dbfs / 20) * sin(2 * PI * 997 * frame / RATE)).toFloat()
    }
}
