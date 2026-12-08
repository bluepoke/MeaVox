// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The length of a fragmented MP4 is that of all its segments, not of the first one (#30). */
class SegmentIndexesTest {
    @TempDir
    lateinit var directory: File

    private fun file(vararg boxes: ByteArray) = File(directory, "song").apply { writeBytes(boxes.reduce(ByteArray::plus)) }

    private fun box(type: String, content: DataOutputStream.() -> Unit = {}): ByteArray {
        val inner = ByteArrayOutputStream().also { DataOutputStream(it).content() }.toByteArray()
        return ByteArrayOutputStream().also { DataOutputStream(it).run { writeInt(8 + inner.size); writeBytes(type); write(inner) } }.toByteArray()
    }

    /** An index of one or more pieces, each with its duration in units of 1/[timescale] s. */
    private fun sidx(timescale: Int, vararg durations: Int, version: Int = 0, ofIndexes: Boolean = false, track: Int = 1) = box("sidx") {
        writeInt(version shl 24)
        writeInt(track)
        writeInt(timescale)
        if (version == 0) repeat(2) { writeInt(0) } else repeat(2) { writeLong(0) }
        writeInt(durations.size) // 16 reserved bits, then the count
        for (duration in durations) {
            writeInt(if (ofIndexes) 1000 or (1 shl 31) else 1000)
            writeInt(duration)
            writeInt(0)
        }
    }

    @Test
    fun `segments that each index only themselves add up`() {
        val segment = box("styp") + sidx(44_100, 441_000) + box("moof") + box("mdat") { write(ByteArray(500)) }
        val last = box("styp") + sidx(44_100, 220_500, version = 1) + box("moof") + box("mdat")

        assertEquals(25_000_000L, SegmentIndexes.durationUs(file(box("ftyp"), box("moov"), segment, segment, last)))
    }

    @Test
    fun `one index of the whole file counts once, also if it lists further indexes`() {
        val whole = file(box("ftyp"), box("moov"), sidx(1_000, 10_000, 5_500), box("moof"), box("mdat"), box("moof"), box("mdat"))
        assertEquals(15_500_000L, SegmentIndexes.durationUs(whole))

        val nested = file(box("ftyp"), box("moov"), sidx(1_000, 20_000, ofIndexes = true), sidx(1_000, 20_000), box("moof"), box("mdat"))
        assertEquals(20_000_000L, SegmentIndexes.durationUs(nested))
    }

    @Test
    fun `a video's and its audio's indexes don't add up`() {
        val segment = sidx(1_000, 10_000, track = 1) + sidx(44_100, 440_000, track = 2) + box("moof") + box("mdat")

        assertEquals(20_000_000L, SegmentIndexes.durationUs(file(box("ftyp"), box("moov"), segment, segment)))
    }

    @Test
    fun `a file without an index, damaged or of another kind says nothing`() {
        assertNull(SegmentIndexes.durationUs(file(box("ftyp"), box("moov"), box("mdat"))))
        assertNull(SegmentIndexes.durationUs(file(box("ftyp"), box("moov"), sidx(1_000, 10_000).copyOf(30))))
        assertNull(SegmentIndexes.durationUs(file(box("ftyp"), sidx(0, 10_000))))
        assertNull(SegmentIndexes.durationUs(file("ID3 and then an MP3 that goes on for a while".encodeToByteArray())))
        assertNull(SegmentIndexes.durationUs(file(ByteArray(3))))
    }
}
