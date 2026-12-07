// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.engine

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import eu.schicht8.meavox.core.port.ExportFormat
import eu.schicht8.meavox.core.port.ExportTags
import eu.schicht8.meavox.export.MediaStoreExports
import kotlinx.coroutines.runBlocking
import java.io.File

/** Writes a stereo MP3 of [frames] frames with the app's own Export (LAME), both channels alike. */
internal fun writeMp3(
    file: File,
    sampleRate: Int,
    frames: Int,
    bitrate: ExportFormat.Mp3.Bitrate = ExportFormat.Mp3.Bitrate.VbrV2,
    sample: (frame: Int) -> Float,
) = runBlocking {
    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
    val writer = MediaStoreExports(resolver).create(ExportTags("Decoder test", null), ExportFormat.Mp3(bitrate), sampleRate, frames.toLong())
    val block = FloatArray(4096 * 2)
    var done = 0
    while (done < frames) {
        val n = minOf(4096, frames - done)
        for (i in 0 until n) sample(done + i).let {
            block[2 * i] = it
            block[2 * i + 1] = it
        }
        writer.write(block, n)
        done += n
    }
    val uri = Uri.parse(writer.commit().uri)
    try {
        resolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
    } finally {
        resolver.delete(uri, null, null)
    }
}
