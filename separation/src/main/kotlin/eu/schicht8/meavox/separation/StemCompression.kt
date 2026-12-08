// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.separation

import eu.schicht8.meavox.core.port.StemFormat
import eu.schicht8.meavox.separation.audio.FlacCodec
import eu.schicht8.meavox.separation.audio.LossyCodec
import eu.schicht8.meavox.separation.audio.PcmDecoder
import eu.schicht8.meavox.separation.audio.PcmStream
import eu.schicht8.meavox.separation.audio.PcmWriter
import java.io.File
import java.io.IOException

/**
 * Encodes FLAC stems to a lossy format when the Original Audio is lossy too (ADR 26). The encoded file is
 * decoded again as playback does it and compared with the FLAC: that tells where the audio starts in it, so
 * it can be trimmed to the very frames of the FLAC. If it can't be told for certain, the stem stays FLAC.
 * Blocking; interrupting the thread cancels it.
 */
internal class StemCompression(
    private val decoder: PcmDecoder,
    private val flac: FlacCodec,
    private val lossy: LossyCodec,
    private val onKeptAsFlac: (why: String, cause: Exception) -> Unit,
) {
    data class Encoding(val format: StemFormat, val bitrate: Int)

    /** What the stems of [original], at [sampleRate], are to be encoded to; null to keep them as FLAC. */
    fun encodingFor(original: File, sampleRate: Int): Encoding? {
        val bitrate = attempt("the Original Audio") { lossy.lossyBitrate(original) } ?: return null
        // Opus runs at 48 kHz only, and stems keep the Original Audio's rate (ADR 8).
        val format = if (sampleRate == OPUS_RATE) StemFormat.Opus else StemFormat.Aac
        return Encoding(format, bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE))
    }

    /**
     * Encodes [stem], [frames] long, to [target], which then decodes to the same frames. Returns false,
     * without a [target], if that didn't work out.
     */
    fun compress(stem: File, frames: Long, target: File, format: StemFormat, bitrate: Int, onProgress: (Float) -> Unit): Boolean {
        val compressed = attempt(stem.name) {
            val reference = encode(stem, target, format, bitrate) { onProgress(ENCODING_SHARE * minOf(1f, it.toFloat() / frames)) }
            if (reference.frames != frames) throw IOException("${reference.frames} frames instead of $frames")
            val check = AlignmentCheck(reference) { onProgress(ENCODING_SHARE + (1 - ENCODING_SHARE) * minOf(1f, it.toFloat() / frames)) }
            decoder.decode(target, check)
            lossy.trim(target, skip = check.offset(), frames = frames)
            true
        } ?: false
        if (!compressed) target.delete()
        return compressed
    }

    private fun encode(stem: File, target: File, format: StemFormat, bitrate: Int, onFrames: (Long) -> Unit): AlignmentReference {
        val reference = AlignmentReference()
        var writer: PcmWriter? = null
        var channels = 0
        try {
            flac.read(stem, object : PcmStream {
                override fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long) {
                    channels = channelCount
                    reference.begin(channelCount, sampleRate, estimatedFrames)
                    writer = lossy.writer(target, format, channelCount, sampleRate, bitrate)
                }

                override fun write(interleaved: FloatArray, frames: Int) {
                    reference.write(interleaved, frames)
                    writer!!.write(interleaved, frames)
                    onFrames(reference.frames)
                }
            })
            val encoder = writer ?: throw IOException("no audio")
            // An encoder may end with the last frame it got, although it holds back some by its delay.
            encoder.write(FloatArray(TAIL_FRAMES * channels), TAIL_FRAMES)
            encoder.finish()
        } finally {
            writer?.close()
        }
        return reference
    }

    /** Whatever an encoder or decoder fails with, the FLAC stem is good: null then, and the reason is reported. */
    private fun <T> attempt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("compressing cancelled")
        onKeptAsFlac("$what: ${e.message}", e)
        null
    }

    private companion object {
        const val OPUS_RATE = 48_000
        const val MIN_BITRATE = 128_000
        const val MAX_BITRATE = 320_000

        /** Longer than any delay [AlignmentCheck] finds. */
        const val TAIL_FRAMES = AlignmentCheck.MAX_OFFSET
        const val ENCODING_SHARE = 0.5f
    }
}
