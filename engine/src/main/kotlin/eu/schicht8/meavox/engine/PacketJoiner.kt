// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import java.nio.ByteBuffer

/**
 * Puts several compressed packets into one input buffer of a decoder, in a form it takes apart again. Each
 * buffer costs a round trip to the decoder of some milliseconds on a Galaxy Tab S6 Lite, far more than
 * decoding its 20 to 26 ms of audio does (#58, #38). The decoded samples are the very same.
 */
internal sealed class PacketJoiner(val maxPackets: Int) {
    /** The most bytes [packets] packets of [bytes] bytes in all take up once joined. */
    open fun joinedSize(packets: Int, bytes: Int): Int = bytes

    /** Whether [next] can go into the same buffer as [packets], of which there is at least one. */
    open fun joins(packets: List<ByteArray>, next: ByteArray): Boolean = true

    abstract fun write(packets: List<ByteArray>, into: ByteBuffer)

    /** MP3 packets say themselves where they end. At most about half a second, so output buffers stay small at low bit rates. */
    object Mp3 : PacketJoiner(maxPackets = 20) {
        override fun write(packets: List<ByteArray>, into: ByteBuffer) = packets.forEach { into.put(it) }
    }

    /**
     * Opus packets of one frame each become one packet of several frames ("code 3", RFC 6716, 3.2.5), which
     * says how long each is. It holds at most 120 ms, and all its frames are of the same kind.
     */
    object Opus : PacketJoiner(maxPackets = 48) {
        override fun joinedSize(packets: Int, bytes: Int) = bytes + 2 + 2 * packets

        override fun joins(packets: List<ByteArray>, next: ByteArray): Boolean {
            val kind = packets.first().firstOrNull()?.toInt() ?: return false
            return kind and FRAMES_CODE == 0 && next.firstOrNull()?.toInt() == kind &&
                (packets.size + 1) * frameLength(kind) <= MAX_LENGTH
        }

        override fun write(packets: List<ByteArray>, into: ByteBuffer) {
            if (packets.size == 1) {
                into.put(packets.single())
                return
            }
            into.put((packets.first()[0].toInt() or FRAMES_CODE).toByte())
            into.put((VARIABLE_SIZES or packets.size).toByte())
            for (packet in packets.dropLast(1)) putSize(into, packet.size - 1)
            for (packet in packets) into.put(packet, 1, packet.size - 1)
        }

        private fun putSize(into: ByteBuffer, size: Int) {
            if (size < 252) {
                into.put(size.toByte())
            } else {
                val low = 252 + (size and 3)
                into.put(low.toByte())
                into.put(((size - low) / 4).toByte())
            }
        }

        /** How long a frame of [kind] is, in 2.5 ms. */
        private fun frameLength(kind: Int): Int {
            val config = kind and 0xFF shr 3
            return when {
                config < 12 -> SPEECH_LENGTHS[config and 3]
                config < 16 -> SPEECH_LENGTHS[config and 1]
                else -> 1 shl (config and 3)
            }
        }

        private const val FRAMES_CODE = 3
        private const val VARIABLE_SIZES = 0x80
        private const val MAX_LENGTH = 48
        private val SPEECH_LENGTHS = intArrayOf(4, 8, 16, 24)
    }

    /** AAC-LC packets get an ADTS header each, which says how long they are; the decoder must be told (KEY_IS_ADTS). */
    class Adts private constructor(private val rateIndex: Int, private val channels: Int) : PacketJoiner(maxPackets = 20) {
        override fun joinedSize(packets: Int, bytes: Int) = bytes + packets * HEADER_BYTES

        override fun write(packets: List<ByteArray>, into: ByteBuffer) {
            for (packet in packets) {
                val size = packet.size + HEADER_BYTES
                require(size < 1 shl 13) { "an AAC packet of ${packet.size} bytes" }
                into.put(0xFF.toByte()).put(0xF1.toByte())
                into.put((LC_PROFILE shl 6 or (rateIndex shl 2) or (channels shr 2)).toByte())
                into.put((channels and 3 shl 6 or (size shr 11)).toByte())
                into.put((size shr 3).toByte())
                into.put((size and 7 shl 5 or 0x1F).toByte())
                into.put(0xFC.toByte())
                into.put(packet)
            }
        }

        companion object {
            private const val HEADER_BYTES = 7
            private const val LC = 2
            private const val LC_PROFILE = LC - 1

            /** For AAC with this [config] (an AudioSpecificConfig); null if a header can't say the same. */
            fun of(config: ByteBuffer?): Adts? {
                if (config == null || config.remaining() < 2) return null
                val bits = (config.get(config.position()).toInt() and 0xFF shl 8) or (config.get(config.position() + 1).toInt() and 0xFF)
                val rateIndex = bits shr 7 and 0xF
                val channels = bits shr 3 and 0xF
                return if (bits shr 11 == LC && rateIndex < 13 && channels in 1..2) Adts(rateIndex, channels) else null
            }
        }
    }

    companion object {
        /** Whether Opus with this [header] (an OpusHead) is one stream, mono or stereo: only then its packets can be joined. */
        fun isSingleOpusStream(header: ByteBuffer?): Boolean {
            if (header == null || header.remaining() < 19) return false
            val bytes = ByteArray(19).also { header.duplicate().get(it) }
            return String(bytes, 0, 8, Charsets.US_ASCII) == "OpusHead" && bytes[18].toInt() == 0
        }
    }
}
