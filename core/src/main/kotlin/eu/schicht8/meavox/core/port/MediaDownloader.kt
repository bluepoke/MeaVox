// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.core.port

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureReason

/** Downloads a Source's media stream into app storage (ADR 10). Implemented over HTTP; faked in tests. */
interface MediaDownloader {
    /**
     * Downloads the audio of [media] into [into]. If [into] already holds the start of it (an interrupted
     * download), continues after that. [onProgress] receives how much is done and the total, if known:
     * bytes of a file, segments of an HLS playlist. [beforeRequest] runs before each piece of the audio is asked
     * for, when no connection is open, and may block to hold the download.
     */
    suspend fun download(
        media: ResolvedMedia,
        into: AudioFile,
        beforeRequest: () -> Unit = {},
        onProgress: (done: Long, total: Long?) -> Unit = { _, _ -> },
    )
}

/**
 * A Source's media can't be resolved or downloaded. [retryable] failures (no network, server
 * busy, an expired stream URL) may work if the step runs again later; others (removed video,
 * region lock) won't.
 */
class MediaUnavailable(val reason: FailureReason, val retryable: Boolean, cause: Throwable? = null) : Exception(reason.toString(), cause)
