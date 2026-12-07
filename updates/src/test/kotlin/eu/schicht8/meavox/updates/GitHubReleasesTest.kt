// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import eu.schicht8.meavox.core.model.FailureKind
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Which release of `bluepoke/MeaVox` is the newest MeaVox Max (#61), asked from a fake GitHub. */
class GitHubReleasesTest {
    private val gitHub = FakeGitHub()

    @AfterTest
    fun stop() = gitHub.close()

    private suspend fun newest() = gitHub.client().newest()

    @Test
    fun `the newest version counts, compared as numbers, whatever the order of the list`() = runTest {
        gitHub.publish("v1.0.10", apk = ByteArray(1234))
        gitHub.publish("v1.0.9")
        gitHub.publish("v0.9.2")

        val release = newest()

        assertEquals("1.0.10", release?.version.toString())
        assertEquals(1234, release?.bytes)
        assertTrue(release!!.pageUrl.endsWith("/bluepoke/MeaVox/releases/tag/v1.0.10"), release.pageUrl)
    }

    @Test
    fun `other tags, drafts and pre-releases don't count`() = runTest {
        gitHub.publish("v1.0.0")
        gitHub.publish("v1.1.0", draft = true)
        gitHub.publish("v1.2.0", prerelease = true)
        gitHub.publish("v1.3.0-rc1")
        gitHub.publish("1.4.0")
        gitHub.publishOther("models-2")
        gitHub.publishOther("v9.9.9")

        assertEquals("1.0.0", newest()?.version.toString())
    }

    @Test
    fun `a release without its checksum, or with files from elsewhere, doesn't count`() = runTest {
        gitHub.publish("v1.0.0")
        gitHub.publish("v1.1.0", checksum = null)
        gitHub.publish("v1.2.0", downloadsFrom = "https://example.org")

        assertEquals("1.0.0", newest()?.version.toString())
    }

    @Test
    fun `without any app release there is none`() = runTest {
        gitHub.publishOther("models-1")

        assertNull(newest())
    }

    @Test
    fun `says why when GitHub refuses, is broken, or sends something else`() = runTest {
        suspend fun reason() = assertFailsWith<ReleasesUnavailable> { newest() }.reason

        // GitHub refuses with 403 or 429 when one address asks too often.
        for (status in listOf(403, 429, 502)) {
            gitHub.refuseWith = status
            assertEquals(FailureKind.ServerBusy to "$status", reason().let { it.kind to it.detail })
        }
        gitHub.refuseWith = 404
        assertEquals(FailureKind.ServerError, reason().kind)
        gitHub.refuseWith = null
        gitHub.listing = "<html>Please sign in to this hotspot</html>"
        assertEquals(FailureKind.AnswerUnreadable, reason().kind)
        gitHub.listing = """{"message":"Moved"}"""
        assertEquals(FailureKind.AnswerUnreadable, reason().kind)
        gitHub.close()
        assertEquals(FailureKind.ServiceUnreachable, reason().kind)
    }

    @Test
    fun `the request names only the app, not its version, the system or the device`() = runTest {
        gitHub.publish("v1.0.0")

        newest()

        val request = gitHub.requests.single()
        assertEquals(listOf("MeaVox"), request.headers.entries.single { it.key.equals("User-Agent", ignoreCase = true) }.value)
        assertFalse(request.headers.keys.any { it.equals("Cookie", true) || it.equals("Accept-Language", true) })
    }
}
