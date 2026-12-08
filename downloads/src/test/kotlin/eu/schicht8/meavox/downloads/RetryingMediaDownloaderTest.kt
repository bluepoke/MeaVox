// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.port.MediaDownloader
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A preview goes on after a connection that broke (#62), as there is no job that tries again later. */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryingMediaDownloaderTest {
    @TempDir
    lateinit var directory: File

    private val server = FakeMediaServer()
    private val part by lazy { File(directory, "audio") }
    private val song = "0123456789".repeat(1_000)

    @AfterEach
    fun stop() = server.close()

    private suspend fun download() =
        RetryingMediaDownloader(HttpMediaDownloader()).download(ResolvedMedia(server.urlOf("/song"), "key", videoUri = null), AudioFile(part.path))

    @Test
    fun `after a connection that broke it continues where it stopped`() = runTest {
        server.serve("/song", song)
        server.breakOff("/song", times = 2)

        download()

        assertEquals(song, part.readText())
        assertEquals(3, server.requests.size)
    }

    @Test
    fun `it gives up after five tries that got nothing, over some 15 seconds`() = runTest {
        server.serve("/song", song)
        server.refuse("/song", 503)

        assertEquals(FailureKind.ServerBusy, assertFailsWith<MediaUnavailable> { download() }.reason.kind)
        assertEquals(5, server.requests.size)
        assertEquals(15_000, currentTime)
    }

    @Test
    fun `a connection that breaks again and again doesn't matter as long as something arrives`() = runTest {
        // Not through the server: whether an answer that ends early counts as an error depends on the JDK.
        var tries = 0L
        val breaking = object : MediaDownloader {
            override suspend fun download(media: ResolvedMedia, into: AudioFile, beforeRequest: () -> Unit, onProgress: (Long, Long?) -> Unit) {
                onProgress(++tries, 9)
                if (tries < 9) throw MediaUnavailable(FailureReason(FailureKind.ConnectionBroke), retryable = true)
            }
        }

        RetryingMediaDownloader(breaking).download(ResolvedMedia("uri", "key", videoUri = null), AudioFile(part.path))

        assertEquals(9, tries)
        assertEquals(8_000, currentTime) // a second each, as the pauses start over too
    }

    @Test
    fun `an expired link isn't tried again, nor what won't work later either`() = runTest {
        for (status in listOf(403, 404)) {
            server.recover()
            server.refuse("/song", status)

            assertFailsWith<MediaUnavailable> { download() }
            assertEquals(1, server.requests.size)
        }
    }
}
