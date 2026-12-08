// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.port.MediaUnavailable
import java.net.URI

/** An HLS playlist (RFC 8216), as far as a song's audio needs it. */
internal sealed interface HlsPlaylist {
    /** Names the same audio in several qualities, each with a playlist of its own; [best] is the one with the most bits. */
    class Master(val best: URI) : HlsPlaylist

    /**
     * The [segments] one file is cut into, in order, an init segment first if it has one. [cut] tells one way
     * of cutting the file from another; unlike the segments' links, it stays the same when they are renewed.
     */
    class Media(val segments: List<URI>, val cut: String) : HlsPlaylist

    companion object {
        /**
         * Reads the playlist [text] found at [base], which its links may be relative to. Throws
         * [MediaUnavailable] if it is none, or if its segments don't add up to a file when appended.
         */
        fun parse(text: String, base: URI): HlsPlaylist {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.firstOrNull() != "#EXTM3U") throw unreadable()
            val variants = lines.zipWithNext().filter { (tag, _) -> tag.startsWith("#EXT-X-STREAM-INF:") }
            if (variants.isNotEmpty()) {
                return Master(link(variants.maxBy { (tag, _) -> attribute(tag, "BANDWIDTH")?.toLongOrNull() ?: 0 }.second, base))
            }
            val inits = lines.filter { it.startsWith("#EXT-X-MAP:") }.distinct()
            val media = lines.filter { !it.startsWith("#") }
            val encrypted = lines.any { it.startsWith("#EXT-X-KEY:") && attribute(it, "METHOD") != "NONE" }
            val partsOfFiles = lines.any { it.startsWith("#EXT-X-BYTERANGE:") } || inits.any { attribute(it, "BYTERANGE") != null }
            val running = "#EXT-X-ENDLIST" !in lines
            if (encrypted || partsOfFiles || running || inits.size > 1 || media.isEmpty()) throw notDownloadable()
            val segments = inits.mapNotNull { attribute(it, "URI") } + media
            val durations = lines.filter { it.startsWith("#EXTINF:") }.map { it.substringAfter(':').substringBefore(',') }
            return Media(segments.map { link(it, base) }, cut = "${segments.size}-${durations.hashCode()}")
        }

        private fun link(text: String, base: URI): URI = try {
            base.resolve(text).also { if (it.scheme != "https" && it.scheme != "http") throw unreadable() }
        } catch (_: IllegalArgumentException) {
            throw unreadable()
        }

        private fun unreadable() = MediaUnavailable(FailureReason(FailureKind.AnswerUnreadable), retryable = true)

        fun notDownloadable() = MediaUnavailable(FailureReason(FailureKind.NoDownloadableAudio), retryable = false)

        /** The value of [name] in a tag's attribute list; a quoted one may hold commas. */
        private fun attribute(tag: String, name: String): String? =
            ATTRIBUTE.findAll(tag.substringAfter(':')).firstOrNull { it.groupValues[1] == name }?.groupValues?.get(2)?.removeSurrounding("\"")

        private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
    }
}
