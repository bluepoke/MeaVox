// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.IntentCompat
import eu.schicht8.meavox.MeaVoxApp
import eu.schicht8.meavox.updates.ApkInstaller
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** [ApkInstaller] on Android's package installer, which asks the user; [InstallationReceiver] gets its answers. */
internal class AndroidApkInstaller(private val context: Context) : ApkInstaller {
    override suspend fun install(apk: File): Unit = runInterruptible(Dispatchers.IO) {
        try {
            handOver(apk)
        } catch (e: RuntimeException) {
            // E.g. the device's administrator doesn't allow installing apps, or the system has taken the session away.
            throw IOException(e.message, e)
        }
    }

    private fun handOver(apk: File) {
        val installer = context.packageManager.packageInstaller
        // What an earlier attempt left, e.g. when the user left Android's dialog without an answer.
        installer.mySessions.forEach { left -> runCatching { installer.abandonSession(left.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("update", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 1 shl 16) }
                    session.fsync(out)
                }
                session.commit(answerTo(id))
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    // Mutable: Android adds the answer to it.
    private fun answerTo(session: Int) = PendingIntent.getBroadcast(
        context,
        session,
        Intent(context, InstallationReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    ).intentSender
}

/**
 * Android's answers to [AndroidApkInstaller]: first its dialog to show, which also asks to allow installing
 * from MeaVox Max if needed, later the result. In the manifest, because granting that can end the process.
 */
internal class InstallationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updates = (context.applicationContext as MeaVoxApp).container.updates.appUpdates
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // A Take may have begun while the APK was handed over; the next attempt replaces this one.
                if (updates?.mayAskUser() == false) return
                val dialog = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                try {
                    context.startActivity(dialog.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: ActivityNotFoundException) {
                    updates?.installationFailed(e.message)
                }
            }
            // The user cancelled: the update waits in Settings. After a success this process has ended.
            PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_SUCCESS -> Unit
            else -> updates?.installationFailed(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        }
    }
}

/**
 * The app was updated. Being called starts the process, and with it everything [MeaVoxApp] does at a start:
 * Tracks in the Track Pipeline go on where the update stopped them, and the update's APK is deleted.
 */
@SuppressLint("UnsafeProtectedBroadcastReceiver") // Not exported, and it does nothing with the intent.
internal class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
