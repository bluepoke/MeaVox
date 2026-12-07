// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.schicht8.meavox.MeaVoxApp
import eu.schicht8.meavox.R
import eu.schicht8.meavox.ui.percent
import eu.schicht8.meavox.updates.AppVersion
import eu.schicht8.meavox.updates.UpdateStep
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

/**
 * Downloads the update the user confirmed as a foreground job, so that it goes on when they leave the app
 * (over 100 MB), and hands it to Android's installer. Its progress also shows in Settings.
 */
class UpdateDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = coroutineScope {
        val updates = (applicationContext as MeaVoxApp).container.updates
        val states = updates.appUpdates?.state ?: return@coroutineScope Result.success()
        val version = inputData.getString(VERSION)?.let(AppVersion::parse) ?: return@coroutineScope Result.failure()
        showProgress(0f)
        val notifying = launch {
            states.mapNotNull { (it.step as? UpdateStep.Downloading)?.fraction }.distinctUntilChanged().conflate().collect {
                showProgress(it)
                // Android drops notifications that change more often than a few times a second.
                delay(1_000)
            }
        }
        updates.download(version)
        notifying.cancel()
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0f)

    private suspend fun showProgress(fraction: Float) {
        try {
            setForeground(foregroundInfo(fraction))
        } catch (e: IllegalStateException) {
            // Android 12+ may refuse a foreground service for a job started in the background; it then runs without one.
        }
    }

    private fun foregroundInfo(fraction: Float): ForegroundInfo {
        UpdateNotification.createChannel(applicationContext)
        val resources = applicationContext.resources
        val notification = NotificationCompat.Builder(applicationContext, UpdateNotification.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(resources.getString(R.string.update_notification_downloading, inputData.getString(VERSION).orEmpty()))
            .setContentText(resources.getString(R.string.notification_downloading, percent(resources, fraction)))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, (fraction * 100).toInt(), false)
            .build()
        return ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val NAME = "update-download"
        private const val VERSION = "version"

        fun start(workManager: WorkManager, version: AppVersion) {
            val request = OneTimeWorkRequestBuilder<UpdateDownloadWorker>().setInputData(workDataOf(VERSION to version.toString())).build()
            workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(workManager: WorkManager) {
            workManager.cancelUniqueWork(NAME)
        }
    }
}

/** How much of the download is there, 0..1. */
internal val UpdateStep.Downloading.fraction: Float get() = if (total > 0) (bytes.toFloat() / total).coerceAtMost(1f) else 0f
