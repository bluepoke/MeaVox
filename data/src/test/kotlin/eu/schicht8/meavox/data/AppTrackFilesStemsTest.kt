// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.data

import eu.schicht8.meavox.core.library.sizeOfStems
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.SeparationModelId
import eu.schicht8.meavox.core.model.SourceId
import eu.schicht8.meavox.core.model.TrackId
import eu.schicht8.meavox.core.port.StemFormat
import eu.schicht8.meavox.core.port.Stems
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Seam 2 of #38: stems are found, measured and deleted whatever format they are stored in. */
class AppTrackFilesStemsTest {
    private val root = Files.createTempDirectory("tracks").toFile()
    private val files = AppTrackFiles(root)
    private val track = TrackId(SourceId("youtube"), "abc")
    private val model = SeparationModelId("fast")
    private val location = files.stemLocation(track, model)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun store(file: AudioFile, bytes: Int) = File(file.path).run {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(bytes))
    }

    @Test
    fun `stems are found in each format, with their size, and deleted`() = runBlocking<Unit> {
        for (format in StemFormat.entries) {
            store(location.instrumental(format), 300)
            store(location.vocalStem(format), 200)

            assertEquals(Stems(location.instrumental(format), location.vocalStem(format)), files.stems(track, model))
            assertEquals(500, files.sizeOfStems(track, model))

            files.deleteStems(track, model)

            assertFalse(File(location.directory.path).exists())
            assertEquals(0, files.sizeOfStems(track, model))
        }
    }

    @Test
    fun `one stem may be compressed and the other FLAC`() = runBlocking<Unit> {
        store(location.instrumental(StemFormat.Opus), 300)
        store(location.vocalStem(StemFormat.Flac), 20)

        assertEquals(Stems(location.instrumental(StemFormat.Opus), location.vocalStem(StemFormat.Flac)), files.stems(track, model))
        assertEquals(320, files.sizeOfStems(track, model))
    }

    @Test
    fun `stems stored before they were compressed are still found`() {
        val directory = File(files.separationCheckpoint(track, model).path.removeSuffix(".checkpoint")).apply { mkdirs() }
        val instrumental = File(directory, "instrumental.flac").apply { writeText("flac") }
        val vocals = File(directory, "vocals.flac").apply { writeText("flac") }

        assertEquals(Stems(AudioFile(instrumental.path), AudioFile(vocals.path)), files.stems(track, model))
    }
}
