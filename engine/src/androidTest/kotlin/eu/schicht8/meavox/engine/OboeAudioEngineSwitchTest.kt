// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.port.LoadId
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * Switching the Backing Audio (#60) through the whole Audio Engine, on the device's real output: files are
 * decoded while others play. The files are silent; what is heard at the changeover is [BackingSwitchTest]'s.
 */
@RunWith(AndroidJUnit4::class)
class OboeAudioEngineSwitchTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "switch-test").apply { mkdirs() }
    private val engine = OboeAudioEngine(context)
    private var load: LoadId? = null

    @After
    fun cleanUp() {
        engine.endSession()
        load?.let(engine::unload)
        dir.deleteRecursively()
    }

    private fun silence(name: String, rate: Int = RATE): AudioFile {
        val file = File(dir, "$name.flac")
        FlacFiles.writer(file, 2, rate).use { writer ->
            val block = FloatArray(rate * 2)
            repeat(SECONDS) { writer.write(block, rate) }
            writer.finish()
        }
        return AudioFile(file.path)
    }

    /** Plays [audio] in a Session from [fromMs]. */
    private suspend fun play(audio: AudioFile, fromMs: Long) {
        engine.beginSession()
        load = engine.load(audio)
        engine.seekTo(fromMs)
        engine.play()
        withTimeout(5_000) { engine.playback.first { it.playing && it.positionMs > fromMs } }
    }

    @Test
    fun playbackRunsOnWhileTheOtherFileIsDecodedAndTakesOver() = runBlocking {
        val original = silence("original")
        val instrumental = silence("instrumental")
        val vocalStem = silence("vocals")
        val from = SECONDS * 1_000L - 60_000
        play(original, from)
        var stopped = false
        val watch = launch { engine.playback.collect { if (!it.playing) stopped = true } }
        val startedAt = SystemClock.elapsedRealtime()
        val startPosition = engine.playback.value.positionMs

        // There and back, with and without a Guide Vocal, as the Session does.
        assertTrue(withTimeout(20_000) { engine.switchTo(instrumental, vocalStem) })
        assertEquals(instrumental, engine.playback.value.loaded)
        assertTrue(withTimeout(20_000) { engine.switchTo(original) })
        assertEquals(original, engine.playback.value.loaded)

        delay(500)
        val played = engine.playback.value.positionMs - startPosition
        val passed = SystemClock.elapsedRealtime() - startedAt
        watch.cancelAndJoin()
        assertFalse("playback stopped", stopped)
        // A pause would leave it behind; the device's buffers only make it a little uneven.
        assertTrue("played $played ms in $passed ms", abs(played - passed) < 150)
    }

    @Test
    fun aCancelledSwitchLeavesOneOfThemLoadedAndTheNextOneWorks() = runBlocking {
        val original = silence("original")
        val instrumental = silence("instrumental")
        play(original, 10_000)

        // Cancelled before it begins, while it decodes, and around the changeover.
        for (afterMs in listOf(0L, 20L, 100L, 200L, 300L, 500L)) {
            val before = engine.playback.value.loaded
            val other = if (before == original) instrumental else original
            val switching = async { engine.switchTo(other) }
            delay(afterMs)
            switching.cancelAndJoin()

            assertTrue("after $afterMs ms", engine.playback.value.loaded in listOf(before, other))
            assertTrue("after $afterMs ms", engine.playback.value.playing)
        }
        val last = if (engine.playback.value.loaded == original) instrumental else original
        assertTrue(withTimeout(20_000) { engine.switchTo(last) })
        assertEquals(last, engine.playback.value.loaded)
        assertEquals(SECONDS * 1_000L, withTimeout(20_000) { engine.playback.first { it.bufferedMs == it.durationMs } }.durationMs)
    }

    @Test
    fun whatCantTakeOverLeavesTheOtherPlaying() = runBlocking {
        val original = silence("original")
        play(original, 10_000)

        assertFalse(engine.switchTo(silence("other-rate", rate = 44_100)))
        assertFalse(engine.switchTo(AudioFile(File(dir, "missing").path)))

        assertEquals(original, engine.playback.value.loaded)
        assertTrue(engine.playback.value.playing)
    }

    @Test
    fun unloadingDuringASwitchEndsIt() = runBlocking {
        val original = silence("original")
        play(original, SECONDS * 1_000L - 10_000)
        val switching = async { engine.switchTo(silence("instrumental")) }
        delay(50)

        engine.unload(checkNotNull(load))

        assertFalse(withTimeout(5_000) { switching.await() })
        assertEquals(null, withTimeout(5_000) { engine.playback.first { it.loaded == null } }.loaded)
    }

    private companion object {
        const val RATE = 48_000
        const val SECONDS = 180
    }
}
