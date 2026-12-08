// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.model.SourceId
import eu.schicht8.meavox.core.model.TrackId
import eu.schicht8.meavox.core.port.MediaDelivery
import eu.schicht8.meavox.core.port.MediaUnavailable
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SoundCloud as a Source, through NewPipeExtractor, against made-up answers of SoundCloud. */
class SoundCloudSourceTest {
    private val soundcloud = NewPipeSources.create(Locale.US).first { it.id == SourceId("soundcloud") }
    private val web = FakeSoundCloud()

    @BeforeEach
    fun answerRequests() = NewPipe.init(NoticingDownloader(web))

    @Test
    fun `a search finds songs, identified by SoundCloud's own ID`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"), Song(102, "cover/rolling"))

        val results = soundcloud.search("Rolling")

        assertEquals(listOf("101", "102"), results.map { it.id.sourceTrackId })
        assertEquals(TrackId(SourceId("soundcloud"), "101"), results.first().id)
        assertEquals("adele/rolling", results.first().title)
        assertEquals(228_000L, results.first().durationMs)
        assertTrue(web.requests.any { "/search/tracks?" in it }, "only songs are searched")
    }

    @Test
    fun `songs that can't be downloaded are not found - Go+, blocked, or only with DRM`() = runTest {
        web.songs = listOf(
            Song(1, "adele/go-plus", policy = "SNIP"),
            Song(2, "adele/blocked-here", policy = "BLOCK"),
            Song(3, "adele/drm-only", protocol = "ctr-encrypted-hls"),
            Song(4, "cover/free", policy = "ALLOW"),
            Song(5, "cover/with-ads", policy = "MONETIZE"),
        )

        assertEquals(listOf("4", "5"), soundcloud.search("Rolling").map { it.id.sourceTrackId })
    }

    @Test
    fun `where many songs can't be downloaded, the search goes on until it found enough`() = runTest {
        // Every third one can be downloaded.
        web.songs = (1..100).map { Song(it, "someone/song-$it", policy = if (it % 3 == 0) "ALLOW" else "SNIP") }

        val results = soundcloud.search("Rolling").map { it.id.sourceTrackId }

        assertEquals(listOf("3", "6", "9", "12", "15", "18", "21", "24", "27", "30"), results)
        assertEquals(3, web.requests.count { "/search/tracks?" in it })
    }

    @Test
    fun `a search for a song that is only on Go+ ends after a few pages, without a result`() = runTest {
        web.songs = (1..100).map { Song(it, "someone/song-$it", policy = "SNIP") }

        assertEquals(emptyList(), soundcloud.search("Rolling"))
        assertEquals(5, web.requests.count { "/search/tracks?" in it })
    }

    @Test
    fun `what was found stays when the connection breaks while the search goes on`() = runTest {
        web.songs = (1..20).map { Song(it, "someone/song-$it", policy = if (it % 2 == 0) "ALLOW" else "SNIP") }
        web.unreachable = { "offset=10" in it }

        assertEquals(listOf("2", "4", "6", "8", "10"), soundcloud.search("Rolling").map { it.id.sourceTrackId })
    }

    @Test
    fun `a search answer that says nothing about the songs fails rather than offering all of them`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))
        web.garbled = { "/search/tracks?" in it }

        assertEquals(FailureKind.ServiceChanged, assertFailsWith<MediaUnavailable> { soundcloud.search("Rolling") }.reason.kind)
    }

    @Test
    fun `a search without a match finds nothing, which is no failure`() = runTest {
        assertEquals(emptyList(), soundcloud.search("asdfghjkl"))
    }

    @Test
    fun `a song resolves to its best HLS playlist`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))

        val media = soundcloud.resolve("101")

        assertEquals("https://playback.example/101/aac_160k/playlist.m3u8", media.audioUri)
        assertEquals(MediaDelivery.Hls, media.audioDelivery)
    }

    @Test
    fun `a connection that breaks while a song is resolved is worth another try`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))
        web.unreachable = { "w.soundcloud.com" in it }

        val failure = assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }

        assertEquals(FailureKind.ServiceUnreachable, failure.reason.kind)
        assertTrue(failure.retryable)
    }

    @Test
    fun `a connection that breaks for the best stream doesn't give another one, which would start the download over`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))
        web.unreachable = { "/media/101/aac_160k" in it }

        val failure = assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }

        assertEquals(FailureKind.ServiceUnreachable, failure.reason.kind)
        assertTrue(failure.retryable)
    }

    @Test
    fun `a connection that breaks for every stream is worth another try`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))
        web.unreachable = { "/media/" in it }

        assertTrue(assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }.retryable)
    }

    @TestFactory
    fun `a busy SoundCloud is worth another try, whatever it is asked`(): List<DynamicTest> =
        listOf("w.soundcloud.com", "api-v2.soundcloud.com/resolve", "/media/").map { request ->
            DynamicTest.dynamicTest(request) {
                runTest {
                    web.songs = listOf(Song(101, "adele/rolling"))
                    web.busy = { request in it }

                    val failure = assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }

                    assertEquals(FailureReason(FailureKind.ServerBusy, "503", "SoundCloud"), failure.reason)
                    assertTrue(failure.retryable)
                }
            }
        }

    @Test
    fun `an answer that can't be read is not worth another try`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling"))
        web.garbled = { "api-v2.soundcloud.com/resolve" in it }

        val failure = assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }

        assertEquals(FailureKind.ServiceChanged, failure.reason.kind)
        assertFalse(failure.retryable)
    }

    @Test
    fun `a Go+ song is not available`() = runTest {
        web.songs = listOf(Song(101, "adele/rolling", policy = "SNIP"))

        val failure = assertFailsWith<MediaUnavailable> { soundcloud.resolve("101") }

        assertEquals(FailureKind.TrackUnavailable, failure.reason.kind)
        assertFalse(failure.retryable)
    }

    private class Song(val id: Int, val path: String, val policy: String = "MONETIZE", val protocol: String = "hls") {
        val url = "https://soundcloud.com/$path"

        val json = """{"kind":"track","id":$id,"title":"$path","duration":228000,"permalink_url":"$url","policy":"$policy",
            "streamable":true,"sharing":"public","genre":"Pop","license":"all-rights-reserved","tag_list":"","description":"",
            "created_at":"2011-01-01T00:00:00Z","artwork_url":"https://i1.sndcdn.com/artworks-$id-large.jpg",
            "user":{"username":"someone","permalink_url":"https://soundcloud.com/someone","avatar_url":"https://i1.sndcdn.com/a-large.jpg"},
            "media":{"transcodings":[${listOf("aac_96k", "aac_160k").joinToString { transcoding(it) }}]}}"""

        private fun transcoding(preset: String) =
            """{"url":"https://api-v2.soundcloud.com/media/$id/$preset","preset":"$preset","format":{"protocol":"$protocol","mime_type":"audio/mp4"}}"""
    }

    /** The answers of SoundCloud's site and APIs that the extractor asks for. */
    private class FakeSoundCloud : Downloader() {
        var songs = emptyList<Song>()

        /** The URLs at which the connection breaks. */
        var unreachable: (String) -> Boolean = { false }

        /** The URLs answered with status 503. */
        var busy: (String) -> Boolean = { false }

        /** The URLs answered with something else than JSON. */
        var garbled: (String) -> Boolean = { false }
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())

        override fun execute(request: Request): Response {
            val url = java.net.URLDecoder.decode(request.url(), Charsets.UTF_8)
            requests += url
            if (unreachable(url)) throw IOException("connection reset")
            if (busy(url)) return Response(503, "Service Unavailable", emptyMap(), """{"error":"busy"}""", request.url())
            val body = when {
                garbled(url) -> "<html>"
                url == "https://soundcloud.com" -> """<html><script src="https://a-v2.sndcdn.com/assets/0.js"></script></html>"""
                url.endsWith("/assets/0.js") -> """x={a:1,client_id:"made-up"}"""
                "/search/tracks?" in url -> {
                    val page = songs.drop(url.substringAfter("offset=").toInt()).take(10)
                    """{"collection":[${page.joinToString { it.json }}],"total_results":${songs.size}}"""
                }
                "api-widget.soundcloud.com/resolve" in url -> """{"id":${songs.first { it.url in url }.id}}"""
                "w.soundcloud.com/player" in url -> """<html><head><link rel="canonical" href="${songs.first { url.endsWith("/${it.id}") }.url}"></head></html>"""
                "api-v2.soundcloud.com/resolve" in url -> songs.first { it.url in url }.json
                "api-v2.soundcloud.com/media/" in url -> """{"url":"https://playback.example/${url.substringAfter("/media/").substringBefore('?')}/playlist.m3u8"}"""
                else -> """{"collection":[]}""" // related songs
            }
            return Response(200, "OK", emptyMap(), body, request.url())
        }
    }
}
