// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Seam 2 of #60: switching the Backing Audio during free playback, on the native PlaybackEngine without
 * device streams, asserted on the PCM it plays. The two Backing Audios are the same tone, loud and quiet, so
 * a gap, a click or a changeover at another frame shows.
 */
@RunWith(AndroidJUnit4::class)
class BackingSwitchTest {
    private val handle = NativePlayback.createHeadless()

    @After
    fun destroy() {
        NativePlayback.destroyHeadless(handle)
    }

    private fun loud(frame: Int) = 0.5f * tone(frame)
    private fun quiet(frame: Int) = 0.2f * tone(frame)

    private fun append(load: Long, from: Int, to: Int, sample: (Int) -> Float) =
        NativePlayback.appendLoad(handle, load, FloatArray((to - from) * 2) { sample(from + it / 2) }, to - from)

    private fun load(seconds: Int = SECONDS, sample: (Int) -> Float = ::loud): Long {
        val load = NativePlayback.beginLoad(handle, 2, RATE, seconds.toLong() * RATE)
        append(load, 0, seconds * RATE, sample)
        NativePlayback.endLoad(handle, load)
        return load
    }

    private fun beginSwitch(withGuide: Boolean = false) = NativePlayback.beginSwitch(handle, 2, RATE, SECONDS.toLong() * RATE, withGuide)

    /** Begins a switch to [sample], decoded whole. */
    private fun switchTo(sample: (Int) -> Float = ::quiet): Long {
        val load = beginSwitch()
        append(load, 0, SECONDS * RATE, sample)
        NativePlayback.endLoad(handle, load)
        return load
    }

    private fun playFrom(frame: Int) {
        NativePlayback.seekTo(handle, frame.toLong())
        assertTrue(NativePlayback.play(handle))
    }

    /** Runs the audio callback for [frames], in bursts as a device asks for them; the left channel. */
    private fun render(frames: Int): FloatArray {
        val out = FloatArray(frames)
        val burst = FloatArray(BURST * 2)
        var done = 0
        while (done < frames) {
            val n = minOf(BURST, frames - done)
            NativePlayback.renderHeadless(handle, burst, n)
            for (i in 0 until n) out[done + i] = burst[i * 2]
            done += n
        }
        return out
    }

    private fun assertPlays(what: String, sample: (Int) -> Float, out: FloatArray, from: Int, range: IntRange = out.indices) {
        val wrong = range.firstOrNull { abs(sample(from + it) - out[it]) > 1e-6f }
        assertEquals("first frame that isn't the $what", null, wrong)
    }

    private fun largestStep(out: FloatArray, range: IntRange = 1 until out.size) = range.maxOf { abs(out[it] - out[it - 1]) }

    private fun assertNoClick(out: FloatArray) {
        // The loud tone moves at most 0.029 a frame.
        val step = largestStep(out)
        assertTrue("largest step $step", step < 0.035f)
    }

    @Test
    fun theOtherBackingAudioTakesOverAtTheSameFrameWithoutAGapOrAClick() {
        load()
        playFrom(RATE)
        val before = render(RATE / 2)
        val next = switchTo()

        val out = before + render(RATE)

        assertPlays("old Backing Audio", ::loud, out, RATE, 0 until RATE / 2)
        assertPlays("new Backing Audio", ::quiet, out, RATE, RATE until out.size)
        assertNoClick(out)
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
        assertEquals(RATE + out.size.toLong(), NativePlayback.positionFrames(handle))
        assertPlays("new Backing Audio", ::quiet, render(RATE / 2), RATE + out.size)
    }

    @Test
    fun theOldOnePlaysOnUntilTheOtherIsDecodedAtThePosition() {
        load()
        playFrom(3 * RATE)
        val next = beginSwitch()
        append(next, 0, 3 * RATE, ::quiet) // up to where playback was, but not beyond

        val waiting = render(RATE)

        assertPlays("old Backing Audio", ::loud, waiting, 3 * RATE)
        assertEquals(NativePlayback.SWITCH_PENDING, NativePlayback.finishSwitch(handle, next))
        append(next, 3 * RATE, SECONDS * RATE, ::quiet)
        NativePlayback.endLoad(handle, next)
        val out = waiting + render(RATE)
        assertPlays("new Backing Audio", ::quiet, out, 3 * RATE, RATE + RATE / 2 until out.size)
        assertNoClick(out)
    }

    @Test
    fun theOldAudioIsFreedOnceTheOtherPlays() {
        val old = load()
        playFrom(0)
        val next = switchTo()
        render(RATE)
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))

        assertEquals(next, NativePlayback.audibleLoad(handle))
        assertFalse(append(old, 0, 10, ::loud))
        assertEquals(NativePlayback.SWITCH_GONE, NativePlayback.finishSwitch(handle, old))
        // Discarding it late must not touch the one that plays.
        NativePlayback.discardLoad(handle, old)
        assertPlays("new Backing Audio", ::quiet, render(RATE / 2), RATE)
    }

    @Test
    fun itTakesOverWhileItsEndIsStillBeingDecoded() {
        load()
        playFrom(0)
        val next = beginSwitch()
        append(next, 0, 2 * RATE, ::quiet)
        render(RATE / 2)
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))

        assertTrue(append(next, 2 * RATE, SECONDS * RATE, ::quiet))
        NativePlayback.endLoad(handle, next)

        assertPlays("new Backing Audio", ::quiet, render(3 * RATE), RATE / 2)
    }

    @Test
    fun shortlyBeforeTheEndItStillChangesOver() {
        load()
        val from = SECONDS * RATE - RATE / 2
        playFrom(from)
        switchTo()

        val out = render(RATE / 2)

        assertPlays("new Backing Audio", ::quiet, out, from, RATE * 2 / 5 until out.size)
        assertNoClick(out)
    }

    @Test
    fun inTheLastMomentsTheSongEndsOnTheOldOneAndTheOtherIsLoadedAfterIt() {
        load()
        val from = SECONDS * RATE - RATE / 20
        playFrom(from)
        val next = switchTo()

        assertPlays("old Backing Audio", ::loud, render(RATE / 20), from)
        render(BURST * 2)

        assertEquals(NativePlayback.IDLE, NativePlayback.transport(handle))
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun aTransposedSwitchRunsOnWithoutAGap() {
        load()
        NativePlayback.setTranspose(handle, 3)
        playFrom(RATE)
        val unswitched = render(3 * RATE)
        playFrom(RATE)
        val before = render(RATE)
        val next = switchTo()

        val out = before + render(2 * RATE)

        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
        // After the stretcher has settled, every 10 ms sound like one or the other tone, or between them.
        val levels = (RATE / 5 until out.size - RATE / 100 step RATE / 100).map { rms(out, it, it + RATE / 100) }
        assertTrue("quietest ${levels.min()}", levels.min() > 0.6 * 0.2 / sqrt(2.0))
        assertEquals(0.2 / sqrt(2.0), rms(out, 2 * RATE, 3 * RATE), 0.01)
        // No step larger than the stretched loud tone makes by itself.
        val around = RATE until 2 * RATE
        val step = largestStep(out, around)
        val usual = largestStep(unswitched, around)
        assertTrue("largest step $step, without a switch $usual", step <= usual * 1.05f)
        assertEquals(4L * RATE, NativePlayback.positionFrames(handle))
    }

    @Test
    fun thePracticeLoopRunsOnAcrossTheSwitch() {
        load()
        val a = RATE
        val b = 2 * RATE
        NativePlayback.setPracticeLoop(handle, 1_000, 2_000)
        // The changeover falls on the wrap from B to A, then well before it.
        for (beforeEnd in listOf(RATE / 10, RATE / 2)) {
            playFrom(b - beforeEnd)
            val next = switchTo(if (beforeEnd == RATE / 10) ::quiet else ::loud)
            val out = render(beforeEnd + (b - a))

            assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
            assertNoClick(out)
            assertEquals(a.toLong(), NativePlayback.positionFrames(handle) % b)
        }
    }

    @Test
    fun itWaitsForTheWholePracticeLoop() {
        load()
        NativePlayback.setPracticeLoop(handle, 1_000, 5_000)
        playFrom(RATE)
        val next = beginSwitch()
        append(next, 0, 4 * RATE, ::quiet)

        render(RATE / 2)
        assertEquals(NativePlayback.SWITCH_PENDING, NativePlayback.finishSwitch(handle, next))
        append(next, 4 * RATE, 5 * RATE, ::quiet)
        render(RATE / 2)

        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun itsGuideVocalComesWithIt() {
        load()
        NativePlayback.setGuideLevel(handle, 0.5f)
        playFrom(0)
        val next = beginSwitch(withGuide = true)
        append(next, 0, SECONDS * RATE, ::quiet)
        NativePlayback.endLoad(handle, next)
        // Without its Guide Vocal, it isn't ready.
        render(RATE / 2)
        assertEquals(NativePlayback.SWITCH_PENDING, NativePlayback.finishSwitch(handle, next))

        assertTrue(NativePlayback.beginGuideLoad(handle, next, 2, RATE))
        NativePlayback.appendGuideLoad(handle, next, FloatArray(SECONDS * RATE * 2) { quiet(it / 2) }, SECONDS * RATE)
        NativePlayback.endGuideLoad(handle, next)
        val out = render(RATE)

        assertPlays("new Backing Audio with its Guide Vocal", { 1.5f * quiet(it) }, out, RATE / 2, RATE / 2 until out.size)
        assertNoClick(out)
    }

    @Test
    fun aCancelledSwitchLeavesTheOldOnePlaying() {
        load()
        playFrom(0)
        val next = beginSwitch()
        append(next, 0, RATE / 2, ::quiet)
        render(BURST)

        assertTrue(NativePlayback.cancelSwitch(handle, next))

        assertFalse(append(next, RATE / 2, RATE, ::quiet))
        assertEquals(NativePlayback.SWITCH_GONE, NativePlayback.finishSwitch(handle, next))
        assertPlays("old Backing Audio", ::loud, render(RATE), BURST)
    }

    @Test
    fun oncePlaybackChangesOverItCanNoLongerBeCancelled() {
        load()
        playFrom(0)
        val next = switchTo()
        render(BURST)

        assertFalse(NativePlayback.cancelSwitch(handle, next))

        render(RATE)
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun whilePausedItChangesOverSilentlyAtThePosition() {
        load()
        playFrom(2 * RATE)
        NativePlayback.pause(handle)
        val next = switchTo()

        assertEquals(0.0, rms(render(BURST * 2), 0, BURST * 2), 0.0)

        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
        assertTrue(NativePlayback.play(handle))
        assertPlays("new Backing Audio", ::quiet, render(RATE), 2 * RATE)
    }

    @Test
    fun aSeekDuringTheChangeoverLandsOnTheNewOne() {
        load()
        playFrom(0)
        val next = switchTo()
        render(BURST * 4)

        NativePlayback.seekTo(handle, 3L * RATE)

        assertPlays("new Backing Audio", ::quiet, render(RATE), 3 * RATE)
        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun aSeekToWhereOnlyTheOldOneIsDecodedPlaysTheOldOne() {
        load()
        playFrom(0)
        val next = beginSwitch()
        append(next, 0, RATE, ::quiet)

        NativePlayback.seekTo(handle, 4L * RATE)

        assertPlays("old Backing Audio", ::loud, render(RATE), 4 * RATE)
        assertEquals(NativePlayback.SWITCH_PENDING, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun aRecordingIsNeverSwitchedUnder() {
        load()
        NativePlayback.setSessionMode(handle, true)
        assertTrue(NativePlayback.enableInput(handle))
        assertTrue(NativePlayback.startRecording(handle, 0, 0))
        val next = switchTo()

        assertPlays("old Backing Audio", ::loud, render(RATE), 0)

        assertEquals(NativePlayback.SWITCH_PENDING, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun itTakesOverWhenTheOldOneIsNotDecodedThatFarItself() {
        val old = NativePlayback.beginLoad(handle, 2, RATE, SECONDS.toLong() * RATE)
        append(old, 0, RATE, ::loud)
        playFrom(3 * RATE)
        val next = switchTo()

        assertPlays("new Backing Audio", ::quiet, render(RATE), 3 * RATE)

        assertEquals(NativePlayback.SWITCHED, NativePlayback.finishSwitch(handle, next))
    }

    @Test
    fun audioAtAnotherRateCantTakeOver() {
        assertEquals("nothing loaded", 0L, beginSwitch())
        load()

        assertEquals(0L, NativePlayback.beginSwitch(handle, 2, 44_100, 44_100L * SECONDS, false))

        playFrom(0)
        assertPlays("old Backing Audio", ::loud, render(RATE), 0)
    }

    @Test
    fun loadingAnotherSongDropsTheSwitch() {
        load()
        playFrom(0)
        val next = switchTo()
        render(BURST * 4)

        load { 0.1f * tone(it) }

        assertEquals(NativePlayback.SWITCH_GONE, NativePlayback.finishSwitch(handle, next))
        playFrom(0)
        assertPlays("new song", { 0.1f * tone(it) }, render(RATE), 0)
    }

    private companion object {
        const val RATE = 48_000
        const val BURST = 192
        const val SECONDS = 6

        fun tone(frame: Int): Float = sin(2 * PI * 440 * frame / RATE).toFloat()

        fun rms(out: FloatArray, from: Int, to: Int): Double = sqrt((from until to).sumOf { out[it].toDouble() * out[it] } / (to - from))
    }
}
