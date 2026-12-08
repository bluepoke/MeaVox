// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.port.MediaDelivery
import eu.schicht8.meavox.core.port.ResolvedMedia
import eu.schicht8.meavox.core.port.SourceCandidate
import eu.schicht8.meavox.downloads.HttpMediaDownloader
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Opt-in smoke test against the real services, because extractors break when services change:
 * `./gradlew :newpipe:test -PliveSources`. Each Source must find a well-known song, resolve it to
 * downloadable audio, recognise a link to it, and serve it as downloads need it: a file's first bytes to
 * a ranged request (how downloads resume), an HLS playlist as segments that make up an MP4 file or an MP3.
 */
class LiveSourcesTest {
    @TempDir
    lateinit var directory: File

    @TestFactory
    fun `every Source finds, resolves and serves a well-known song`(): List<DynamicTest> {
        assumeTrue(System.getProperty("liveSources") == "true", "set -PliveSources to run against the real services")
        return NewPipeSources.create(Locale.US).map { source ->
            DynamicTest.dynamicTest(source.name) {
                runTest(timeout = 2.minutes) {
                    val results = source.search("Adele Rolling in the Deep")
                    assertTrue(results.isNotEmpty(), "${source.name} found nothing")
                    println("${source.name}: ${results.size} results")
                    if (source.name == "SoundCloud") assertAllAvailable(source, results)
                    // Not every result can be downloaded; the first few must include one.
                    val (song, media) = results.take(5).firstNotNullOf { candidate ->
                        runCatching { candidate to source.resolve(candidate.id.sourceTrackId) }
                            .onFailure { println("${source.name}: ${candidate.id.key} not downloadable: ${it.message}") }
                            .getOrNull()
                    }
                    println("${source.name}: ${song.id.key} \"${song.title}\" by ${song.artist}, ${song.durationMs} ms, audio ${media.audioKey}")

                    // A shared link to the same song finds it again (the share-a-link path).
                    val link = source.service.streamLHFactory.getUrl(song.id.sourceTrackId)
                    assertEquals(song.id, source.lookUp(link)?.id, "lookUp($link)")

                    when (media.audioDelivery) {
                        MediaDelivery.File -> assertServesRanges(media)
                        MediaDelivery.Hls -> assertDownloadsAsOneFile(source.name, media)
                    }
                }
            }
        }
    }

    /** SoundCloud's Go+ songs and the like are left out of the results (#30). */
    private suspend fun assertAllAvailable(source: NewPipeSource, results: List<SourceCandidate>) {
        val missing = results.mapNotNull { result ->
            runCatching { source.resolve(result.id.sourceTrackId) }.exceptionOrNull()?.let { "${result.id.key} \"${result.title}\": ${it.message}" }
        }
        println("${source.name}: ${results.size - missing.size} of ${results.size} results can be downloaded")
        assertEquals(emptyList(), missing)
    }

    private fun assertServesRanges(media: ResolvedMedia) {
        val connection = URI(media.audioUri).toURL().openConnection() as HttpURLConnection
        connection.setRequestProperty("Range", "bytes=0-1023")
        try {
            assertTrue(connection.responseCode in listOf(200, 206), "HTTP ${connection.responseCode}")
            val bytes = connection.inputStream.use { it.readNBytes(1024) }
            assertEquals(1024, bytes.size)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun assertDownloadsAsOneFile(name: String, media: ResolvedMedia) {
        val file = File(directory, "song")
        var segments = 0L
        HttpMediaDownloader().download(media, AudioFile(file.path)) { done, _ -> segments = done }
        println("$name: $segments segments, ${file.length()} bytes")
        assertTrue(file.length() > 100_000, "${file.length()} bytes")
        val start = file.inputStream().use { it.readNBytes(3) }
        if (start.decodeToString() == "ID3" || start[0] == 0xff.toByte()) return // an MP3
        val boxes = boxesOf(file)
        println("$name: boxes ${boxes.groupingBy { it }.eachCount()}")
        assertEquals("ftyp", boxes.first())
        assertTrue("moov" in boxes && "moof" in boxes && "mdat" in boxes, "$boxes")
    }

    /** The types of the top-level boxes of an MP4 [file]; fails if they don't fill it exactly. */
    private fun boxesOf(file: File): List<String> = RandomAccessFile(file, "r").use { mp4 ->
        buildList {
            var at = 0L
            while (at < mp4.length()) {
                mp4.seek(at)
                val size = mp4.readInt().toLong() and 0xffffffffL
                add(ByteArray(4).also(mp4::readFully).decodeToString())
                assertTrue(size >= 8, "a box of $size bytes at $at")
                at += size
            }
            assertEquals(mp4.length(), at)
        }
    }
}
