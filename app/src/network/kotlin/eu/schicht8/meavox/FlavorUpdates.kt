// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.work.WorkManager
import eu.schicht8.meavox.ui.settings.UpdateSettings
import eu.schicht8.meavox.updates.AppRelease
import eu.schicht8.meavox.updates.AppUpdates
import eu.schicht8.meavox.updates.AppVersion
import eu.schicht8.meavox.updates.GitHubReleases
import eu.schicht8.meavox.updates.UpdateStep
import eu.schicht8.meavox.updates.updatesFromGitHub
import eu.schicht8.meavox.updating.AndroidApkInstaller
import eu.schicht8.meavox.updating.AndroidApkReader
import eu.schicht8.meavox.updating.PreferencesUpdateMemory
import eu.schicht8.meavox.updating.UpdateCheckWorker
import eu.schicht8.meavox.updating.UpdateDownloadWorker
import eu.schicht8.meavox.updating.UpdateNotification
import java.io.File

/**
 * MeaVox Max updates itself from GitHub Releases (#61, ADR 25), unless F-Droid does: the check the user
 * starts in Settings or lets run daily, its notification, and the download as a foreground job.
 */
internal class FlavorUpdates(private val context: Context, private val takeInProgress: () -> Boolean) {
    private val workManager by lazy { WorkManager.getInstance(context) }
    private val notification by lazy { UpdateNotification(context) }

    /** Null if this installation isn't updated from GitHub Releases. Reads the disk on first use. */
    val appUpdates: AppUpdates? by lazy {
        val apks = AndroidApkReader(context)
        if (!updatesFromGitHub(apks.installer(), apks.installed().certificates)) return@lazy null
        AppUpdates(
            installed = checkNotNull(AppVersion.parse(BuildConfig.VERSION_NAME)) { BuildConfig.VERSION_NAME },
            releases = GitHubReleases(),
            apks = apks,
            installer = AndroidApkInstaller(context),
            memory = PreferencesUpdateMemory(context),
            folder = File(context.cacheDir, "update"),
            takeInProgress = takeInProgress,
        )
    }

    /** At the start of the process, also the first one after an update: clears what is left of the update before. */
    fun start() {
        val state = appUpdates?.state?.value ?: return UpdateCheckWorker.cancel(workManager)
        if (state.offered == null) notification.cancel()
        if (state.automatic) UpdateCheckWorker.schedule(workManager)
    }

    fun setAutomatic(on: Boolean) {
        appUpdates?.setAutomatic(on)
        if (on) UpdateCheckWorker.schedule(workManager) else UpdateCheckWorker.cancel(workManager)
    }

    /** The check the user starts. */
    suspend fun check() {
        appUpdates?.check()
    }

    /** The daily check. */
    suspend fun checkAutomatically() {
        appUpdates?.checkAutomatically()?.let(notification::showFound)
    }

    /** "Not now", in Settings or on the notification. */
    fun decline(version: AppVersion) {
        appUpdates?.decline(version)
        notification.cancel()
    }

    /** The user confirmed [release]: it is downloaded as a foreground job, which calls [download]. */
    fun startUpdate(release: AppRelease) {
        notification.cancel()
        UpdateDownloadWorker.start(workManager, release.version)
    }

    /** Downloads and installs [version]. If Android can't show its dialog because the app isn't on screen, a notification says it is ready. */
    suspend fun download(version: AppVersion) {
        val updates = appUpdates ?: return
        updates.update(version)
        val state = updates.state.value
        if (state.step is UpdateStep.Ready && !isOnScreen()) state.offered?.let(notification::showReady)
    }

    private fun isOnScreen(): Boolean {
        val process = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        return process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    fun cancelDownload() = UpdateDownloadWorker.cancel(workManager)

    /** Opens Android's installer again, with the update that is downloaded. */
    suspend fun install() {
        notification.cancel()
        appUpdates?.install()
    }

    /** [intent] comes from tapping the notification. */
    fun isAskedFor(intent: Intent): Boolean = intent.action == UpdateNotification.ACTION_SHOW

    /** The updates' part of Settings; nothing if this installation isn't updated from GitHub Releases. */
    @Composable
    fun Settings() {
        appUpdates?.let { UpdateSettings(this, it.state) }
    }
}
