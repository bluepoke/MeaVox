// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import eu.schicht8.meavox.core.model.FailureReason
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Who an APK is, as far as an update must match it. */
data class ApkIdentity(
    val applicationId: String,
    val versionCode: Long,
    /** SHA-256 of the signing certificates, in lower-case hex. */
    val certificates: Set<String>,
)

interface ApkReader {
    /** This app as it is installed. */
    fun installed(): ApkIdentity

    /** The app in [apk], or null if it isn't a readable APK. */
    fun read(apk: File): ApkIdentity?
}

/** Android's package installer, which asks the user itself. */
fun interface ApkInstaller {
    /** Hands over [apk]; the answer comes later, see [AppUpdates.installationFailed]. @throws IOException if it can't be handed over. */
    suspend fun install(apk: File)
}

/** What the updates remember across restarts. */
interface UpdateMemory {
    /** The automatic check is on; false until switched on. */
    var automatic: Boolean

    /** The newest release found, if it was newer than the app. */
    var offered: AppRelease?

    /** The newest version the user answered with "Not now". */
    var declined: AppVersion?
}

data class UpdateState(
    val automatic: Boolean,
    /** A release newer than the app. */
    val offered: AppRelease?,
    /** The user said "Not now" to [offered]: it isn't notified any more. */
    val declined: Boolean,
    val step: UpdateStep = UpdateStep.Idle,
)

/** What happens now, or how the last thing the user started ended. */
sealed interface UpdateStep {
    data object Idle : UpdateStep

    data object Checking : UpdateStep

    /** The user's check found nothing newer. */
    data object UpToDate : UpdateStep

    /** The user's check failed. */
    data class CheckFailed(val reason: FailureReason) : UpdateStep

    data class Downloading(val bytes: Long, val total: Long) : UpdateStep

    /** The download failed or was rejected, and is deleted. */
    data class Failed(val problem: UpdateProblem) : UpdateStep

    /**
     * Downloaded and checked. Android may be asking the user now; if they cancel there, it can be installed
     * again. While [handingOver], Android is getting the APK, which takes some seconds.
     */
    data class Ready(val problem: UpdateProblem? = null, val handingOver: Boolean = false) : UpdateStep
}

/** Why an update isn't installed. */
sealed interface UpdateProblem {
    /** It could not be downloaded. */
    data class Download(val reason: FailureReason) : UpdateProblem

    /** The APK doesn't match the checksum published with it. */
    data object WrongChecksum : UpdateProblem

    /** The file isn't an APK Android can read. */
    data object NotAnApp : UpdateProblem

    /** The APK has another application ID. */
    data object OtherApp : UpdateProblem

    /** The APK is signed by someone else. */
    data object OtherCertificate : UpdateProblem

    /** The APK has no higher version code. */
    data object NotNewer : UpdateProblem

    /** A Take is being recorded or reviewed; the update would end it. */
    data object TakeInProgress : UpdateProblem

    /** Android didn't install it; [detail] is its own message. */
    data class Installation(val detail: String?) : UpdateProblem
}

/**
 * Updates of MeaVox Max from its releases (#61, ADR 25): [check] offers a newer one, and only [update],
 * which the user confirms, downloads it. It reaches Android's installer only if it matches its published
 * checksum and is a newer version of this very app, signed by the same key. [folder] holds the download
 * and nothing else; when the app starts, only one that is checked and still newer is kept.
 */
class AppUpdates(
    private val installed: AppVersion,
    private val releases: GitHubReleases,
    private val apks: ApkReader,
    private val installer: ApkInstaller,
    private val memory: UpdateMemory,
    private val folder: File,
    private val takeInProgress: () -> Boolean,
) {
    /** Held while a check, a download or an installation runs: one at a time. */
    private val working = Mutex()

    private val _state: MutableStateFlow<UpdateState>

    val state: StateFlow<UpdateState> get() = _state

    init {
        val offered = memory.offered?.takeIf { it.version > installed }
        val ready = offered?.let(::checkedApk)?.takeIf { it.isFile }
        folder.listFiles().orEmpty().filter { it != ready }.forEach { it.delete() }
        _state = MutableStateFlow(
            UpdateState(memory.automatic, offered, isDeclined(offered), if (ready != null) UpdateStep.Ready() else UpdateStep.Idle),
        )
    }

    fun setAutomatic(on: Boolean) {
        memory.automatic = on
        _state.update { it.copy(automatic = on) }
    }

    /** The check the user starts: says in [state] whether there is a newer release, or why that isn't known. */
    suspend fun check() {
        if (!begin(UpdateStep.Checking)) return
        orIdle {
            working.withLock {
                step(
                    try {
                        if (offer(releases.newest()) == null) UpdateStep.UpToDate else UpdateStep.Idle
                    } catch (e: ReleasesUnavailable) {
                        UpdateStep.CheckFailed(e.reason)
                    },
                )
            }
        }
    }

    /**
     * The daily check, if it is on. Returns the release to notify, if any: one newer than the app and than
     * every version the user declined. A failure stays silent, and it is left out while something else runs.
     */
    suspend fun checkAutomatically(): AppRelease? {
        if (!memory.automatic || !working.tryLock()) return null
        return try {
            offer(releases.newest())?.takeUnless(::isDeclined)
        } catch (e: ReleasesUnavailable) {
            null
        } finally {
            working.unlock()
        }
    }

    /** "Not now" to [version]: it isn't notified again, but stays offered. */
    fun decline(version: AppVersion) {
        memory.declined = maxOf(version, memory.declined ?: version)
        _state.update { it.copy(declined = isDeclined(it.offered)) }
    }

    /**
     * The update the user confirmed: downloads and checks [version] and hands it to Android ([install]).
     * Does nothing if another version is offered by now.
     */
    suspend fun update(version: AppVersion) {
        val bytes = state.value.offered?.takeIf { it.version == version }?.bytes ?: return
        if (!begin(UpdateStep.Downloading(0, bytes))) return
        orIdle {
            working.withLock {
                // A check that was running may have found another one.
                val release = state.value.offered?.takeIf { it.version == version } ?: return@withLock step(UpdateStep.Idle)
                val problem = download(release)
                step(if (problem == null) UpdateStep.Ready() else UpdateStep.Failed(problem))
            }
        }
        install()
    }

    /** Leaves the checked APK of [release] in [folder], or nothing and says why. */
    private suspend fun download(release: AppRelease): UpdateProblem? {
        val apk = File(folder, "download")
        return try {
            folder.mkdirs()
            val checksum = releases.checksum(release)
            releases.download(release, apk) { step(UpdateStep.Downloading(it, release.bytes)) }
            runInterruptible(Dispatchers.IO) {
                problemWith(apk, checksum).also { problem ->
                    if (problem == null && !apk.renameTo(checkedApk(release))) throw IOException("could not move $apk")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReleasesUnavailable) {
            UpdateProblem.Download(e.reason)
        } catch (e: Exception) {
            // E.g. the system cleared the app's cache.
            UpdateProblem.Download(FailureReason.unexpected(e))
        } finally {
            apk.delete()
        }
    }

    /** Where [release]'s APK is once it passed every check: the name says so after a restart, too. */
    private fun checkedApk(release: AppRelease) = File(folder, "${release.version}.apk")

    /** Why [apk] mustn't be installed, or null if it may. */
    private fun problemWith(apk: File, checksum: String): UpdateProblem? {
        if (sha256(apk) != checksum) return UpdateProblem.WrongChecksum
        val update = apks.read(apk) ?: return UpdateProblem.NotAnApp
        val own = apks.installed()
        return when {
            update.applicationId != own.applicationId -> UpdateProblem.OtherApp
            update.certificates.isEmpty() || update.certificates != own.certificates -> UpdateProblem.OtherCertificate
            update.versionCode <= own.versionCode -> UpdateProblem.NotNewer
            else -> null
        }
    }

    /** Hands the downloaded update to Android, again if the user cancelled there. Not during a Take, which it would end. */
    suspend fun install() {
        val before = _state.getAndUpdate { if (it.step is UpdateStep.Ready) it.copy(step = UpdateStep.Ready(handingOver = true)) else it }.step
        if (before !is UpdateStep.Ready || before.handingOver) return
        try {
            working.withLock {
                // A check that was running may have dropped it for a newer one.
                val release = state.value.takeIf { it.step is UpdateStep.Ready }?.offered ?: return@withLock
                val apk = checkedApk(release)
                when {
                    // The system may clear the app's cache at any time.
                    !apk.isFile -> step(UpdateStep.Idle)
                    mayAskUser() -> installer.install(apk)
                }
            }
        } catch (e: IOException) {
            installationFailed(e.message)
        } finally {
            _state.update { if (it.step is UpdateStep.Ready) it.copy(step = it.step.copy(handingOver = false)) else it }
        }
    }

    /**
     * Whether Android may show its dialog now; asked again just before it opens, since handing over takes a
     * while. Not during a Take: [state] says so then, and the update can be installed after it.
     */
    fun mayAskUser(): Boolean {
        if (!takeInProgress()) return true
        _state.update { if (it.step is UpdateStep.Ready) it.copy(step = it.step.copy(problem = UpdateProblem.TakeInProgress)) else it }
        return false
    }

    /** Android didn't install what [install] handed over, for another reason than the user cancelling. */
    fun installationFailed(detail: String?) {
        val problem = UpdateProblem.Installation(detail)
        val ready = state.value.offered?.let(::checkedApk)?.isFile == true
        step(if (ready) UpdateStep.Ready(problem) else UpdateStep.Failed(problem))
    }

    /** Offers [newest] if it is newer than the app, and returns it then. A download of another release is dropped. */
    private fun offer(newest: AppRelease?): AppRelease? {
        val offered = newest?.takeIf { it.version > installed }
        val changed = offered?.version != state.value.offered?.version
        memory.offered = offered
        _state.update {
            // The user's own check goes on; whatever else there was belonged to the other release.
            val step = if (changed && it.step != UpdateStep.Checking) UpdateStep.Idle else it.step
            it.copy(offered = offered, declined = isDeclined(offered), step = step)
        }
        if (changed) folder.deleteRecursively()
        return offered
    }

    private fun isDeclined(release: AppRelease?): Boolean {
        val declined = memory.declined ?: return false
        return release != null && release.version <= declined
    }

    private fun step(step: UpdateStep) = _state.update { it.copy(step = step) }

    /** Shows [step] and returns true, unless the user started something else that isn't done. */
    private fun begin(step: UpdateStep): Boolean {
        fun UpdateStep.isFree() = this !is UpdateStep.Checking && this !is UpdateStep.Downloading && this !is UpdateStep.Ready
        return _state.getAndUpdate { if (it.step.isFree()) it.copy(step = step) else it }.step.isFree()
    }

    /** Runs [block]; cancelled, nothing is left of what [begin] showed. */
    private suspend fun orIdle(block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        step(UpdateStep.Idle)
        throw e
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                if (Thread.interrupted()) throw InterruptedException("update cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
