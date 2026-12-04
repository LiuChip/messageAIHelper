package com.example.qqaihelper.reminder

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.qqaihelper.AppLogger
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.data.ScheduleDbHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ReminderRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val helper = HomeActivity.graphFor(applicationContext).helper
            if (drain(applicationContext, helper)) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.e("Restore reminder recovery failed: ${error.javaClass.simpleName}")
            Result.retry()
        }
    }

    companion object {
        internal const val WORK_NAME = "restore-reminder-recovery"

        internal fun enqueueIfPending(context: Context, helper: ScheduleDbHelper) {
            if (!ReminderRecoveryStore.hasPending(helper.readableDatabase)) return
            // KEEP could drop a restore committed after a running worker took its snapshot.
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ReminderRecoveryWorker>().build()
            )
        }

        internal fun drain(context: Context, helper: ScheduleDbHelper): Boolean {
            val scheduler = ReminderScheduler(context)
            val db = helper.writableDatabase
            return ReminderRecoveryStore.drain(db) { scheduler.reconcile(db, it, restoreReplay = true) }
        }
    }
}
