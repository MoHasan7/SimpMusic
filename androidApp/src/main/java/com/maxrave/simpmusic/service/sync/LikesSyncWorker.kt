/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.service.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.likes.AccountLikes
import com.maxrave.simpmusic.fix.likes.LIKES_TAG
import java.util.concurrent.TimeUnit

/**
 * SimpMusic Fix: likes sync in the background, only on a network. Every 6 h: queued heart changes,
 * then Liked music (full sync with unlikes). After a failed send: a one-time retry (backoff).
 */
class LikesSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        try {
            AccountLikes.tick()
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Logger.e(LIKES_TAG, "background sync failed: ${e.message}")
            Result.retry()
        }
}

object LikesSyncScheduler {
    private const val PERIODIC = "fix_likes_sync"
    private const val RETRY = "fix_likes_retry"

    private val onNetwork get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun install(context: Context) {
        val app = context.applicationContext
        val periodic =
            PeriodicWorkRequestBuilder<LikesSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(onNetwork)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
        // KEEP: an app start must not restart the 6 h period.
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic)
        AccountLikes.retryLater = {
            val retry =
                OneTimeWorkRequestBuilder<LikesSyncWorker>()
                    .setConstraints(onNetwork)
                    .setInitialDelay(2, TimeUnit.MINUTES)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                    .build()
            WorkManager.getInstance(app).enqueueUniqueWork(RETRY, ExistingWorkPolicy.KEEP, retry)
        }
        AccountLikes.install()
    }
}
