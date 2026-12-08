// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.separation.audio

import eu.schicht8.meavox.core.port.StemFormat
import java.io.File
import java.io.IOException

/** Receives decoded audio: one [begin], then interleaved float frames in order. */
interface PcmStream : FrameSink {
    /** [estimatedFrames] is derived from the container's duration, 0 if unknown. */
    fun begin(channelCount: Int, sampleRate: Int, estimatedFrames: Long)
}

/** Decodes the audio of a file (any audio or video container the platform reads) to float PCM. */
fun interface PcmDecoder {
    /**
     * Blocking; interrupting the thread cancels it.
     * @throws UndecodableAudio if the file has no audio the platform can decode.
     */
    fun decode(file: File, sink: PcmStream)
}

/** The file has no audio that can be decoded. */
class UndecodableAudio(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Lossless float PCM files: FLAC at 24 bits (ADR 8). Samples beyond ±1 are clipped. */
interface FlacCodec {
    fun writer(file: File, channels: Int, sampleRate: Int): PcmWriter

    /** Blocking; reads [file] into [sink]. */
    fun read(file: File, sink: PcmStream)
}

/** Lossy files for the stems, written by the platform's encoders (ADR 26). Used by several threads at once, each with its own file. */
interface LossyCodec {
    /** The bitrate of [file]'s audio in bits per second; null if it is lossless, or of a kind not known to be lossy. */
    fun lossyBitrate(file: File): Int?

    /**
     * Starts writing [file] in [format], any but FLAC. A lossy codec puts some frames before the audio and
     * after it, which decoding the file then gives too, until it is [trim]med.
     */
    fun writer(file: File, format: StemFormat, channels: Int, sampleRate: Int, bitrate: Int): PcmWriter

    /** From now on, decoding [file] (written by [writer]) gives [frames] frames, from its frame [skip] on. */
    fun trim(file: File, skip: Long, frames: Long)
}

/** Writes one file. [finish] completes it; [close] without [finish] deletes what was written. */
interface PcmWriter : FrameSink, AutoCloseable {
    fun finish()

    override fun close()
}
