// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.port.MediaDelivery
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HlsDownloadTest {
    @TempDir
    lateinit var directory: File

    private val server = FakeMediaServer()
    private val part by lazy { File(directory, "download-1.part") }

    @AfterEach
    fun stop() = server.close()

    private fun hls(path: String) = ResolvedMedia(server.urlOf(path), "M4A-160-aac_160k", videoUri = null, audioDelivery = MediaDelivery.Hls)

    private suspend fun download(path: String = "/song/playlist.m3u8", onProgress: (Long, Long?) -> Unit = { _, _ -> }) =
        HttpMediaDownloader().download(hls(path), AudioFile(part.path), onProgress = onProgress)

    private suspend fun failure(path: String = "/song/playlist.m3u8"): MediaUnavailable = assertFailsWith { download(path) }

    /** A song in three segments with an init segment, as SoundCloud serves it, under links starting with [at]. */
    private fun serveSong(at: String = "/song") {
        server.serve(
            "$at/playlist.m3u8",
            """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:10
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXT-X-MAP:URI="init.mp4?Signature=a,b"
            #EXTINF:9.9846,
            data001.m4s
            #EXTINF:9.9846,
            data002.m4s
            #EXTINF:4.2,
            data003.m4s
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        server.serve("$at/init.mp4", "[init]")
        server.serve("$at/data001.m4s", "[one]")
        server.serve("$at/data002.m4s", "[two]")
        server.serve("$at/data003.m4s", "[three]")
    }

    @Test
    fun `the init segment and the media segments become one file, in order`() = runTest {
        serveSong()

        download()

        assertEquals("[init][one][two][three]", part.readText())
    }

    @Test
    fun `of a master playlist the best variant is downloaded`() = runTest {
        serveSong()
        server.serve(
            "/master.m3u8",
            """
            #EXTM3U
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=90000,BANDWIDTH=96000,CODECS="mp4a.40.2,x"
            low/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2"
            song/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.5"
            lowest/playlist.m3u8
            """.trimIndent(),
        )

        download("/master.m3u8")

        assertEquals("[init][one][two][three]", part.readText())
    }

    @Test
    fun `a download that broke off within a segment continues with that segment`() = runTest {
        serveSong()
        server.breakOff("/song/data002.m4s")
        assertTrue(failure().retryable)
        server.recover()

        download()

        assertEquals("[init][one][two][three]", part.readText())
        assertEquals(listOf("/song/playlist.m3u8", "/song/data002.m4s", "/song/data003.m4s"), server.requests)
    }

    @Test
    fun `an expired segment link asks for a new one, and the download continues with that segment under the new links`() = runTest {
        serveSong()
        server.refuse("/song/data003.m4s", 403)
        val expired = failure()
        server.recover()
        serveSong(at = "/resolved-again")

        download("/resolved-again/playlist.m3u8")

        assertEquals(FailureKind.LinkExpired, expired.reason.kind)
        assertTrue(expired.retryable)
        assertEquals("[init][one][two][three]", part.readText())
        assertEquals(listOf("/resolved-again/playlist.m3u8", "/resolved-again/data003.m4s"), server.requests)
    }

    @Test
    fun `an expired playlist link asks for a new one`() = runTest {
        serveSong()
        server.refuse("/song/playlist.m3u8", 403)

        val expired = failure()

        assertEquals(FailureKind.LinkExpired, expired.reason.kind)
        assertTrue(expired.retryable)
    }

    @Test
    fun `a complete download run again fetches no segment`() = runTest {
        serveSong()
        download()
        server.recover()

        download()

        assertEquals("[init][one][two][three]", part.readText())
        assertEquals(listOf("/song/playlist.m3u8"), server.requests)
    }

    @Test
    fun `a playlist cut into other segments starts the download over`() = runTest {
        serveSong()
        server.breakOff("/song/data002.m4s")
        failure()
        server.recover()
        server.serve(
            "/song/playlist.m3u8",
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:12,\nlong1.m4s\n#EXTINF:12.1692,\nlong2.m4s\n#EXTINF:0.1,\nlong3.m4s\n#EXT-X-ENDLIST",
        )
        server.serve("/song/long1.m4s", "[one, t")
        server.serve("/song/long2.m4s", "wo, thr")
        server.serve("/song/long3.m4s", "ee]")

        download()

        assertEquals("[init][one, two, three]", part.readText())
    }

    @Test
    fun `the progress counts the segments, those of an earlier try included`() = runTest {
        serveSong()
        server.breakOff("/song/data002.m4s")
        val progress = mutableListOf<Pair<Long, Long?>>()
        assertFailsWith<MediaUnavailable> { download { done, total -> progress += done to total } }
        server.recover()

        download { done, total -> progress += done to total }

        // The init segment counts as one: 4 in all.
        assertEquals(listOf<Pair<Long, Long?>>(0L to 4L, 1L to 4L, 2L to 4L, 2L to 4L, 3L to 4L, 4L to 4L), progress)
    }

    @TestFactory
    fun `a playlist whose segments don't simply add up to a file is refused for good`(): List<DynamicTest> = mapOf(
        "encrypted" to "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\"\n#EXTINF:9,\ndata001.m4s\n#EXT-X-ENDLIST",
        "still running" to "#EXTINF:9,\ndata001.m4s",
        "parts of a larger file" to "#EXTINF:9,\n#EXT-X-BYTERANGE:100@0\ndata001.m4s\n#EXT-X-ENDLIST",
        "changing its format" to "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:9,\ndata001.m4s\n#EXT-X-MAP:URI=\"other.mp4\"\n#EXTINF:9,\ndata002.m4s\n#EXT-X-ENDLIST",
        "without segments" to "#EXT-X-ENDLIST",
    ).map { (name, playlist) ->
        DynamicTest.dynamicTest(name) {
            runTest {
                serveSong()
                server.serve("/song/playlist.m3u8", "#EXTM3U\n$playlist")

                val refused = failure()

                assertEquals(FailureKind.NoDownloadableAudio, refused.reason.kind)
                assertFalse(refused.retryable)
                assertFalse(part.exists())
            }
        }
    }

    @Test
    fun `a key that says there is no encryption is no obstacle`() = runTest {
        serveSong()
        server.serve("/song/playlist.m3u8", "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:9,\ndata001.m4s\n#EXT-X-ENDLIST")

        download()

        assertEquals("[one]", part.readText())
    }

    @TestFactory
    fun `an answer that is no playlist, or has links that are none, is tried again later`(): List<DynamicTest> = listOf(
        "<html>Log in to this network</html>",
        "#EXTM3U\n#EXTINF:9,\nnot a link\n#EXT-X-ENDLIST",
        "#EXTM3U\n#EXTINF:9,\nfile:///data/secret\n#EXT-X-ENDLIST",
    ).map { answer ->
        DynamicTest.dynamicTest(answer.lines().getOrElse(2) { answer }) {
            runTest {
                server.serve("/song/playlist.m3u8", answer)

                val unreadable = failure()

                assertEquals(FailureKind.AnswerUnreadable, unreadable.reason.kind)
                assertTrue(unreadable.retryable)
            }
        }
    }

    @Test
    fun `the download can be held between two segments`() = runTest {
        serveSong()
        val held = mutableListOf<String>()

        HttpMediaDownloader().download(hls("/song/playlist.m3u8"), AudioFile(part.path), beforeRequest = { held += part.readText() })

        assertEquals(listOf("", "[init]", "[init][one]", "[init][one][two]"), held)
    }
}
