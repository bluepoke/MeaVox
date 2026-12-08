// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import java.io.File
import java.nio.ByteOrder

/** Decodes with [AudioDecoder], stereo. */
internal fun decodedStereo(file: File): FloatArray {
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

/** Decodes the plain way: one packet in each input buffer. */
internal fun packetByPacket(file: File): FloatArray {
    val extractor = MediaExtractor().apply { setDataSource(file.path) }
    extractor.selectTrack(0)
    val format = extractor.getTrackFormat(0)
    val mime = format.getString(MediaFormat.KEY_MIME)!!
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

internal fun joined(blocks: List<FloatArray>): FloatArray {
    val all = FloatArray(blocks.sumOf { it.size })
    var at = 0
    for (block in blocks) {
        block.copyInto(all, at)
        at += block.size
    }
    return all
}
