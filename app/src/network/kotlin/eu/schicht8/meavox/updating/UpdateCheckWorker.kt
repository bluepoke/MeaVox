// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updating

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.schicht8.meavox.MeaVoxApp
import java.util.concurrent.TimeUnit

/** The automatic check for updates (#61): about once a day while there is a network. If it fails, the next day's is soon enough. */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as MeaVoxApp).container.updates.checkAutomatically()
        return Result.success()
    }

    companion object {
        private const val NAME = "update-check"

        /** Checks daily from now on, unless it does already. */
        fun schedule(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            workManager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun cancel(workManager: WorkManager) {
            workManager.cancelUniqueWork(NAME)
        }
    }
}
