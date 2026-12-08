// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

/** Seam 4 of #30: the preview of an HLS song plays while its segments still arrive. */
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

    @Test
    fun aSongPlaysToItsEndWhileItArrives() {
        val song = hlsSong(dir, seconds = 20, segmentSeconds = 5, gain = 0.02)
        val segmentsAtStart = CompletableFuture<Int>()
        val endedAt = CompletableFuture<Int>()
        var arrived = 0
        val player = MediaPlayer()
        try {
            player.setOnPreparedListener {
                segmentsAtStart.complete(arrived)
                it.start()
            }
            player.setOnCompletionListener { endedAt.complete(it.currentPosition) }
            player.setOnErrorListener { _, what, extra -> endedAt.completeExceptionally(IOException("$what $extra")) }
            player.setDataSource(growing)
            player.prepareAsync()
            thread {
                for (segment in listOf(song.init) + song.segments) {
                    file.appendBytes(segment)
                    arrived++
                    Thread.sleep(1_000)
                }
                growing.complete()
            }

            assertTrue("${endedAt.get(45, SECONDS)} ms played", endedAt.get() in 19_000..21_000)
            assertTrue("started with ${segmentsAtStart.get()} of 5", segmentsAtStart.get() < 5)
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

        assertEquals(-1, read.get(5, SECONDS))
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

        waiting.get(5, SECONDS)
    }
}
