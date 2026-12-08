// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.port.ExportFormat
import eu.schicht8.meavox.core.port.StemFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/** The preview of a song plays while it still arrives, in each format the Sources serve (#30, #62). */
@RunWith(AndroidJUnit4::class)
class GrowingFileTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "growing-test").apply { mkdirs() }
    private val file = File(dir, "song")
    private val growing = GrowingFile(file)

    @After
    fun cleanUp() {
        growing.close()
        dir.deleteRecursively()
    }

    /** As SoundCloud serves it over HLS, and much like YouTube's M4A, which is fragmented too. */
    @Test
    fun fragmentedM4aPlaysToItsEndWhileItArrives() =
        assertPlaysWhileItArrives(File(dir, "whole").also(hlsSong(dir, SONG_SECONDS, segmentSeconds = 5, gain = GAIN)::writeTo))

    /** As YouTube serves most songs. */
    @Test
    fun webmOpusPlaysToItsEndWhileItArrives() {
        val whole = File(dir, "whole")
        LossyFiles.writer(whole, StemFormat.Opus, 2, 48_000, 160_000).use { writer ->
            val frames = SONG_SECONDS * 48_000
            writer.write(FloatArray(2 * frames) { tone(it / 2, 48_000) }, frames)
            writer.finish()
        }
        assertPlaysWhileItArrives(whole)
    }

    /** As Bandcamp serves its songs. */
    @Test
    fun mp3PlaysToItsEndWhileItArrives() {
        val whole = File(dir, "whole")
        writeMp3(whole, 44_100, SONG_SECONDS * 44_100, ExportFormat.Mp3.Bitrate.Cbr320) { tone(it, 44_100) }
        assertPlaysWhileItArrives(whole)
    }

    private fun tone(frame: Int, rate: Int) = (GAIN * sin(2 * PI * 440 * frame / rate)).toFloat()

    /** [whole] arrives in five pieces, one a second. */
    private fun assertPlaysWhileItArrives(whole: File) {
        val bytes = whole.readBytes()
        val arrivedAtStart = CompletableFuture<Int>()
        val endedAt = CompletableFuture<Int>()
        var arrived = 0
        val player = MediaPlayer()
        try {
            player.setOnPreparedListener {
                arrivedAtStart.complete(arrived)
                it.start()
            }
            player.setOnCompletionListener { endedAt.complete(it.currentPosition) }
            player.setOnErrorListener { _, what, extra -> endedAt.completeExceptionally(IOException("$what $extra")) }
            player.setDataSource(growing)
            player.prepareAsync()
            thread {
                for (piece in bytes.toList().chunked(bytes.size / 5 + 1)) {
                    file.appendBytes(piece.toByteArray())
                    arrived++
                    Thread.sleep(1_000)
                }
                growing.complete()
            }

            assertTrue("${endedAt.get(45, TimeUnit.SECONDS)} ms played", endedAt.get() in (SONG_SECONDS - 1) * 1_000..(SONG_SECONDS + 1) * 1_000)
            assertTrue("started with ${arrivedAtStart.get()} of 5", arrivedAtStart.get() < 5)
        } finally {
            growing.close()
            player.release()
        }
    }

    @Test
    fun closingEndsAReadThatWaits() {
        val read = CompletableFuture.supplyAsync { growing.readAt(0, ByteArray(10), 0, 10) }
        Thread.sleep(200)

        growing.close()

        assertEquals(-1, read.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun whatIsThereCanBeReadAfterAFailureButNotMore() {
        file.writeText("01234")
        growing.failed()

        assertEquals(2, growing.readAt(3, ByteArray(10), 0, 10))
        assertThrows(IOException::class.java) { growing.readAt(5, ByteArray(10), 0, 10) }
    }

    @Test
    fun theWriterWaitsWhileItIsFarAhead() {
        file.writeText("0123456789")
        val waiting = CompletableFuture.runAsync { growing.awaitDemand(bytes = 4) }
        Thread.sleep(200)
        assertTrue("waits", !waiting.isDone)

        growing.readAt(0, ByteArray(6), 0, 6)

        waiting.get(5, TimeUnit.SECONDS)
    }

    private companion object {
        const val SONG_SECONDS = 20
        const val GAIN = 0.02
    }
}
