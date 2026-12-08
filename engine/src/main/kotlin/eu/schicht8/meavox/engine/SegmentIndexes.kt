// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * How long a fragmented MP4 is, by its segment indexes (`sidx` boxes). A song downloaded over HLS (#30) has one
 * in each segment, for that segment alone, and no length of the whole. Android's MP4 extractor may take the
 * first for the index of the file and state only that segment's length, while the Audio Engine makes room for
 * the length stated.
 */
internal object SegmentIndexes {
    /** Null if [file] has no index that can be read, e.g. because it is no fragmented MP4. */
    fun durationUs(file: File): Long? = try {
        RandomAccessFile(file, "r").use(::sum)
    } catch (_: IOException) { // also a file that ends within a box
        null
    }

    private fun sum(file: RandomAccessFile): Long? {
        val end = file.length()
        var at = 0L
        val lengthsUs = mutableMapOf<Int, Double>() // by track
        while (at + HEADER <= end) {
            file.seek(at)
            val size = file.readInt().toLong() and UINT
            val type = file.readInt()
            if (at == 0L && type != FTYP) return null
            val length = when (size) {
                0L -> end - at // up to the end of the file
                1L -> file.readLong()
                else -> size
            }
            if (length < HEADER) return null
            if (type == SIDX) {
                val (track, us) = readIndex(file) ?: return null
                lengthsUs.merge(track, us, Double::plus)
            }
            at += length
        }
        return lengthsUs.values.maxOrNull()?.toLong()?.takeIf { it > 0 }
    }

    /** The track of the index at [file]'s position, and the length of the media it lists; further indexes it lists speak for themselves. */
    private fun readIndex(file: RandomAccessFile): Pair<Int, Double>? {
        val version = file.readInt() ushr 24
        val track = file.readInt()
        val timescale = file.readInt().toLong() and UINT
        if (timescale == 0L) return null
        file.skipBytes(if (version == 0) 8 else 16) // the earliest time and the offset of the first piece
        val count = file.readInt() and 0xffff
        var units = 0L
        repeat(count) {
            val isIndex = file.readInt() < 0 // the first bit; the others are the size
            val duration = file.readInt().toLong() and UINT
            file.readInt() // access points
            if (!isIndex) units += duration
        }
        return track to units * 1_000_000.0 / timescale
    }

    private const val HEADER = 8
    private const val UINT = 0xffffffffL
    private const val FTYP = 0x66747970
    private const val SIDX = 0x73696478
}
