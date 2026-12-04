package com.example.qqaihelper.data

import android.content.Context
import com.example.qqaihelper.AppLogger
import com.example.qqaihelper.ai.AnalysisCoordinator
import com.example.qqaihelper.ai.DecisionApplier
import com.example.qqaihelper.ai.DeferredLlmClient
import com.example.qqaihelper.ai.OpenAiCompatibleClient
import com.example.qqaihelper.reminder.ReminderRecoveryWorker
import com.example.qqaihelper.reminder.ReminderScheduler
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 应用组合根（plan Task 7 / DESIGN.md:2529-2533 批 0）。
 *
 * 职责：
 *  - 持有 schedule.db 的单一 [ScheduleDbHelper] 与各仓库（后续批次的 UI/分析
 *    都从这里取依赖，不再各自 new helper）；
 *  - [ensureColdStart]：幂等冷启动入口——先跑一次性旧备忘迁移（②），
 *    再登记每日维护任务（④）。必须在 IO 线程调用（内部已切换），
 *    UI 只 await 结果，绝不在主线程读 SQLite；
 *  - 并发安全：互斥 + 已初始化闸门，多个调用方同时触发也只迁移一次。
 *
 * 迁移失败会向上抛出：此时 DB 已被清理（LegacyMemoMigrator 契约），
 * 下次冷启动可重试；调度维护失败只记日志，不阻断启动。
 */
class AppGraph(
    context: Context,
    val clock: Clock = SystemClock
) {
    private val appContext: Context = context.applicationContext

    /** 组合根持有的应用上下文（撤销入口等需要 Context 的组件复用）。 */
    val appContextValue: Context get() = appContext

    /** 单一数据库助手：全应用共享，避免多连接 WAL 竞争。 */
    val helper: ScheduleDbHelper = ScheduleDbHelper(appContext)

    val items: ItemRepository = ItemRepository(helper)
    val events: EventRepository = EventRepository(helper)
    private val profiles: ProfileRepository = ProfileRepository(helper)
    private val drafts: DraftRepository = DraftRepository(helper)

    /** 延迟到第一次分析才读取 AI 配置，冷启动和无配置测试不触网。 */
    val analysisCoordinator: AnalysisCoordinator by lazy {
        AnalysisCoordinator(
            items, profiles,
            // 从组合根构造 ViewModel 时不触发配置解析：未配置 API 的
            // 新装机也能打开录入页，错误推迟到真正点「分析」时才呈现。
            DeferredLlmClient { OpenAiCompatibleClient.from(appContext) },
            clock
        )
    }
    val decisionApplier: DecisionApplier by lazy {
        val scheduler = ReminderScheduler(appContext)
        DecisionApplier(
            itemRepository = items,
            eventRepository = events,
            draftRepository = drafts,
            helper = helper,
            clock = clock,
            reminderSync = { item -> scheduler.sync(item) }
        )
    }

    private val coldStartMutex = Mutex()
    private val coldStartDone = AtomicBoolean(false)

    /**
     * 幂等冷启动：旧 memo 一次性迁移 + 每日维护调度。
     * 返回迁移结果；已初始化过则返回空结果，绝不重复导入。
     */
    suspend fun ensureColdStart(): LegacyMemoMigrator.MigrationResult =
        coldStartMutex.withLock {
            if (coldStartDone.get()) {
                return@withLock LegacyMemoMigrator.MigrationResult(0, emptyList())
            }
            val migration = withContext(Dispatchers.IO) {
                LegacyMemoMigrator(appContext, helper, clock).migrateIfNeeded()
            }
            if (migration.count > 0) {
                AppLogger.d("冷启动迁移旧备忘 ${migration.count} 条")
            }
            try {
                MaintenanceScheduler.schedule(appContext)
            } catch (error: Exception) {
                // 调度失败不阻断启动：WorkManager 会随下次冷启动重试。
                AppLogger.e("每日维护调度失败: ${error.message}")
            }
            try {
                withContext(Dispatchers.IO) { ReminderRecoveryWorker.enqueueIfPending(appContext, helper) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogger.e("还原后提醒恢复调度失败: ${error.javaClass.simpleName}")
            }
            coldStartDone.set(true)
            migration
        }

    /** 仅用于测试清理；生产进程存活期间 helper 常驻。 */
    fun close() {
        helper.close()
    }

    /** 生产时钟。 */
    object SystemClock : Clock {
        override fun now(): Long = System.currentTimeMillis()
    }
}
