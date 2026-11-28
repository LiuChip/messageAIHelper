package com.example.qqaihelper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.MaintenanceScheduler
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Batch 0 acceptance: cold start migrates legacy memos before any UI read
 * (plan Task 7). AppGraph is the composition root the UI will use, so the
 * migration must run through it — not only in isolated migrator tests.
 */
@RunWith(AndroidJUnit4::class)
class AppGraphMigrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // 用测试 WorkManager 替换真实实例：否则 schedule() 会把周期任务登记进
        // 设备真实 WorkManager，worker 异步执行会重建 schedule.db，污染后续用例
        // （迁移误判“DB 已存在”而跳过）。默认测试配置不实际执行 worker。
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        WorkManager.getInstance(context)
            .cancelUniqueWork(MaintenanceScheduler.WORK_NAME)
            .result
            .get()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        legacyFile().delete()
        File("${legacyFile().absolutePath}.bak").delete()
    }

    @After
    fun tearDown() {
        WorkManager.getInstance(context)
            .cancelUniqueWork(MaintenanceScheduler.WORK_NAME)
            .result
            .get()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        legacyFile().delete()
        File("${legacyFile().absolutePath}.bak").delete()
    }

    @Test
    fun coldStartMigratesBeforeAnyUiRead() {
        val first = memoBlock(summary = "项目评审", category = "日程", time = "2026-10-06 12:00:00")
        val second = memoBlock(summary = "买牛奶", category = "备忘", time = "2026-10-06 13:00:00")
        legacyFile().writeText("$first\n\n$second\n\n")

        val graph = AppGraph(context, fixedClock())
        val result = runBlocking { graph.ensureColdStart() }

        assertEquals(2, result.count)
        // The repositories the UI will read from see both migrated items.
        val effective = graph.items.queryEffective(NOW)
        assertEquals(2, effective.size)
        assertEquals(setOf("项目评审", "买牛奶"), effective.map { it.title }.toSet())
        // Legacy time became created_at; due is the inferred now+180d.
        val inferredDue = ScheduleTime.iso(NOW + TimeUnit.DAYS.toMillis(180))
        assertTrue(effective.all { it.due == inferredDue && it.dueInferred })
        // Source renamed, never deleted.
        assertFalse(legacyFile().exists())
        assertTrue(File("${legacyFile().absolutePath}.bak").isFile)
        graph.close()
    }

    @Test
    fun secondInitializationDoesNotDoubleItems() {
        legacyFile().writeText(memoBlock(summary = "只迁移一次", category = "备忘", time = "2026-10-06 12:00:00") + "\n\n")

        val first = AppGraph(context, fixedClock())
        runBlocking { first.ensureColdStart() }
        // Same instance again.
        val again = runBlocking { first.ensureColdStart() }
        assertEquals(0, again.count)
        // A brand-new instance (simulating process restart) must also not re-import.
        val second = AppGraph(context, fixedClock())
        val secondResult = runBlocking { second.ensureColdStart() }
        assertEquals(0, secondResult.count)

        val count = first.items.queryEffective(NOW).size
        assertEquals("items must never be doubled by re-initialization", 1, count)
        first.close()
        second.close()
    }

    @Test
    fun concurrentColdStartsImportOnce() {
        legacyFile().writeText(memoBlock(summary = "并发冷启动", category = "备忘", time = "2026-10-06 12:00:00") + "\n\n")

        val graph = AppGraph(context, fixedClock())
        val counts = runBlocking {
            (1..5).map { async { graph.ensureColdStart().count } }.awaitAll()
        }

        assertEquals("exactly one cold start may import", 1, counts.sum())
        assertEquals(1, graph.items.queryEffective(NOW).size)
        graph.close()
    }

    @Test
    fun coldStartSchedulesDailyMaintenance() {
        val graph = AppGraph(context, fixedClock())
        runBlocking { graph.ensureColdStart() }

        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(MaintenanceScheduler.WORK_NAME)
            .get()
        assertEquals(1, workInfos.size)
        graph.close()
    }

    @Test
    fun coldStartWithoutLegacyFilesLeavesWorkingEmptyGraph() {
        val graph = AppGraph(context, fixedClock())
        val result = runBlocking { graph.ensureColdStart() }

        assertEquals(0, result.count)
        assertTrue(result.backupPaths.isEmpty())
        // Repositories work on the fresh empty database.
        assertTrue(graph.items.queryEffective(NOW).isEmpty())
        assertTrue(graph.events.listWithSummary().isEmpty())
        graph.close()
    }

    // ==================== helpers ====================

    private fun legacyFile(): File = File(context.filesDir, "memo_list.txt")

    private fun memoBlock(summary: String, category: String, time: String): String =
        """
        来源: QQ
        发送人: 测试
        分类: $category
        时间: $time
        重要性: 中
        摘要: $summary
        内容: 原始消息正文
        """.trimIndent()

    private fun fixedClock(): Clock = object : Clock {
        override fun now(): Long = NOW
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
