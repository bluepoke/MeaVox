// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Audio read block by block, at the pace of its caller. */
interface AudioReader : AutoCloseable {
    val channels: Int
    val sampleRate: Int

    /** Reads up to [maxFrames] interleaved frames into [out]; returns how many, 0 at the end. */
    fun read(out: FloatArray, maxFrames: Int): Int
}

/**
 * Decodes the first audio track of a file (audio or video container) to float PCM, chunk by chunk.
 * Used for playback and, by the same code path, for Separation, so stems line up with what plays.
 *
 * FLAC files (stems, Takes, imported FLAC) are read through libFLAC, everything else through MediaCodec:
 * on a Galaxy Tab S6 Lite the platform's FLAC decoder drops the blocks it still holds when the file ends,
 * seconds of audio if it ends quietly (#41).
 *
 * Of a stem encoded by [LossyFiles] only its audio comes out, without the codec's delay and padding, so it
 * lines up with the Original Audio as a FLAC stem does (ADR 26).
 */
object AudioDecoder {
    interface Sink {
        /** [estimatedFrames] is derived from the container's duration, 0 if unknown. */
        fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long)

        /** [interleaved] holds `frames * channels` valid samples; it is reused after the call. */
        fun append(interleaved: FloatArray, frames: Int)

        /** Fraction of the file decoded so far, 0..1 (only when the duration is known). */
        fun progress(fraction: Float) {}
    }

    /**
     * The PCM encoding to ask the decoder of a [mime] track for; null to leave the track's own.
     * A raw PCM track (on Android 17, MediaExtractor decodes FLAC itself and hands out 16-bit
     * "audio/raw") goes through a pass-through decoder, for which the encoding describes its
     * input: asking it for float would declare the samples float without converting them.
     */
    internal fun requestedPcmEncoding(mime: String): Int? =
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) null else AudioFormat.ENCODING_PCM_FLOAT

    /** Whether [file] is a FLAC file, by its content: the Original Audio is stored without an extension. */
    internal fun isFlac(file: File): Boolean = try {
        file.inputStream().use { input -> FLAC_MARKER.all { input.read() == it.code } }
    } catch (_: IOException) {
        false
    }

    /**
     * Blocking; call off the main thread. Interrupting the thread cancels the decode.
     *
     * With a [startFrame], the sink gets the frames from there on, without the whole file before them being
     * decoded (#47); none if the file ends earlier. That is exact for FLAC, but may be off by some
     * milliseconds in other formats: good for measuring, not for what must stay sample-aligned (ADR 14).
     */
    fun decode(path: String, sink: Sink, startFrame: Long = 0) {
        val file = File(path)
        if (isFlac(file)) decodeFlac(file, sink, startFrame) else openWithPlatform(file, sink, startFrame).use { it.run() }
    }

    /** Opens [file] to be read from its start, giving the very frames [decode] gives. */
    fun reader(file: File): AudioReader = if (isFlac(file)) openFlac(file) else PlatformReader(file)

    private fun openFlac(file: File): FlacFiles.Reader = try {
        FlacFiles.reader(file)
    } catch (e: IOException) {
        throw UnsupportedAudioException("can't read $file as FLAC", e)
    }

    /** Moves the frames of [interleaved] after the first [skip] to its front; returns how many of [frames] are left. */
    private fun dropFirst(interleaved: FloatArray, skip: Int, frames: Int, channels: Int): Int {
        if (skip > 0) interleaved.copyInto(interleaved, 0, skip * channels, frames * channels)
        return frames - skip
    }

    private fun decodeFlac(file: File, sink: Sink, startFrame: Long) {
        openFlac(file).use { reader ->
            val total = reader.totalFrames
            val block = FloatArray(FLAC_BLOCK_FRAMES * reader.channels)
            var done = if (startFrame > 0 && (total == 0L || startFrame < total) && reader.seekTo(startFrame)) startFrame else 0L
            var begun = false
            var lastProgress = 0f
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("decode cancelled")
                // Never past the stated end: what may follow there (e.g. an ID3v1 tag) isn't audio.
                val wanted = if (total > 0) minOf(total - done, FLAC_BLOCK_FRAMES.toLong()).toInt() else FLAC_BLOCK_FRAMES
                if (wanted == 0) break
                val frames = try {
                    reader.read(block, wanted)
                } catch (e: IOException) {
                    throw UnsupportedAudioException("$file is damaged after $done frames", e)
                }
                if (frames == 0) break
                if (!begun) sink.begin(reader.channels, reader.sampleRate, total)
                begun = true
                val left = dropFirst(block, (startFrame - done).coerceIn(0, frames.toLong()).toInt(), frames, reader.channels)
                if (left > 0) sink.append(block, left)
                done += frames
                val fraction = if (total > 0) done.toFloat() / total else 0f
                if (fraction - lastProgress >= 0.01f) {
                    lastProgress = fraction
                    sink.progress(fraction)
                }
            }
            if (!begun) throw UnsupportedAudioException("no audio in $file")
            if (total > 0 && lastProgress < 1f) sink.progress(1f)
        }
    }

    private const val FLAC_MARKER = "fLaC"
    private const val FLAC_BLOCK_FRAMES = 4096

    /** Room for the most packets that are joined, even at high bit rates. */
    private const val JOINED_INPUT_BYTES = 1 shl 16

    /**
     * How to join the packets of a track in [format]; null to hand them over one by one. AAC only in the
     * stems [LossyFiles] wrote, whose alignment was measured this way: a decoder might cut off another
     * delay when told of ADTS, and Takes recorded over other files rely on what it did before.
     */
    private fun joinerFor(file: File, format: MediaFormat): PacketJoiner? = when (format.getString(MediaFormat.KEY_MIME)) {
        MediaFormat.MIMETYPE_AUDIO_MPEG -> PacketJoiner.Mp3
        MediaFormat.MIMETYPE_AUDIO_OPUS -> PacketJoiner.Opus.takeIf { PacketJoiner.isSingleOpusStream(format.getByteBuffer(CONFIG)) }
        MediaFormat.MIMETYPE_AUDIO_AAC -> if (AudioSpan.hasPlaceIn(file)) PacketJoiner.Adts.of(format.getByteBuffer(CONFIG)) else null
        else -> null
    }

    private const val CONFIG = "csd-0"

    private fun openWithPlatform(file: File, sink: Sink, startFrame: Long): Decoding {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = extractor.audioTrack() ?: throw UnsupportedAudioException("no audio track in $file")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val statedUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val durationUs = SegmentIndexes.durationUs(file) ?: statedUs
            requestedPcmEncoding(mime)?.let { format.setInteger(MediaFormat.KEY_PCM_ENCODING, it) }
            val joiner = joinerFor(file, format)
            if (joiner is PacketJoiner.Adts) format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
            // MP3 fits as it is. Opus and AAC decoders offer buffers for one packet unless asked for more.
            if (joiner != null && joiner !is PacketJoiner.Mp3) format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, JOINED_INPUT_BYTES)
            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw UnsupportedAudioException("no decoder for $mime", e)
            }
            codec.configure(format, null, null, 0)
            codec.start()
            return Decoding(extractor, codec, sink, durationUs, startFrame, AudioSpan.of(file), joiner)
        } catch (e: Throwable) {
            codec?.release()
            extractor.release()
            throw e
        }
    }

    /** Decodes only as far as it is read, and holds what the decoder handed out beyond that. */
    private class PlatformReader(file: File) : AudioReader, Sink {
        override var channels = 0
            private set
        override var sampleRate = 0
            private set
        private var pending = FloatArray(0)
        private var from = 0
        private var to = 0
        private val decoding = openWithPlatform(file, this, startFrame = 0)

        init {
            try {
                while (channels == 0 && decoding.step()) { /* until the first buffer */ }
                if (channels == 0) throw UnsupportedAudioException("no audio in $file")
            } catch (e: Throwable) {
                decoding.close()
                throw e
            }
        }

        override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) {
            this.channels = channels
            this.sampleRate = sampleRate
        }

        override fun append(interleaved: FloatArray, frames: Int) {
            val samples = frames * channels
            if (pending.size - to < samples) {
                val held = to - from
                val moved = if (pending.size >= held + samples) pending else FloatArray(maxOf(held + samples, 2 * pending.size))
                pending.copyInto(moved, 0, from, to)
                pending = moved
                from = 0
                to = held
            }
            interleaved.copyInto(pending, to, 0, samples)
            to += samples
        }

        override fun read(out: FloatArray, maxFrames: Int): Int {
            while (from == to && decoding.step()) { /* until there is something to read */ }
            val samples = minOf(to - from, maxFrames * channels)
            pending.copyInto(out, 0, from, from + samples)
            from += samples
            return samples / channels
        }

        override fun close() = decoding.close()
    }

    /**
     * Synchronous MediaCodec loop that never sleeps while there is work: it fills every free
     * input buffer and drains every ready output buffer, and only blocks briefly when neither
     * side made progress. (Waiting on each output after each single input made a 4-minute song
     * take about a minute.)
     */
    private class Decoding(
        private val extractor: MediaExtractor,
        private val codec: MediaCodec,
        private val sink: Sink,
        private val durationUs: Long,
        startFrame: Long,
        /** The part that is the file's audio; null for all of it. */
        private val span: AudioSpan?,
        private val joiner: PacketJoiner?,
    ) : AutoCloseable {
        /** The frames wanted, as the decoder counts them. */
        private val firstFrame = (span?.skip ?: 0) + startFrame
        private val endFrame = span?.end ?: Long.MAX_VALUE

        private val info = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false
        private val layout = PcmLayout()
        private var begun = false
        private var scratch = FloatArray(0)
        private var lastProgress = -1f

        /** The index of the next frame the decoder hands out. */
        private var position = 0L
        private var jumped = false

        fun run() {
            while (step()) { /* until everything is decoded */ }
            if (!begun) throw UnsupportedAudioException("decoder produced no audio")
        }

        /** Does what can be done now, or waits briefly. Returns false once everything is decoded. */
        fun step(): Boolean {
            if (outputDone) return false
            if (Thread.currentThread().isInterrupted) throw InterruptedException("decode cancelled")
            val fed = feedInput()
            val drained = drainOutput(timeoutUs = 0)
            if (!fed && !drained) drainOutput(timeoutUs = WAIT_US)
            return true
        }

        override fun close() {
            codec.release()
            extractor.release()
        }

        /** Queues compressed samples into every free input buffer. Returns whether any was queued. */
        private fun feedInput(): Boolean {
            var fed = false
            while (!inputDone) {
                val index = codec.dequeueInputBuffer(0)
                if (index < 0) break
                val timeUs = extractor.sampleTime
                val size = readPackets(codec.getInputBuffer(index)!!)
                if (size < 0) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(index, 0, size, timeUs, 0)
                }
                fed = true
            }
            return fed
        }

        /**
         * Fills [buffer] with the next compressed sample and those after it that the [joiner] can add.
         * Returns the bytes in it, negative at the end of the file.
         */
        private fun readPackets(buffer: ByteBuffer): Int {
            if (joiner == null) return extractor.readSampleData(buffer, 0).also { extractor.advance() }
            val packets = ArrayList<ByteArray>()
            var bytes = 0
            while (packets.size < joiner.maxPackets) {
                val size = extractor.sampleSize.toInt()
                if (size < 0 || packets.isNotEmpty() && joiner.joinedSize(packets.size + 1, bytes + size) > buffer.capacity()) break
                val packet = ByteArray(size)
                if (extractor.readSampleData(ByteBuffer.wrap(packet), 0) < 0) break
                if (packets.isNotEmpty() && !joiner.joins(packets, packet)) break // it starts the next buffer
                packets += packet
                bytes += size
                extractor.advance()
            }
            if (packets.isEmpty()) return -1
            buffer.clear()
            joiner.write(packets, buffer)
            return buffer.position()
        }

        /** Hands every ready output buffer to the sink. Returns whether any was handled. */
        private fun drainOutput(timeoutUs: Long): Boolean {
            var drained = false
            var wait = timeoutUs
            while (!outputDone) {
                val index = codec.dequeueOutputBuffer(info, wait)
                wait = 0
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> return drained
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                    index >= 0 -> {
                        handle(index)
                        drained = true
                    }
                }
            }
            return drained
        }

        private fun handle(index: Int) {
            if (!layout.known) onFormat(codec.outputFormat)
            // The sink begins with the first buffer, under the format that buffer has: a decoder may
            // report more than one format before (see [PcmLayout]).
            if (!begun) {
                sink.begin(layout.channels, layout.sampleRate, span?.frames ?: (durationUs * layout.sampleRate / 1_000_000))
                begun = true
                if (jumpToStart(index)) return
            }
            val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val needed = layout.samplesIn(info.size)
            if (scratch.size < needed) scratch = FloatArray(needed)
            val samples = layout.read(buffer, scratch)
            if (samples >= layout.channels) append(samples / layout.channels)
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || position >= endFrame) outputDone = true
            reportProgress()
        }

        /** Hands the [frames] in [scratch] to the sink, without those before [firstFrame] or from [endFrame] on. */
        private fun append(frames: Int) {
            // After a jump only the decoder's time stamps say where it is.
            if (jumped && position < firstFrame) position = info.presentationTimeUs * layout.sampleRate / 1_000_000
            val skipped = (firstFrame - position).coerceIn(0, frames.toLong()).toInt()
            val left = dropFirst(scratch, skipped, frames, layout.channels)
            val wanted = (endFrame - position - skipped).coerceIn(0, left.toLong()).toInt()
            if (wanted > 0) sink.append(scratch, wanted)
            position += frames
        }

        /**
         * With the first output buffer ([index]) the decoded rate is known, and so the time of [firstFrame]:
         * skips the compressed samples until shortly before it, undecoded. They are passed one by one
         * rather than by a seek, which in an MP3 of variable bit rate lands only roughly where it says.
         * Returns whether it did; the decoder's buffers, this one too, are then gone.
         */
        private fun jumpToStart(index: Int): Boolean {
            val target = firstFrame * 1_000_000 / layout.sampleRate - PREROLL_US
            if (inputDone || extractor.sampleTime !in 0 until target) return false
            codec.releaseOutputBuffer(index, false)
            codec.flush()
            while (extractor.sampleTime in 0 until target) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("decode cancelled")
                if (!extractor.advance()) break
            }
            jumped = true
            return true
        }

        /** Every output format counts, also after the first (see [PcmLayout]). */
        private fun onFormat(outputFormat: MediaFormat) {
            val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
            layout.onFormat(
                encoding,
                outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE),
            )
        }

        private fun reportProgress() {
            if (durationUs <= 0) return
            val fraction = if (outputDone) 1f else (info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f)
            if (fraction - lastProgress >= 0.01f || outputDone) {
                lastProgress = fraction
                sink.progress(fraction)
            }
        }

        private companion object {
            const val WAIT_US = 2_000L

            /** Decoded before the start, so a decoder that builds on earlier samples (MP3, AAC, Opus) has settled. */
            const val PREROLL_US = 200_000L
        }
    }
}

/** The index of the first audio track, null without one. */
internal fun MediaExtractor.audioTrack(): Int? =
    (0 until trackCount).firstOrNull { getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }

/** The file has no audio the device can decode. */
class UnsupportedAudioException(message: String, cause: Throwable? = null) : Exception(message, cause)
