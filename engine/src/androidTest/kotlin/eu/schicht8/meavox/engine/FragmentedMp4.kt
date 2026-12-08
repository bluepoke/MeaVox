// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * An M4A file's AAC packets as the segments of an HLS playlist, the way SoundCloud cuts its songs (#30): an
 * init segment (`ftyp`, `moov`), then media segments, each with an index of only itself (`styp`, `sidx`,
 * `moof`, `mdat`). Appended, they are the file the download stores.
 */
internal class FragmentedMp4(m4a: File, segmentSeconds: Int = 10) {
    val init: ByteArray
    val segments: List<ByteArray>
    val packets: List<ByteArray>
    val sampleRate: Int

    init {
        val extractor = MediaExtractor().apply { setDataSource(m4a.path) }
        extractor.selectTrack(0)
        val format = extractor.getTrackFormat(0)
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val config = format.getByteBuffer("csd-0")!!.run { ByteArray(remaining()).also { duplicate().get(it) } }
        packets = buildList {
            while (extractor.sampleSize >= 0) {
                add(ByteArray(extractor.sampleSize.toInt()).also { extractor.readSampleData(ByteBuffer.wrap(it), 0) })
                extractor.advance()
            }
        }
        extractor.release()
        init = box("ftyp") { text("iso6"); int(1); text("iso6dash") } + moov(channels, config)
        var first = 0L
        segments = packets.chunked(segmentSeconds * sampleRate / PACKET_FRAMES).mapIndexed { i, chunk ->
            segment(i + 1, first, chunk).also { first += chunk.size * PACKET_FRAMES }
        }
    }

    fun writeTo(file: File) = file.outputStream().use { out -> (listOf(init) + segments).forEach(out::write) }

    private fun segment(number: Int, firstFrame: Long, chunk: List<ByteArray>): ByteArray {
        fun moof(dataOffset: Int) = box("moof") {
            full("mfhd") { int(number) }
            box("traf") {
                full("tfhd", flags = 0x020000) { int(1) } // offsets count from the moof
                full("tfdt", version = 1) { long(firstFrame) }
                full("trun", flags = 0x000301) { // data offset, and each sample's duration and size
                    int(chunk.size)
                    int(dataOffset)
                    for (packet in chunk) {
                        int(PACKET_FRAMES)
                        int(packet.size)
                    }
                }
            }
        }
        val fragment = moof(moof(0).size + 8) + box("mdat") { chunk.forEach(::write) }
        val index = box("sidx") {
            int(0) // version and flags
            int(1) // the track
            int(sampleRate)
            int(firstFrame.toInt())
            int(0)
            int(1) // one reference: this segment
            int(fragment.size)
            int(chunk.size * PACKET_FRAMES)
            int(0x90000000.toInt())
        }
        return box("styp") { text("msdh"); int(0); text("msdhmsix") } + index + fragment
    }

    private fun moov(channels: Int, config: ByteArray) = box("moov") {
        val matrix = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)
        full("mvhd") {
            int(0); int(0); int(sampleRate); int(0) // no duration
            int(0x10000); short(0x100); short(0); int(0); int(0)
            matrix.forEach(::int)
            repeat(6) { int(0) }
            int(2)
        }
        box("trak") {
            full("tkhd", flags = 3) {
                int(0); int(0); int(1); int(0); int(0); int(0); int(0)
                short(0); short(0); short(0x100); short(0)
                matrix.forEach(::int)
                int(0); int(0)
            }
            box("mdia") {
                full("mdhd") { int(0); int(0); int(sampleRate); int(0); short(0x55C4); short(0) }
                full("hdlr") { int(0); text("soun"); int(0); int(0); int(0); write(0) }
                box("minf") {
                    full("smhd") { int(0) }
                    box("dinf") { full("dref") { int(1); full("url ", flags = 1) {} } }
                    box("stbl") {
                        full("stsd") {
                            int(1)
                            box("mp4a") {
                                int(0); short(0); short(1); int(0); int(0)
                                short(channels); short(16); int(0); int(sampleRate shl 16)
                                full("esds") {
                                    write(3); write(23 + config.size); short(1); write(0)
                                    write(4); write(15 + config.size); write(0x40); write(0x15); write(0); short(0); int(0); int(0)
                                    write(5); write(config.size); write(config)
                                    write(6); write(1); write(2)
                                }
                            }
                        }
                        full("stts") { int(0) }
                        full("stsc") { int(0) }
                        full("stsz") { int(0); int(0) }
                        full("stco") { int(0) }
                    }
                }
            }
        }
        box("mvex") { full("trex") { int(1); int(1); int(0); int(0); int(0) } }
    }

    private class Content(private val bytes: ByteArrayOutputStream = ByteArrayOutputStream()) : DataOutputStream(bytes) {
        fun int(value: Int) = writeInt(value)
        fun short(value: Int) = writeShort(value)
        fun long(value: Long) = writeLong(value)
        fun text(value: String) = writeBytes(value)
        fun box(type: String, content: Content.() -> Unit) = write(FragmentedMp4.box(type, content))
        fun full(type: String, version: Int = 0, flags: Int = 0, content: Content.() -> Unit) = box(type) {
            int(version shl 24 or flags)
            content()
        }
        fun toByteArray(): ByteArray = bytes.toByteArray()
    }

    private companion object {
        const val PACKET_FRAMES = 1024

        fun box(type: String, content: Content.() -> Unit): ByteArray {
            val inner = Content().apply(content).toByteArray()
            return Content().apply { int(8 + inner.size); text(type); write(inner) }.toByteArray()
        }
    }
}
