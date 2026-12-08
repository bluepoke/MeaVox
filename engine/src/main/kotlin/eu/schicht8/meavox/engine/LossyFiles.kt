// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import eu.schicht8.meavox.core.port.StemFormat
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Opus in WebM and AAC in M4A through the platform's encoders and MediaMuxer, for the stems of a lossy
 * Original Audio (ADR 26). [AudioDecoder] reads them.
 */
object LossyFiles {
    /**
     * Starts writing [file] in [format] at about [bitrate] bits per second. It decodes to more than was
     * written, by the codec's delay and padding, until it is [trim]med.
     */
    fun writer(file: File, format: StemFormat, channels: Int, sampleRate: Int, bitrate: Int): Writer =
        Writer(file, format, channels, sampleRate, bitrate)

    /** From now on [file], written by [writer], decodes to [frames] frames, from the one at [skip] on. */
    fun trim(file: File, skip: Long, frames: Long) = AudioSpan.write(file, AudioSpan(skip, frames))

    /**
     * The average bitrate of [file]'s audio, without any video beside it, in bits per second; null if the
     * audio is lossless or of a kind not known to be lossy.
     */
    fun lossyBitrate(file: File): Int? {
        if (AudioDecoder.isFlac(file)) return null
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = extractor.audioTrack() ?: return null
            if (extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME) !in LOSSY) return null
            // Few containers state the bitrate, and some a wrong one.
            extractor.selectTrack(track)
            var bytes = 0L
            var endUs = 0L
            while (extractor.sampleTime >= 0) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("reading $file cancelled")
                bytes += extractor.sampleSize
                endUs = maxOf(endUs, extractor.sampleTime)
                if (!extractor.advance()) break
            }
            return if (endUs > 0) (bytes * 8_000_000 / endUs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else null
        } finally {
            extractor.release()
        }
    }

    /** One file being written. [finish] completes it; [close] without [finish] deletes it. */
    class Writer internal constructor(
        private val file: File,
        private val format: StemFormat,
        private val channels: Int,
        private val sampleRate: Int,
        bitrate: Int,
    ) : AutoCloseable {
        private val codec: MediaCodec
        private val muxer: MediaMuxer
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        private var framesQueued = 0L
        private var firstTimeUs = 0L
        private var lastTimeUs = -1L

        /** The input buffer being filled, negative without one, and the samples in it. */
        private var input = -1
        private var inputSamples = 0
        private var finished = false
        private var closed = false

        init {
            val mime = when (format) {
                StemFormat.Opus -> MediaFormat.MIMETYPE_AUDIO_OPUS
                StemFormat.Aac -> MediaFormat.MIMETYPE_AUDIO_AAC
                StemFormat.Flac -> throw IllegalArgumentException("FLAC is written by FlacFiles")
            }
            codec = try {
                MediaCodec.createEncoderByType(mime)
            } catch (e: Exception) {
                throw IOException("this device has no encoder for $mime", e)
            }
            try {
                val bitrates = codec.codecInfo.getCapabilitiesForType(mime).audioCapabilities?.bitrateRange
                val mediaFormat = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrates?.clamp(bitrate) ?: bitrate)
                    // About a second at a time: each buffer costs a round trip to the encoder (see PacketJoiner).
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BYTES_PER_SAMPLE * channels * sampleRate)
                    if (format == StemFormat.Aac) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
                codec.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val container = if (format == StemFormat.Opus) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                muxer = MediaMuxer(file.path, container)
            } catch (e: Exception) {
                codec.release()
                throw IOException("this device can't encode $mime at $sampleRate Hz", e)
            }
        }

        /** Samples beyond ±1 are clipped. The encoders take 16 bits. */
        fun write(interleaved: FloatArray, frames: Int) {
            var at = 0
            while (at < frames * channels) {
                if (input < 0) input = awaitInput()
                val buffer = codec.getInputBuffer(input)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                val capacity = buffer.capacity() / channels * channels
                val end = minOf(frames * channels, at + capacity - inputSamples)
                while (at < end) buffer.put(inputSamples++, (interleaved[at++].coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort())
                if (inputSamples == capacity) queueInput()
            }
        }

        private fun queueInput() {
            codec.queueInputBuffer(input, 0, BYTES_PER_SAMPLE * inputSamples, timeUs(), 0)
            framesQueued += inputSamples / channels
            input = -1
            inputSamples = 0
            drain(untilEnd = false)
        }

        fun finish() {
            if (inputSamples > 0) queueInput()
            val end = if (input >= 0) input else awaitInput()
            codec.queueInputBuffer(end, 0, 0, timeUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(untilEnd = true)
            if (track < 0) throw IOException("the encoder gave nothing for $file")
            muxer.stop()
            AudioSpan.reserve(file, format)
            finished = true
            close()
        }

        override fun close() {
            if (closed) return
            closed = true
            codec.release()
            // Throws if it was started and can't complete the file, which is then deleted anyway.
            runCatching { muxer.release() }
            if (!finished) file.delete()
        }

        private fun timeUs() = framesQueued * 1_000_000 / sampleRate

        private fun awaitInput(): Int {
            val started = System.nanoTime()
            while (true) {
                checkNotStalled(started)
                if (Thread.currentThread().isInterrupted) throw InterruptedException("encoding $file cancelled")
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) return index
                drain(untilEnd = false)
            }
        }

        /** Moves the encoded packets into the file: those ready now, or [untilEnd] of the stream. */
        private fun drain(untilEnd: Boolean) {
            var waitingSince = System.nanoTime()
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("encoding $file cancelled")
                val index = codec.dequeueOutputBuffer(info, if (untilEnd) TIMEOUT_US else 0)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> if (track < 0) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (untilEnd) checkNotStalled(waitingSince) else return
                    index >= 0 -> {
                        waitingSince = System.nanoTime()
                        // The codec's configuration is in its output format already.
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) mux(index)
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        /** Without it, an encoder that never ends would keep the Track from becoming Ready. */
        private fun checkNotStalled(sinceNanos: Long) {
            if (System.nanoTime() - sinceNanos > STALLED_NANOS) throw IOException("the encoder got stuck")
        }

        private fun mux(index: Int) {
            if (track < 0) throw IOException("the encoder gave a packet before its format")
            // From 0 on: an encoder may start before that, by its delay, which not every MediaMuxer takes.
            if (lastTimeUs < 0) firstTimeUs = info.presentationTimeUs
            lastTimeUs = maxOf(info.presentationTimeUs - firstTimeUs, lastTimeUs + 1)
            val packet = MediaCodec.BufferInfo().apply { set(info.offset, info.size, lastTimeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME) }
            muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, packet)
        }
    }

    private const val TIMEOUT_US = 10_000L
    private const val BYTES_PER_SAMPLE = 2
    private const val STALLED_NANOS = 30_000_000_000L

    private val LOSSY = setOf(
        MediaFormat.MIMETYPE_AUDIO_OPUS,
        MediaFormat.MIMETYPE_AUDIO_VORBIS,
        MediaFormat.MIMETYPE_AUDIO_AAC,
        MediaFormat.MIMETYPE_AUDIO_MPEG,
        MediaFormat.MIMETYPE_AUDIO_AC3,
        MediaFormat.MIMETYPE_AUDIO_EAC3,
        MediaFormat.MIMETYPE_AUDIO_AMR_NB,
        MediaFormat.MIMETYPE_AUDIO_AMR_WB,
    )
}
