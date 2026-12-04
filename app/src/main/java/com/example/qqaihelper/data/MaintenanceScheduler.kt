package com.example.qqaihelper.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration

/**
 * 调度每日维护（DESIGN.md:1085-1089），取代前台轮询服务。
 *
 * - 唯一周期任务 [WORK_NAME]：重复 [schedule] 调用幂等，不会堆叠多条工作链。
 * - **无约束**：紧急分析不能推迟，维护任务不等待充电/空闲/电量。
 * - 24 小时周期；开机后由 BootReceiver 重新 [schedule]（WorkManager 自身也会
 *   持久化周期任务，这里是显式恢复，幂等安全）。
 */
object MaintenanceScheduler {

    const val WORK_NAME = "schedule_maintenance"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<MaintenanceWorker>(Duration.ofDays(1))
            .setConstraints(Constraints.NONE)
            .addTag(WORK_NAME)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}
