// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FileDownloadTest {
    @TempDir
    lateinit var directory: File

    private val server = FakeMediaServer()
    private val part by lazy { File(directory, "download-1.part") }

    /** More than the 1 MiB one request asks for. */
    private val song = "0123456789".repeat(150_000)

    @AfterEach
    fun stop() = server.close()

    private suspend fun download() = HttpMediaDownloader().download(ResolvedMedia(server.urlOf("/song"), "WEBMA_OPUS-160-251", videoUri = null), AudioFile(part.path))

    @Test
    fun `a file arrives whole, over several requests`() = runTest {
        server.serve("/song", song)

        download()

        assertEquals(song, part.readText())
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `an interrupted download continues after the bytes it has`() = runTest {
        server.serve("/song", song)
        part.writeText(song.take(1_400_000))

        download()

        assertEquals(song, part.readText())
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `an expired link asks for a new one and leaves the bytes so far`() = runTest {
        server.serve("/song", song)
        part.writeText("01234")
        server.refuse("/song", 403)

        val expired = assertFailsWith<MediaUnavailable> { download() }

        assertEquals(FailureKind.LinkExpired, expired.reason.kind)
        assertTrue(expired.retryable)
        assertEquals("01234", part.readText())
    }
}
