// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.separation

import eu.schicht8.meavox.core.port.StemFormat
import eu.schicht8.meavox.separation.audio.LossyCodec
import eu.schicht8.meavox.separation.audio.PcmWriter
import java.io.File
import kotlin.math.roundToInt

/**
 * Stands in for the platform's encoders: coarse samples, [delay] frames of priming before the audio and
 * whole packets, so a file decodes to more than was written until it is trimmed.
 */
class FakeLossyCodec(private val files: RawPcmFiles) : LossyCodec {
    data class Encoded(val format: StemFormat, val sampleRate: Int, val bitrate: Int)

    /** What [lossyBitrate] says of the Original Audio; null for a lossless one. */
    var originalBitrate: Int? = null
    var delay = 312

    /** Changes the decoded audio (interleaved stereo, priming included), as a faulty codec would. */
    var damage: (FloatArray) -> FloatArray = { it }

    /** Runs when an encoder is opened, with how many were before; one at a time. */
    var onEncode: (Int) -> Unit = {}

    val encoded = mutableListOf<Encoded>()

    override fun lossyBitrate(file: File): Int? = originalBitrate

    override fun writer(file: File, format: StemFormat, channels: Int, sampleRate: Int, bitrate: Int): PcmWriter {
        synchronized(encoded) {
            onEncode(encoded.size)
            encoded += Encoded(format, sampleRate, bitrate)
        }
        val blocks = mutableListOf(FloatArray(delay * channels))
        return object : PcmWriter {
            private var finished = false

            override fun write(interleaved: FloatArray, frames: Int) {
                blocks += FloatArray(frames * channels) { (interleaved[it] * 256).roundToInt() / 256f }
            }

            override fun finish() {
                val samples = blocks.sumOf { it.size }
                val packet = PACKET * channels
                val all = FloatArray((samples + packet - 1) / packet * packet)
                var at = 0
                for (block in blocks) {
                    block.copyInto(all, at)
                    at += block.size
                }
                files.write(file, RawPcmFiles.Audio(channels, sampleRate, damage(all)))
                finished = true
            }

            override fun close() {
                if (!finished) file.delete()
            }
        }
    }

    override fun trim(file: File, skip: Long, frames: Long) {
        val audio = files.read(file)
        // Like the real one it doesn't judge: a wrong trim gives wrong audio.
        val from = (skip.toInt() * audio.channels).coerceIn(0, audio.interleaved.size)
        val to = (from + frames.toInt() * audio.channels).coerceAtMost(audio.interleaved.size)
        files.write(file, RawPcmFiles.Audio(audio.channels, audio.sampleRate, audio.interleaved.copyOfRange(from, to)))
    }

    private companion object {
        const val PACKET = 960
    }
}
