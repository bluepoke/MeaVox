// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.port.LoudnessMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * The Audio Engine's loudness measurement ([LoudnessMeter], #44) on the native `IntegratedLoudness`, after
 * ITU-R BS.1770 / EBU R128. Only the asked span is decoded ([AudioDecoder]) and measured, so one late in
 * a long song takes no longer than one at its start (#47).
 */
class NativeLoudnessMeter : LoudnessMeter {
    override suspend fun integratedLoudness(audio: AudioFile, fromFrame: Long, toFrame: Long): Float? =
        runInterruptible(Dispatchers.IO) {
            val sink = SpanSink(toFrame - fromFrame)
            try {
                try {
                    AudioDecoder.decode(audio.path, sink, startFrame = fromFrame)
                } catch (_: SpanPassed) {
                    // Everything in the span is measured.
                }
                sink.integrated()
            } finally {
                sink.release()
            }
        }

    /** Feeds the first [length] decoded frames to a native meter, made at the decoded rate. */
    private class SpanSink(private val length: Long) : AudioDecoder.Sink {
        private var handle = 0L
        private var channels = 1
        private var decoded = 0L

        override fun begin(channels: Int, sampleRate: Int, estimatedFrames: Long) {
            this.channels = channels
            handle = NativeLoudness.create(sampleRate)
        }

        override fun append(interleaved: FloatArray, frames: Int) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("measuring cancelled")
            val count = (length - decoded).coerceIn(0, frames.toLong()).toInt()
            if (count > 0) NativeLoudness.add(handle, interleaved, 0, count, channels)
            decoded += frames
            if (decoded >= length) throw SpanPassed()
        }

        /** The loudness measured, null if none. */
        fun integrated(): Float? =
            if (handle == 0L) null else NativeLoudness.integrated(handle).takeUnless { it.isNaN() }?.toFloat()

        fun release() {
            if (handle != 0L) NativeLoudness.release(handle)
            handle = 0L
        }
    }

    /** Ends decoding early: the span is passed. */
    private class SpanPassed : RuntimeException()
}
