// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.port.MediaDownloader
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import kotlinx.coroutines.delay

/**
 * Tries a download again shortly after it failed, where it stopped, for a song someone is listening to (#62). It
 * gives up after [TRIES] in a row that got nothing further. The Track Pipeline doesn't need this: its jobs run
 * again later, and resolve an expired link anew (ADR 10).
 */
class RetryingMediaDownloader(private val downloader: MediaDownloader) : MediaDownloader {
    override suspend fun download(media: ResolvedMedia, into: AudioFile, beforeRequest: () -> Unit, onProgress: (Long, Long?) -> Unit) {
        var furthest = 0L
        var failures = 0
        while (true) {
            try {
                return downloader.download(media, into, beforeRequest) { done, total ->
                    if (done > furthest) {
                        furthest = done
                        failures = 0
                    }
                    onProgress(done, total)
                }
            } catch (e: MediaUnavailable) {
                failures++
                if (!e.retryable || e.reason.kind == FailureKind.LinkExpired || failures == TRIES) throw e
            }
            delay(FIRST_PAUSE_MS shl (failures - 1))
        }
    }

    private companion object {
        const val TRIES = 5

        /** Doubled after each further failure: 15 s in all, enough to change from Wi-Fi to mobile data. */
        const val FIRST_PAUSE_MS = 1_000L
    }
}
