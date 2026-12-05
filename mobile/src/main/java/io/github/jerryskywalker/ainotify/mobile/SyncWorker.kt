package io.github.jerryskywalker.ainotify.mobile

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

internal fun syncWorkResult(sync: SyncResult, attempt: Int): Result = when (sync) {
    is SyncResult.Failed -> if (attempt < 3) Result.retry() else Result.failure()
    is SyncResult.Success -> if (sync.hasMore) Result.retry() else Result.success()
    SyncResult.NoSettings -> Result.success()
    SyncResult.SettingsChanged -> if (attempt < 3) Result.retry() else Result.failure()
}

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val eventId = inputData.getString("event_id")
        Log.i("AINotifyWork", "SyncWorker doWork eventId=$eventId attempt=$runAttemptCount")
        return try {
            var fresh = 0
            var sync: SyncResult
            var pages = 0
            do {
                sync = PhoneSync.performSync(applicationContext, notify = true)
                if (sync is SyncResult.Success) fresh += sync.freshCount
                pages++
            } while (pages < 8 && sync is SyncResult.Success && sync.hasMore)
            val result = syncWorkResult(sync, runAttemptCount)
            Log.i("AINotifyWork", "SyncWorker eventId=$eventId result=${result.javaClass.simpleName} fresh=$fresh")
            result
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Log.w("AINotifyWork", "SyncWorker failed before completing sync")
            syncWorkResult(SyncResult.Failed("Worker failure"), runAttemptCount)
        }
    }
}
