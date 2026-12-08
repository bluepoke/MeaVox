// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import eu.schicht8.meavox.core.port.StemFormat
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/** A song of [seconds] as HLS serves it, of a tone that climbs, so no two places sound the same. */
internal fun hlsSong(dir: File, seconds: Int, segmentSeconds: Int = 10, gain: Double = 0.3): FragmentedMp4 {
    val rate = 44_100
    val m4a = File(dir, "song.m4a")
    LossyFiles.writer(m4a, StemFormat.Aac, 2, rate, 128_000).use { writer ->
        val frames = seconds * rate
        writer.write(FloatArray(2 * frames) { (gain * sin(2 * PI * (200 + (it / 2) / 2_000.0) * (it / 2) / rate)).toFloat() }, frames)
        writer.finish()
    }
    return FragmentedMp4(m4a, segmentSeconds)
}
