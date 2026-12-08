// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.data

import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.SourceId
import eu.schicht8.meavox.core.model.TrackId
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Seam 3 of #30: what a downloader notes beside a part stays with it as long as the part, and no longer. */
class AppTrackFilesDownloadTest {
    private val root = Files.createTempDirectory("tracks").toFile()
    private val files = AppTrackFiles(root)
    private val track = TrackId(SourceId("soundcloud"), "123")

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun storePartWithNotes(audioKey: String): AudioFile = files.downloadPart(track, audioKey).also {
        File(it.path).parentFile!!.mkdirs()
        File(it.path).writeText("audio $audioKey")
        File("${it.path}.segments").writeText("notes $audioKey")
    }

    /** Every file stored, by content. */
    private fun stored() = root.walkTopDown().filter { it.isFile }.map { it.readText() }.toSet()

    @Test
    fun `an interrupted download keeps its notes, those of another stream go with their part`() = runBlocking<Unit> {
        storePartWithNotes("aac_96k")
        val kept = storePartWithNotes("aac_160k")

        files.discardOtherDownloads(track, keep = kept)

        assertEquals(setOf("audio aac_160k", "notes aac_160k"), stored())
    }

    @Test
    fun `a complete download becomes the Original Audio and leaves no notes`() = runBlocking<Unit> {
        val part = storePartWithNotes("aac_160k")

        files.commitDownload(track, part)

        assertEquals("audio aac_160k", File(files.originalAudio(track).path).readText())
        assertEquals(setOf("audio aac_160k"), stored())
    }
}
