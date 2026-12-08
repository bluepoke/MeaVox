// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI

/**
 * Downloads the HLS playlist at [uri] into one [file]: its segments, appended in order. A fragmented MP4 cut
 * into an init segment and media segments becomes whole again that way, as does an MP3.
 *
 * How many segments the file holds, and where the last one ends, is kept beside it (see [Progress]), so an
 * interrupted download continues with the next missing segment, also under newly resolved links.
 */
internal class HlsDownload(private val uri: String, private val file: File) {
    private val notes = File("${file.path}.segments")

    fun run(beforeRequest: () -> Unit, onProgress: (Long, Long?) -> Unit) {
        val playlist = mediaPlaylist()
        val total = playlist.segments.size.toLong()
        var progress = Progress.read(notes)?.takeIf { it.cut == playlist.cut && it.bytes <= file.length() } ?: Progress(playlist.cut, 0, 0)
        progress.write(notes) // those of another cut must not count for the new bytes
        // What an interrupted segment left behind goes.
        RandomAccessFile(file, "rw").use { it.setLength(progress.bytes) }
        onProgress(progress.segments.toLong(), total)
        for (segment in playlist.segments.drop(progress.segments)) {
            beforeRequest()
            append(segment)
            progress = Progress(playlist.cut, progress.segments + 1, file.length())
            progress.write(notes)
            onProgress(progress.segments.toLong(), total)
        }
    }

    private fun mediaPlaylist(): HlsPlaylist.Media = when (val found = fetchPlaylist(URI(uri))) {
        is HlsPlaylist.Media -> found
        is HlsPlaylist.Master -> fetchPlaylist(found.best) as? HlsPlaylist.Media ?: throw HlsPlaylist.notDownloadable()
    }

    private fun fetchPlaylist(uri: URI): HlsPlaylist {
        val connection = connect(uri)
        try {
            if (connection.responseCode != 200) throw refused(connection.responseCode)
            val text = connection.inputStream.use { it.readBytes().decodeToString() }
            return HlsPlaylist.parse(text, connection.url.toURI()) // where a redirect led to
        } finally {
            connection.disconnect()
        }
    }

    private fun append(segment: URI) {
        val connection = connect(segment)
        try {
            if (connection.responseCode != 200) throw refused(connection.responseCode)
            val expected = connection.contentLengthLong // -1 if the server doesn't say
            var received = 0L
            FileOutputStream(file, true).use { out ->
                connection.inputStream.use { input -> input.copyInterruptibly(out) { received += it } }
            }
            if (received < expected) throw incomplete()
        } finally {
            connection.disconnect()
        }
    }

    /** The first [segments] segments of a playlist with this [cut] are the first [bytes] bytes of the file. */
    private class Progress(val cut: String, val segments: Int, val bytes: Long) {
        /** Replaces the notes as a whole, so a process killed meanwhile leaves the old or the new ones. */
        fun write(notes: File) {
            val next = File("${notes.path}.new")
            next.writeText("$cut $segments $bytes")
            if (!next.renameTo(notes)) throw IOException("could not move $next to $notes")
        }

        companion object {
            /** Null if there are none, or none that can be read. */
            fun read(notes: File): Progress? {
                if (!notes.isFile) return null
                val fields = notes.readText().split(' ')
                return Progress(fields[0], fields.getOrNull(1)?.toIntOrNull() ?: return null, fields.getOrNull(2)?.toLongOrNull() ?: return null)
            }
        }
    }
}
