// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException

/**
 * Makes NewPipe's requests through [http] and notices which of them fail. Extractors hide some failures: one
 * leaves out a stream whose link it couldn't ask for, or says it can't read the answer of a busy server.
 * Whether another try is worth it can only be told from the request itself.
 */
internal class NoticingDownloader(private val http: Downloader) : Downloader() {
    /** What went wrong with the requests of one piece of extractor code, which makes them on its own thread. */
    class Noticed {
        /** The URLs at which the connection broke. */
        val broken = mutableListOf<String>()

        /** Whether the connection broke at the last request, the one an exception is most likely about. */
        var lastBroke = false

        /** The status with which the server refused the last request for now, null if it didn't. */
        var lastBusy: Int? = null

        /** What the last request was answered with, null if the connection broke. */
        var lastAnswer: String? = null
    }

    override fun execute(request: Request): Response {
        val noticed = current.get() ?: return http.execute(request)
        noticed.lastBroke = false
        noticed.lastBusy = null
        noticed.lastAnswer = null
        try {
            return http.execute(request).also { answer ->
                noticed.lastBusy = answer.responseCode().takeIf { it == 429 || it >= 500 }
                noticed.lastAnswer = answer.responseBody()
            }
        } catch (e: IOException) {
            noticed.lastBroke = true
            noticed.broken += request.url()
            throw e
        }
    }

    companion object {
        private val current = ThreadLocal<Noticed>()

        /** Runs [block], which can ask what was noticed so far. */
        fun <T> noticing(block: (Noticed) -> T): T {
            val noticed = Noticed()
            current.set(noticed)
            try {
                return block(noticed)
            } finally {
                current.remove()
            }
        }
    }
}
