// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import eu.schicht8.meavox.MainActivity
import eu.schicht8.meavox.MeaVoxApp
import eu.schicht8.meavox.R
import eu.schicht8.meavox.updates.AppRelease
import eu.schicht8.meavox.updates.AppVersion

/**
 * Says that the automatic check found an update (#61), or that the download of one is ready while the app
 * isn't on screen. Tapping it opens the update in Settings. Without the notification permission Android
 * drops it, and only Settings shows the update.
 */
internal class UpdateNotification(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** "Not now" and swiping it away both decline the version ([UpdateDeclinedReceiver]). */
    fun showFound(release: AppRelease) {
        val decline = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, UpdateDeclinedReceiver::class.java).putExtra(UpdateDeclinedReceiver.VERSION, release.version.toString()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        show(context.getString(R.string.update_notification_title, release.version.toString()), context.getString(R.string.update_notification_text)) {
            setDeleteIntent(decline).addAction(0, context.getString(R.string.notifications_not_now), decline)
        }
    }

    fun showReady(release: AppRelease) =
        show(context.getString(R.string.update_notification_ready_title, release.version.toString()), context.getString(R.string.update_notification_ready_text)) {}

    private fun show(title: String, text: String, more: NotificationCompat.Builder.() -> Unit) {
        createChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).setAction(ACTION_SHOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .apply(more)
            .build()
        manager.notify(TAG, 0, notification)
    }

    fun cancel() = manager.cancel(TAG, 0)

    companion object {
        const val ACTION_SHOW = "eu.schicht8.meavox.SHOW_UPDATE"
        const val CHANNEL = "updates"
        private const val TAG = "update"

        /** Created again each time, which keeps the channel's name in the user's current language. */
        fun createChannel(context: Context) {
            val name = context.getString(R.string.update_notification_channel)
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
        }
    }
}

/** "Not now" on the notification, or swiping it away. */
internal class UpdateDeclinedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val version = intent.getStringExtra(VERSION)?.let(AppVersion::parse) ?: return
        (context.applicationContext as MeaVoxApp).container.updates.decline(version)
    }

    companion object {
        const val VERSION = "version"
    }
}
