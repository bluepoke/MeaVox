// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import eu.schicht8.meavox.core.port.StemFormat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Which of the frames an encoded stem decodes to are its audio (ADR 26): [frames] from [skip] on. The rest is
 * the codec's delay and padding. It is kept at the very end of the file, in an element the container's
 * readers pass over (EBML `Void` in WebM, a `free` box in M4A), so it can't get lost on the way. The
 * containers' own ways to say it aren't written by MediaMuxer, or aren't read by every device's decoder.
 */
internal data class AudioSpan(val skip: Long, val frames: Long) {
    init {
        require(skip >= 0 && frames >= 0) { "no span of audio: $frames frames from $skip on" }
    }

    /** The frame after the last one. */
    val end: Long get() = skip + frames

    companion object {
        private const val MAGIC = 0x4D65_6156_6F78_5370L // "MeaVoxSp"
        private const val PAYLOAD_BYTES = 3 * Long.SIZE_BYTES

        /** [frames] of a file whose span isn't known yet. */
        private const val UNKNOWN = -1L

        /**
         * Appends the place for a span to [file], just written in [format]. Until [write] fills it in, the file
         * decodes to everything in it; and as only the numbers change then, it decodes as it did before.
         */
        fun reserve(file: File, format: StemFormat) {
            val header = when (format) {
                StemFormat.Opus -> byteArrayOf(0xEC.toByte(), (0x80 or PAYLOAD_BYTES).toByte())
                StemFormat.Aac -> ByteBuffer.allocate(8).putInt(8 + PAYLOAD_BYTES).put("free".toByteArray()).array()
                StemFormat.Flac -> throw IllegalArgumentException("a FLAC file needs no span")
            }
            file.appendBytes(header + payload(0, UNKNOWN))
        }

        /** Sets the [span] of [file], for which there is a place ([reserve]). */
        fun write(file: File, span: AudioSpan) = RandomAccessFile(file, "rw").use {
            if (payloadOf(it) == null) throw IOException("no place for a span in $file")
            it.seek(it.length() - PAYLOAD_BYTES)
            it.write(payload(span.skip, span.frames))
        }

        /** The span of [file]; null if it has none, as every file but the encoded stems. */
        fun of(file: File): AudioSpan? {
            val payload = try {
                RandomAccessFile(file, "r").use(::payloadOf)
            } catch (_: IOException) {
                null // the decoder will say what is wrong with it
            } ?: return null
            val skip = payload.getLong()
            val frames = payload.getLong()
            return if (frames == UNKNOWN) null else AudioSpan(skip, frames)
        }

        /** Whether [file] is an encoded stem, its span known or not. */
        fun hasPlaceIn(file: File): Boolean = try {
            RandomAccessFile(file, "r").use(::payloadOf) != null
        } catch (_: IOException) {
            false
        }

        private fun payload(skip: Long, frames: Long): ByteArray =
            ByteBuffer.allocate(PAYLOAD_BYTES).putLong(skip).putLong(frames).putLong(MAGIC).array()

        private fun payloadOf(file: RandomAccessFile): ByteBuffer? {
            if (file.length() < PAYLOAD_BYTES) return null
            file.seek(file.length() - PAYLOAD_BYTES)
            val payload = ByteBuffer.wrap(ByteArray(PAYLOAD_BYTES).also(file::readFully))
            return payload.takeIf { it.getLong(2 * Long.SIZE_BYTES) == MAGIC }
        }
    }
}
