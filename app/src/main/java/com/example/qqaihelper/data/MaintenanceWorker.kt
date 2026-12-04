package com.example.qqaihelper.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.qqaihelper.AppLogger
import java.time.ZoneId

/**
 * 每日维护 Worker（DESIGN.md:1085-1089 后台推进 + 1282-1305 事件归档）。
 *
 * 由 [MaintenanceScheduler] 以唯一周期任务调度，不在前台轮询。
 * 成功返回 [Result.success]；任何异常返回 [Result.retry]——
 * [MaintenanceRepository.maintain] 整体在单事务内，失败自动回滚，
 * 不会留下部分推进的状态，重试是安全的。
 */
class MaintenanceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val helper = ScheduleDbHelper(applicationContext)
            try {
                val repository = MaintenanceRepository(helper, ZoneId.systemDefault())
                val changed = repository.maintain(System.currentTimeMillis()) { affectedTaskIds ->
                    val scheduler = com.example.qqaihelper.reminder.ReminderScheduler(applicationContext)
                    affectedTaskIds.forEach { id ->
                        try {
                            scheduler.reconcile(id)
                        } catch (error: Exception) {
                            AppLogger.e("维护已提交，提醒 $id 同步失败: ${error.javaClass.simpleName}")
                        }
                    }
                }
                AppLogger.d("✅ 每日维护完成，变更 $changed 行")
                Result.success()
            } finally {
                helper.close()
            }
        } catch (error: Exception) {
            AppLogger.e("每日维护失败，稍后重试: ${error.message}")
            Result.retry()
        }
    }
}
