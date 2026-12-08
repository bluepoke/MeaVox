// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.separation

import eu.schicht8.meavox.separation.audio.PcmStream
import eu.schicht8.meavox.separation.dsp.Fft
import java.io.IOException
import kotlin.math.sqrt

/**
 * What an encoded copy of some audio is compared with: the audio's length, and about a second of it near
 * the start and near the end, each where it is loud enough to compare.
 */
internal class AlignmentReference : PcmStream {
    /** [samples] are mono, from the frame [start] on. */
    class Window(val start: Long, val samples: FloatArray)

    var channels = 0
        private set
    var sampleRate = 0
        private set
    var frames = 0L
        private set
    private var first: Window? = null
    private var last: Window? = null
    private var current = FloatArray(WINDOW_FRAMES)

    /** In order; fewer than two if hardly any of the audio is loud enough, or it is very short. */
    val windows: List<Window> get() = listOfNotNull(first, last)

    override fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long) {
        channels = channelCount
        this.sampleRate = sampleRate
    }

    override fun write(interleaved: FloatArray, frames: Int) {
        for (i in 0 until frames) {
            val at = (this.frames % WINDOW_FRAMES).toInt()
            current[at] = mono(interleaved, i, channels)
            this.frames++
            if (at == WINDOW_FRAMES - 1) endWindow()
        }
    }

    private fun endWindow() {
        if (sqrt(current.sumOf { it.toDouble() * it } / WINDOW_FRAMES) < AUDIBLE_RMS) return
        val window = Window(frames - WINDOW_FRAMES, current)
        if (first == null) first = window else last = window
        current = FloatArray(WINDOW_FRAMES)
    }

    companion object {
        const val WINDOW_FRAMES = 48_000

        /** −40 dB: below, a codec's noise could hide where the audio is. */
        private const val AUDIBLE_RMS = 0.01

        fun mono(interleaved: FloatArray, frame: Int, channels: Int): Float {
            var sum = 0f
            for (c in 0 until channels) sum += interleaved[frame * channels + c]
            return sum / channels
        }
    }
}

/** Takes the decoded copy of [reference] and finds the [offset] its audio has. */
internal class AlignmentCheck(private val reference: AlignmentReference, private val onFrames: (Long) -> Unit) : PcmStream {
    private var channels = 0
    private var frames = 0L

    /** For each window the frames it may be found in: from [MIN_OFFSET] before it to [MAX_OFFSET] after it. */
    private val regions = reference.windows.map { FloatArray(it.samples.size + OFFSETS - 1) }

    override fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long) {
        if (channelCount != reference.channels || sampleRate != reference.sampleRate) {
            throw IOException("decodes to $channelCount channels at $sampleRate Hz instead of ${reference.channels} at ${reference.sampleRate} Hz")
        }
        channels = channelCount
    }

    override fun write(interleaved: FloatArray, frames: Int) {
        reference.windows.forEachIndexed { w, window ->
            val from = window.start + MIN_OFFSET - this.frames // the first wanted frame, as an index into this block
            for (i in maxOf(0, from).toInt() until minOf(frames.toLong(), from + regions[w].size).coerceAtLeast(0).toInt()) {
                regions[w][(i - from).toInt()] = AlignmentReference.mono(interleaved, i, channels)
            }
        }
        this.frames += frames
        onFrames(this.frames)
    }

    /**
     * How many frames later than in the reference the audio comes.
     * @throws IOException if that isn't certain, not the same throughout, or the copy isn't complete.
     */
    fun offset(): Long {
        if (reference.windows.size < 2) throw IOException("too quiet or too short to check its alignment")
        val offsets = reference.windows.mapIndexed { w, window -> offset(window.samples, regions[w]) }
        val offset = offsets.first()
        if (offsets.any { it != offset }) throw IOException("its offset changes: $offsets frames")
        if (offset < 0) throw IOException("it starts ${-offset} frames too late")
        if (frames < offset + reference.frames) throw IOException("it decodes to $frames frames, with an offset of $offset, instead of ${reference.frames}")
        return offset.toLong()
    }

    /** Where [samples] correlate best with [copy], normalised for how loud the copy is there. */
    private fun offset(samples: FloatArray, copy: FloatArray): Int {
        val wantedRe = emphasised(samples)
        val wantedIm = DoubleArray(FFT_SIZE)
        val copyRe = emphasised(copy)
        val copyIm = DoubleArray(FFT_SIZE)
        val energyBefore = DoubleArray(copy.size + 1)
        for (i in copy.indices) energyBefore[i + 1] = energyBefore[i] + copyRe[i] * copyRe[i]
        val energy = wantedRe.sumOf { it * it }

        val fft = Fft(FFT_SIZE)
        fft.transform(wantedRe, wantedIm)
        fft.transform(copyRe, copyIm)
        for (k in 0 until FFT_SIZE) {
            val re = copyRe[k] * wantedRe[k] + copyIm[k] * wantedIm[k]
            copyIm[k] = copyIm[k] * wantedRe[k] - copyRe[k] * wantedIm[k]
            copyRe[k] = re
        }
        fft.transform(copyRe, copyIm, inverse = true)

        var best = 0
        var bestCorrelation = 0.0
        for (i in 0 until OFFSETS) {
            val norm = sqrt(energy * (energyBefore[i + samples.size] - energyBefore[i]))
            val correlation = if (norm > 0) copyRe[i] / FFT_SIZE / norm else 0.0
            if (correlation > bestCorrelation) {
                best = i
                bestCorrelation = correlation
            }
        }
        if (bestCorrelation < MIN_CORRELATION) throw IOException("it doesn't match the stem (correlation %.2f)".format(bestCorrelation))
        return best + MIN_OFFSET
    }

    /** The differences between samples: without them, bass makes neighbouring offsets look almost alike. */
    private fun emphasised(samples: FloatArray) =
        DoubleArray(FFT_SIZE) { if (it in 1 until samples.size) (samples[it] - samples[it - 1]).toDouble() else 0.0 }

    companion object {
        /** Negative: a decoder that cuts off more than the encoder's delay must be noticed, not mistaken for a later match. */
        const val MIN_OFFSET = -2_048

        /** Far above what Opus (312 frames) and AAC-LC (about 2,800 with libfdk-aac, decoder included) delay. */
        const val MAX_OFFSET = 6_144
        private const val OFFSETS = MAX_OFFSET - MIN_OFFSET + 1
        private const val FFT_SIZE = 1 shl 16
        private const val MIN_CORRELATION = 0.5
    }
}
