// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import eu.schicht8.meavox.core.model.FailureKind
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Updates of MeaVox Max (#61): what is offered and notified, and what reaches Android's installer. GitHub
 * is a fake HTTP server; an APK is a text that says which app, version code and certificate it has.
 */
class AppUpdatesTest {
    private val gitHub = FakeGitHub()
    private val folder = createTempDirectory("updates").toFile()
    private val memory = InMemoryUpdateMemory()
    private val installer = FakeInstaller()
    private var takeInProgress = false
    private var reading: () -> Unit = {}

    @AfterTest
    fun cleanUp() {
        gitHub.close()
        folder.deleteRecursively()
    }

    /** The app at [version], as after a start of its process. */
    private fun app(version: String = "1.0.0", versionCode: Long = 5) = AppUpdates(
        installed = AppVersion.parse(version)!!,
        releases = gitHub.client(),
        apks = object : ApkReader {
            override fun installed() = ApkIdentity(MAX, versionCode, setOf("release key"))
            override fun read(apk: File): ApkIdentity? {
                reading()
                return identity(apk.readText())
            }
        },
        installer = installer,
        memory = memory,
        folder = folder,
        takeInProgress = { takeInProgress },
    )

    private fun identity(apk: String): ApkIdentity? {
        val (id, versionCode, key) = apk.split('|').takeIf { it.size == 3 } ?: return null
        return ApkIdentity(id, versionCode.toLong(), setOf(key))
    }

    private fun apk(id: String = MAX, versionCode: Long = 6, key: String = "release key") = "$id|$versionCode|$key".encodeToByteArray()

    private val AppUpdates.offered get() = state.value.offered?.version?.toString()
    private val AppUpdates.step get() = state.value.step

    private fun assertNothingStored() = assertEquals(emptyList(), folder.walkTopDown().filter { it.isFile }.toList())

    // --- Checking ---

    @Test
    fun `offers a newer release without downloading anything`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app()
        assertNull(app.offered, "before the check")

        app.check()

        assertEquals("1.1.0", app.offered)
        assertEquals(UpdateStep.Idle, app.step)
        assertEquals(listOf("/repos/bluepoke/MeaVox/releases"), gitHub.requests.map { it.path })
        assertNothingStored()
    }

    @Test
    fun `says so on the newest version, and on one newer than any release`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        for (version in listOf("1.1.0", "1.2.0")) {
            val app = app(version)

            app.check()

            assertNull(app.offered)
            assertEquals(UpdateStep.UpToDate, app.step)
        }
    }

    @Test
    fun `a check the user started says why it failed, and keeps what was offered`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app()
        app.check()
        gitHub.refuseWith = 403

        app.check()

        assertEquals(FailureKind.ServerBusy, assertIs<UpdateStep.CheckFailed>(app.step).reason.kind)
        assertEquals("1.1.0", app.offered)
    }

    @Test
    fun `the offer is still there after a restart, until it is installed`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        app().check()

        assertEquals("1.1.0", app().offered)
        assertNull(app("1.1.0", 6).offered)
    }

    @Test
    fun `a withdrawn release is no longer offered after the next check`() = runBlocking {
        gitHub.publish("v1.0.0", apk(versionCode = 5))
        gitHub.publish("v1.1.0", apk())
        val app = app()
        app.check()
        gitHub.withdraw("v1.1.0")

        app.check()

        assertNull(app.offered)
        assertEquals(UpdateStep.UpToDate, app.step)
    }

    // --- The automatic check and its notification ---

    @Test
    fun `the automatic check is off until the user switches it on, and stays as set`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app()
        assertFalse(app.state.value.automatic)
        assertNull(app.checkAutomatically())
        assertEquals(0, gitHub.requests.size, "asks nobody while it is off")

        app.setAutomatic(true)

        assertTrue(app.state.value.automatic)
        assertTrue(app().state.value.automatic, "after a restart")
    }

    @Test
    fun `the automatic check notifies a newer release, and Settings shows it`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app().apply { setAutomatic(true) }

        assertEquals("1.1.0", app.checkAutomatically()?.version.toString())

        assertEquals("1.1.0", app.offered)
        assertNull(app("1.1.0", 6).checkAutomatically(), "nothing newer")
    }

    @Test
    fun `after Not now that version isn't notified again but still offered, and the next one is notified`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app().apply { setAutomatic(true) }
        val release = assertNotNull(app.checkAutomatically())

        app.decline(release.version)

        assertTrue(app.state.value.declined)
        assertNull(app.checkAutomatically())
        assertNull(app().checkAutomatically(), "after a restart")
        assertEquals("1.1.0", app.offered)
        gitHub.publish("v1.1.1", apk(versionCode = 7))
        assertEquals("1.1.1", app.checkAutomatically()?.version.toString())
        assertFalse(app.state.value.declined)
    }

    @Test
    fun `Not now to a version also covers the ones before it`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        gitHub.publish("v1.2.0", apk(versionCode = 7))
        val app = app().apply { setAutomatic(true) }
        app.decline(assertNotNull(app.checkAutomatically()).version)
        gitHub.withdraw("v1.2.0")

        assertNull(app.checkAutomatically())
    }

    @Test
    fun `an automatic check that fails stays silent`() = runBlocking {
        val app = app().apply { setAutomatic(true) }
        gitHub.refuseWith = 500

        assertNull(app.checkAutomatically())

        assertEquals(UpdateStep.Idle, app.step)
    }

    @Test
    fun `what the user starts while the automatic check runs comes after it`() = runBlocking {
        gitHub.publish("v1.1.0", apk())
        val app = app().apply { setAutomatic(true) }
        app.check()
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        gitHub.beforeListing = { asked.countDown(); answer.await() }
        val automatic = launch(Dispatchers.Default) { app.checkAutomatically() }
        withContext(Dispatchers.IO) { asked.await() }

        val updating = launch(Dispatchers.Default) { app.updateNow() }
        app.state.first { it.step is UpdateStep.Downloading }
        answer.countDown()
        listOf(automatic, updating).joinAll()

        assertEquals(1, installer.installed.size)
    }

    // --- Updating ---

    /** The user confirms what is offered. */
    private suspend fun AppUpdates.updateNow() = update(state.value.offered!!.version)

    private suspend fun AppUpdates.offer(apk: ByteArray, checksum: String = FakeGitHub.sha256(apk)): AppUpdates = apply {
        gitHub.publish("v1.1.0", apk, checksum = checksum)
        check()
    }

    @Test
    fun `the confirmed update is downloaded, checked and handed to the installer`() = runBlocking {
        val app = app().offer(apk())

        app.updateNow()

        assertEquals(listOf(apk().decodeToString()), installer.installed)
        assertEquals(UpdateStep.Ready(), app.step)
    }

    @Test
    fun `without an offer there is nothing to update to`() = runBlocking {
        val app = app()

        app.update(AppVersion.parse("1.1.0")!!)

        assertEquals(emptyList(), installer.installed)
        assertEquals(UpdateStep.Idle, app.step)
    }

    @Test
    fun `only the version the user confirmed is downloaded, not one found meanwhile`() = runBlocking {
        val app = app().offer(apk())
        gitHub.publish("v1.1.1", apk(versionCode = 7))
        app.check()

        app.update(AppVersion.parse("1.1.0")!!)

        assertEquals(emptyList(), gitHub.requests.filter { it.path.endsWith(".apk") })
        assertEquals("1.1.1", app.offered)
        assertEquals(UpdateStep.Idle, app.step)
    }

    @Test
    fun `the download shows its progress and can be cancelled`() = runBlocking {
        val app = app().offer(apk())
        val cancelled = CountDownLatch(1)
        gitHub.halfway = { cancelled.await() }

        val updating = launch(Dispatchers.Default) { app.updateNow() }
        val half = app.state.first { (it.step as? UpdateStep.Downloading)?.bytes?.let { done -> done > 0 } == true }.step as UpdateStep.Downloading
        assertEquals(apk().size / 2L, half.bytes)
        assertEquals(apk().size.toLong(), half.total)
        updating.cancel()
        cancelled.countDown()
        updating.join()

        assertEquals(UpdateStep.Idle, app.step)
        assertEquals("1.1.0", app.offered, "it can be started again")
        assertEquals(emptyList(), installer.installed)
        assertNothingStored()
    }

    @Test
    fun `cancelling isn't a failure, although it breaks the connection`() = runBlocking {
        val app = app().offer(apk())
        val cancelled = CountDownLatch(1)
        gitHub.halfway = { cancelled.await() }
        gitHub.breakOff = true
        val updating = launch(Dispatchers.Default) { app.updateNow() }
        app.state.first { (it.step as? UpdateStep.Downloading)?.bytes?.let { done -> done > 0 } == true }

        updating.cancel()
        cancelled.countDown()
        updating.join()

        assertEquals(UpdateStep.Idle, app.step)
    }

    @Test
    fun `a download that breaks off is deleted, says so, and can be started again`() = runBlocking {
        val app = app().offer(apk())
        gitHub.breakOff = true

        app.updateNow()

        assertIs<UpdateProblem.Download>(assertIs<UpdateStep.Failed>(app.step).problem)
        assertEquals(emptyList(), installer.installed)
        assertNothingStored()

        gitHub.breakOff = false
        app.updateNow()
        assertEquals(1, installer.installed.size)
    }

    @Test
    fun `an APK that fails a check is deleted and never reaches the installer`() = runBlocking {
        val rejected = mapOf(
            UpdateProblem.WrongChecksum to (apk() to FakeGitHub.sha256(apk(versionCode = 7))),
            UpdateProblem.NotAnApp to "not an APK".encodeToByteArray().let { it to FakeGitHub.sha256(it) },
            UpdateProblem.OtherApp to apk(id = "eu.schicht8.meavox").let { it to FakeGitHub.sha256(it) },
            UpdateProblem.OtherCertificate to apk(key = "another key").let { it to FakeGitHub.sha256(it) },
            UpdateProblem.NotNewer to apk(versionCode = 5).let { it to FakeGitHub.sha256(it) },
        )
        for ((problem, download) in rejected) {
            val app = app().offer(download.first, download.second)

            app.updateNow()

            assertEquals(UpdateStep.Failed(problem), app.step)
            assertEquals(emptyList(), installer.installed, "$problem")
            assertNothingStored()
            gitHub.withdraw("v1.1.0")
        }
    }

    @Test
    fun `a download the system clears while it is checked says so and can be started again`() = runBlocking {
        val app = app().offer(apk())
        reading = { throw IOException("gone") }

        app.updateNow()

        assertIs<UpdateProblem.Download>(assertIs<UpdateStep.Failed>(app.step).problem)
        assertNothingStored()
        reading = {}
        app.updateNow()
        assertEquals(1, installer.installed.size)
    }

    // --- Installing ---

    @Test
    fun `if Android's dialog is cancelled the update can be installed again without another download`() = runBlocking {
        val app = app().offer(apk())
        app.updateNow()
        val requests = gitHub.requests.size

        app.install()

        assertEquals(2, installer.installed.size)
        assertEquals(requests, gitHub.requests.size)
    }

    @Test
    fun `nothing is installed during a Take, only once it is done`() = runBlocking {
        val app = app().offer(apk())
        takeInProgress = true
        app.updateNow()
        assertEquals(UpdateStep.Ready(UpdateProblem.TakeInProgress), app.step)
        assertEquals(emptyList(), installer.installed)

        takeInProgress = false
        app.install()

        assertEquals(UpdateStep.Ready(), app.step)
        assertEquals(1, installer.installed.size)
    }

    @Test
    fun `Android's dialog doesn't open over a Take that began while the update was handed over`() = runBlocking {
        val app = app().offer(apk())
        app.updateNow()
        assertTrue(app.mayAskUser())

        takeInProgress = true

        assertFalse(app.mayAskUser())
        assertEquals(UpdateStep.Ready(UpdateProblem.TakeInProgress), app.step)
    }

    @Test
    fun `a downloaded update can still be installed after a restart of the app`() = runBlocking {
        app().offer(apk()).updateNow()
        val requests = gitHub.requests.size

        val restarted = app()
        assertEquals(UpdateStep.Ready(), restarted.step)
        restarted.install()

        assertEquals(2, installer.installed.size)
        assertEquals(requests, gitHub.requests.size)
    }

    @Test
    fun `an installation that fails says so and can be started again`() = runBlocking {
        val app = app().offer(apk())
        installer.failure = IOException("no space left")
        app.updateNow()
        assertEquals(UpdateStep.Ready(UpdateProblem.Installation("no space left")), app.step)
        installer.failure = null

        app.install()
        // What Android answers later.
        app.installationFailed("INSTALL_FAILED_INSUFFICIENT_STORAGE")

        assertEquals(UpdateStep.Ready(UpdateProblem.Installation("INSTALL_FAILED_INSUFFICIENT_STORAGE")), app.step)
    }

    @Test
    fun `if the system has cleared the download meanwhile, it is downloaded again`() = runBlocking {
        val app = app().offer(apk())
        app.updateNow()
        folder.listFiles().orEmpty().forEach { it.delete() }

        app.install()

        assertEquals(UpdateStep.Idle, app.step)
        assertEquals("1.1.0", app.offered)
        app.updateNow()
        assertEquals(2, installer.installed.size)
    }

    @Test
    fun `the APK is gone after the update`() = runBlocking {
        app().offer(apk()).updateNow()

        val updated = app("1.1.0", 6)

        assertNothingStored()
        assertEquals(UpdateStep.Idle, updated.step)
    }

    @Test
    fun `a newer release replaces one that waits to be installed`() = runBlocking {
        val app = app().offer(apk())
        app.setAutomatic(true)
        app.updateNow()
        app.checkAutomatically()
        assertEquals(UpdateStep.Ready(), app.step, "still the newest")
        gitHub.publish("v1.1.1", apk(versionCode = 7))

        app.checkAutomatically()

        assertEquals("1.1.1", app.offered)
        assertEquals(UpdateStep.Idle, app.step)
        assertNothingStored()
    }

    private class FakeInstaller : ApkInstaller {
        val installed = mutableListOf<String>()
        var failure: IOException? = null

        override suspend fun install(apk: File) {
            failure?.let { throw it }
            installed += apk.readText()
        }
    }

    private class InMemoryUpdateMemory : UpdateMemory {
        override var automatic = false
        override var offered: AppRelease? = null
        override var declined: AppVersion? = null
    }

    private companion object {
        const val MAX = "eu.schicht8.meavox.max"
    }
}
