package io.github.jerryskywalker.ainotify.wear

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class WatchSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            inputData.getString("paired_node")?.let {
                return@withContext if (WatchFeeds.catchUp(applicationContext, it)) Result.success() else Result.retry()
            }
            var fresh = 0
            repeat(10) {
                val page = WatchSync.page(applicationContext) ?: return@withContext Result.success()
                fresh += page.freshCount
                if (!page.hasMore) {
                    Log.i("AINotifyWearWork", "result=success attempt=$runAttemptCount fresh=$fresh")
                    return@withContext Result.success()
                }
            }
            Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Watch.status.value = ReceiveStatus.RETRYING_RELAY
            Log.i("AINotifyWearWork", "result=retry attempt=$runAttemptCount")
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun enqueuePaired(context: Context, node: String) {
            val request = OneTimeWorkRequestBuilder<WatchSyncWorker>()
                .setInputData(workDataOf("paired_node" to node)).build()
            WorkManager.getInstance(context).enqueueUniqueWork("ainotify-paired-$node", ExistingWorkPolicy.KEEP, request)
        }
        fun setManagedDirect(context: Context, active: Boolean) {
            val manager = WorkManager.getInstance(context)
            val name = "ainotify-managed-direct"
            if (!active) {
                manager.cancelUniqueWork(name)
                return
            }
            val request = PeriodicWorkRequestBuilder<WatchSyncWorker>(15, TimeUnit.MINUTES).build()
            manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<WatchSyncWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            // A local Relay can be reachable before Wear has a validated default network.
            // The HTTP request and retry policy determine actual Relay reachability.
            if (Build.VERSION.SDK_INT >= 31) {
                request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            WorkManager.getInstance(context).enqueue(request.build())
        }
    }
}
