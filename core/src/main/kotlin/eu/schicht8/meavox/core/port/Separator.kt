// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.core.port

import eu.schicht8.meavox.core.model.AppDirectory
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.model.SeparationModelId

/** On-device Separation of Original Audio into Instrumental and Vocal Stem (ADR 2, ADR 3). */
interface Separator {
    /**
     * Separates [originalAudio] with [model] and stores the result in [into], in the [StemFormat] that
     * suits the input (ADR 26). The stems are sample-aligned with, and as long as, the input.
     * [onProgress] may be called on any thread.
     *
     * Work done so far is kept in [checkpoint], so a call for the same audio and model after
     * cancellation or process death continues where the previous one stopped (ADR 15). The
     * directory is removed once the stems are stored.
     */
    suspend fun separate(
        originalAudio: AudioFile,
        model: SeparationModelId,
        into: StemLocation,
        checkpoint: AppDirectory,
        onProgress: (SeparationProgress) -> Unit = {},
    )
}

/** How far a Separation is: which [stage] it is in, and how much of that stage is done (0..1). */
data class SeparationProgress(val stage: Stage, val fraction: Float) {
    enum class Stage {
        /** The Separation Model's files are being downloaded (ADR 15). */
        DownloadingModel,

        /** The downloaded model is being verified and unpacked. */
        InstallingModel,

        /** The model runs over the Original Audio. */
        Separating,

        /** The stems are being encoded to a lossy format and checked (ADR 26). */
        CompressingStems,
    }
}

/**
 * Separation didn't finish. [retryable] failures (e.g. no network for the model download) may
 * succeed if the same Separation runs again later; others need the user to act.
 */
class SeparationFailed(val reason: FailureReason, val retryable: Boolean, cause: Throwable? = null) : Exception(reason.toString(), cause)

/** The stored Instrumental and Vocal Stem of one Separation. */
data class Stems(val instrumental: AudioFile, val vocalStem: AudioFile)

/** What a stem is stored as (ADR 26), and the extension its file has. */
enum class StemFormat(val extension: String) {
    /** 24-bit FLAC: for lossless Original Audio, and where compressing didn't work out. */
    Flac("flac"),

    /** Opus in WebM, at 48 kHz only. */
    Opus("webm"),

    /** AAC in M4A. */
    Aac("m4a"),
}

/** The [directory] the stems of one Separation are stored in, each under a name that tells its [StemFormat]. */
data class StemLocation(val directory: AppDirectory) {
    fun instrumental(format: StemFormat) = AudioFile("${directory.path}/instrumental.${format.extension}")

    fun vocalStem(format: StemFormat) = AudioFile("${directory.path}/vocals.${format.extension}")
}
