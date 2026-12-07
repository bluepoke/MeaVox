// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.port.ExportFormat.Mp3.Bitrate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteOrder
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
        val decoded = decode(file)

        // The encoder's delay and padding may stay in, but no more than a few packets of 1,152 frames.
        assertTrue("${expected.size / 2} of $frames frames", abs(expected.size / 2 - frames) < 4 * 1_152)
        assertEquals("frames", expected.size / 2, decoded.size / 2)
        assertEquals("first sample that differs", null, expected.indices.firstOrNull { expected[it] != decoded[it] })
    }

    private fun decode(file: File): FloatArray {
        val blocks = mutableListOf<FloatArray>()
        AudioDecoder.decode(
            file.path,
            object : AudioDecoder.Sink {
                override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) = assertEquals(2, channels)

                override fun append(interleaved: FloatArray, frames: Int) {
                    blocks += interleaved.copyOf(frames * 2)
                }
            },
        )
        return joined(blocks)
    }

    /** The plain way: one packet in each input buffer. */
    private fun packetByPacket(file: File): FloatArray {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        extractor.selectTrack(0)
        val format = extractor.getTrackFormat(0)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        assertEquals(MediaFormat.MIMETYPE_AUDIO_MPEG, mime)
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, checkNotNull(AudioDecoder.requestedPcmEncoding(mime)))
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val layout = PcmLayout()
        val blocks = mutableListOf<FloatArray>()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            val input = if (inputDone) -1 else codec.dequeueInputBuffer(0)
            if (input >= 0) {
                val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                inputDone = size < 0
                codec.queueInputBuffer(input, 0, maxOf(size, 0), maxOf(extractor.sampleTime, 0), if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                extractor.advance()
            }
            val output = codec.dequeueOutputBuffer(info, 1_000)
            if (output < 0) continue
            codec.getOutputFormat(output).let {
                val encoding = if (it.containsKey(MediaFormat.KEY_PCM_ENCODING)) it.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
                layout.onFormat(encoding, it.getInteger(MediaFormat.KEY_CHANNEL_COUNT), it.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            }
            val pcm = codec.getOutputBuffer(output)!!.order(ByteOrder.nativeOrder())
            pcm.position(info.offset).limit(info.offset + info.size)
            blocks += FloatArray(layout.samplesIn(info.size)).also { layout.read(pcm, it) }
            outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(output, false)
        }
        codec.release()
        extractor.release()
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
}
