package io.github.wellnoted.batchwise.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.wellnoted.batchwise.container
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Runs one sync with the configured server. Does nothing when sync isn't set up. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = applicationContext.container.store
        val client = SyncClient.configured(store) ?: return@withContext Result.success()
        val photosBefore = SyncClient.photosLeft(store)
        val report = runCatching { client.sync(photoBudgetMs = SyncClient.WORKER_DOWNLOAD_BUDGET_MS) }.getOrElse {
            SyncReport(java.time.Instant.now().toString(), error = it.message ?: it::class.simpleName)
        }
        store.setMeta(SyncClient.META_REPORT, AppJson.encodeToString(SyncReport.serializer(), report))
        // Up to date with the household now: avatars picked on this phone in earlier builds can go on their people.
        if (report.error == null) runCatching { store.migrateLocalAvatars() }
        val round = inputData.getInt(ROUND, 0)
        followUp(report, store.outboxSize(), photosBefore, SyncClient.photosLeft(store), round)?.let { again(applicationContext, it, round + 1) }
        // Network trouble is retried with backoff. Anything else (a bad token, say) waits for the user.
        if (report.error != null && runAttemptCount < 5 && (report.error.contains("HTTP 5") || !report.error.startsWith("HTTP"))) Result.retry()
        else Result.success()
    }

    companion object {
        private const val SOON = "sync-soon"
        private const val PERIODIC = "sync-periodic"
        private val NETWORK = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /**
         * Syncs shortly. Edits arrive in bursts (an import commits hundreds of
         * batches), so a pending request is kept rather than replaced, and the
         * sync itself loops until the outbox is empty.
         */
        fun soon(context: Context, delaySeconds: Long = 10) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(NETWORK).setInitialDelay(delaySeconds, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP, request)
        }

        /**
         * Syncs straight away. Replaces a waiting delayed or backed-off sync rather than
         * keeping it, which made the button do nothing. The button is disabled while one runs.
         */
        fun now(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(NETWORK).build()
            WorkManager.getInstance(context).enqueueUniqueWork(SOON, ExistingWorkPolicy.REPLACE, request)
        }

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES).setConstraints(NETWORK).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        private const val ROUND = "round"
        private const val MAX_ROUNDS = 20

        /**
         * Seconds until this sync should be followed by another, or null when the next edit or the periodic sync will do:
         * - edits made while it was busy with photos, which [soon] couldn't queue because this sync was still running
         * - photos still to come (a big library takes several runs), as long as each run gets some of them
         */
        internal fun followUp(report: SyncReport, waitingBatches: Long, photosBefore: Int, photosLeft: Int, round: Int): Long? = when {
            report.error != null || round >= MAX_ROUNDS -> null
            waitingBatches > report.heldBatches -> 5
            photosLeft > 0 && (photosBefore == 0 || photosLeft < photosBefore) -> 60
            else -> null
        }

        /** Queues a sync behind the one that is running, where [soon] would be ignored. Only the worker calls it, once a run. */
        private fun again(context: Context, delaySeconds: Long, round: Int) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(NETWORK).setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setInputData(workDataOf(ROUND to round)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(SOON, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        const val UNIQUE_NOW = SOON
    }
}
