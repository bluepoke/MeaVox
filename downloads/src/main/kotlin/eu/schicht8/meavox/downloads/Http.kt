// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.port.MediaUnavailable
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI

internal fun connect(uri: URI): HttpURLConnection = (uri.toURL().openConnection() as HttpURLConnection).apply {
    connectTimeout = 20_000
    readTimeout = 30_000
}

/** What an answer with [status] instead of the media means for the download. */
internal fun refused(status: Int): MediaUnavailable = when {
    // Stream links expire after some hours; resolving the song again gives a new one.
    status == 403 || status == 410 -> MediaUnavailable(FailureReason(FailureKind.LinkExpired), retryable = true)
    status == 429 || status >= 500 -> MediaUnavailable(FailureReason(FailureKind.ServerBusy, "$status"), retryable = true)
    else -> MediaUnavailable(FailureReason(FailureKind.ServerError, "$status"), retryable = false)
}

internal fun incomplete() = MediaUnavailable(FailureReason(FailureKind.DownloadIncomplete), retryable = true)

/** Copies everything into [out] until the thread is interrupted; [onCopied] receives the bytes of each piece. */
internal inline fun InputStream.copyInterruptibly(out: OutputStream, onCopied: (Int) -> Unit) {
    val buffer = ByteArray(1 shl 16)
    while (true) {
        if (Thread.interrupted()) throw InterruptedException("download cancelled")
        val n = read(buffer)
        if (n < 0) break
        out.write(buffer, 0, n)
        onCopied(n)
    }
}
