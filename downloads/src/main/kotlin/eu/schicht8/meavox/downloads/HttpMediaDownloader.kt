// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.port.MediaDelivery
import eu.schicht8.meavox.core.port.MediaDownloader
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * [MediaDownloader] over HTTP. A file is fetched in byte ranges, blocks appended to the part file, so an
 * interrupted download continues after the bytes it has. Blocks also keep YouTube from throttling one long
 * request. An HLS playlist is fetched segment by segment, see [HlsDownload].
 */
class HttpMediaDownloader : MediaDownloader {
    override suspend fun download(
        media: ResolvedMedia,
        into: AudioFile,
        beforeRequest: () -> Unit,
        onProgress: (Long, Long?) -> Unit,
    ): Unit = runInterruptible(Dispatchers.IO) {
        val file = File(into.path)
        file.parentFile?.mkdirs()
        try {
            when (media.audioDelivery) {
                MediaDelivery.File -> downloadFile(media.audioUri, file, beforeRequest, onProgress)
                MediaDelivery.Hls -> HlsDownload(media.audioUri, file).run(beforeRequest, onProgress)
            }
        } catch (e: IOException) {
            throw MediaUnavailable(FailureReason(FailureKind.ConnectionBroke, e.message), retryable = true, e)
        }
    }

    private fun downloadFile(uri: String, file: File, beforeRequest: () -> Unit, onProgress: (Long, Long?) -> Unit) {
        var done = file.length()
        var total: Long? = null
        while (total == null || done < total) {
            beforeRequest()
            val connection = connect(URI(uri))
            try {
                connection.setRequestProperty("Range", "bytes=$done-${done + BLOCK - 1}")
                when (val status = connection.responseCode) {
                    206 -> {
                        val range = connection.getHeaderField("Content-Range") // "bytes 1048576-2097151/3843202"
                        total = range?.substringAfter('/')?.toLongOrNull()
                        val start = range?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
                        if (start != done) {
                            // Not the bytes asked for: the part can't be trusted; start over.
                            file.writeBytes(ByteArray(0))
                            done = 0
                            continue
                        }
                    }
                    200 -> {
                        // The server ignores ranges: the body is the whole file, from the start.
                        done = 0
                        total = connection.contentLengthLong.takeIf { it > 0 }
                        file.writeBytes(ByteArray(0))
                    }
                    416 -> {
                        // Asked past the end: complete if the part is exactly the file, else start over.
                        val size = connection.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        if (size != null && size == done && done > 0) return
                        if (done == 0L) throw MediaUnavailable(FailureReason(FailureKind.NoData), retryable = false)
                        file.writeBytes(ByteArray(0))
                        done = 0
                        continue
                    }
                    else -> throw refused(status)
                }
                val before = done
                FileOutputStream(file, true).use { out ->
                    connection.inputStream.use { input ->
                        input.copyInterruptibly(out) { n ->
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                if (connection.responseCode == 200 || done == before) break // whole file, or nothing more
            } finally {
                connection.disconnect()
            }
        }
        val expected = total
        if (expected != null && done < expected) throw incomplete()
    }

    private companion object {
        const val BLOCK = 1L shl 20
    }
}
