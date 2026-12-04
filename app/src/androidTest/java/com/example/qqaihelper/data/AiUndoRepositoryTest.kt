package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.qqaihelper.ai.DecisionApplier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiUndoRepositoryTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var repository: AiUndoRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        repository = AiUndoRepository(context, helper, FixedClock(NOW))
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun undoesAllThreeItemsFromLatestAiTransactionAndAuditsThem() {
        val batch = "ai-batch-1"
        createTransaction(batch, createdAt = NOW)
        val ids = (1..3).map { index ->
            createItem(index.toLong(), aiCreated = true)
                .also { audit("ai_create", it, batch, createdAt = NOW + index) }
        }

        val undone = repository.undoLatestBatch()

        assertEquals(3, undone)
        ids.forEach { id ->
            assertNotNull(items().get(id)?.deletedAt)
            assertEquals(1L, count("SELECT COUNT(*) FROM audit_log WHERE action = 'ai_undo' AND item_id = ?", id))
        }
    }

    @Test
    fun neverUndoesManuallyCreatedItems() {
        val batch = "ai-batch-manual-boundary"
        createTransaction(batch, createdAt = NOW)
        val aiId = createItem(1, aiCreated = true)
        val manualId = createItem(2, aiCreated = false)
        audit("ai_create", aiId, batch)
        audit("ai_create", manualId, batch)

        assertEquals(1, repository.undoLatestBatch())

        assertNotNull(items().get(aiId)?.deletedAt)
        assertEquals(null, items().get(manualId)?.deletedAt)
    }

    @Test
    fun repeatedUndoIsIdempotentAndReturnsZero() {
        val batch = "ai-batch-idempotent"
        createTransaction(batch, createdAt = NOW)
        val id = createItem(1, aiCreated = true)
        audit("ai_create", id, batch)
        assertEquals(1, repository.undoLatestBatch())

        assertEquals(0, repository.undoLatestBatch())
        assertEquals(1L, count("SELECT COUNT(*) FROM audit_log WHERE action = 'ai_undo'"))
    }

    @Test
    fun appliesTransactionWithoutItemAuditWhenBatchIdIsOnlyInTransactionRow() {
        val batch = "ai-batch-no-create-audits"
        createTransaction(batch, createdAt = NOW)
        (1..3).map { index -> createItem(index.toLong(), aiCreated = true) }

        assertEquals(3, repository.undoLatestBatch())
        assertEquals(3L, count("SELECT COUNT(*) FROM item WHERE ai_created = 1 AND deleted_at IS NOT NULL"))
        assertEquals(3L, count("SELECT COUNT(*) FROM audit_log WHERE action = 'ai_undo'"))
    }

    @Test
    fun productionCreateWritesUndoableBatchAndSyncsReminderBeforeUndo() {
        val synced = mutableListOf<Item>()
        val applier = DecisionApplier(
            items(), EventRepository(helper), DraftRepository(helper), helper,
            FixedClock(NOW), reminderSync = synced::add
        )
        val request = AnalysisRequest(
            InputSource.TEXT, "明天上午提交材料", null, null, null
        )
        val decision = Decision(
            Action.CREATE, null, 0.95, "明确待办", "提交材料",
            ScheduleTime.iso(NOW + DAY), ItemType.TASK, null, null
        )

        val result = applier.apply(request, decision, emptyList())

        assertEquals(1, result.itemIds.size)
        assertEquals(result.itemIds, synced.map { it.id })
        assertEquals(1L, count("SELECT COUNT(*) FROM change_transaction WHERE status = 'applied'"))
        assertEquals(1L, count(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'ai_create' AND transaction_id IS NOT NULL"
        ))
        assertEquals(1, repository.undoLatestBatch())
        assertNotNull(items().get(result.itemIds.single())?.deletedAt)
        assertEquals(0, repository.undoLatestBatch())
    }

    @Test
    fun emptyAnalysisBatchDoesNotBlockPreviousCreation() {
        val clock = MutableClock(NOW)
        val applier = DecisionApplier(
            items(), EventRepository(helper), DraftRepository(helper), helper, clock
        )
        val createdId = applier.apply(request(), decision(), emptyList()).itemIds.single()
        clock.value = NOW + 1_000
        applier.apply(request(), decision(action = Action.IGNORE), emptyList())

        assertEquals(1, repository.undoLatestBatch())
        assertNotNull(items().get(createdId)?.deletedAt)
    }

    @Test
    fun updateAndDowngradeUndoByExactTransactionAtSameTimestamp() {
        val applier = newApplier()
        val createdId = applier.apply(request(), decision(title = "普通创建"), emptyList()).itemIds.single()
        val eventId = db.insertOrThrow("event", null, ContentValues().apply {
            put("title", "更新目标")
            put("status", "active")
            put("created_at", ScheduleTime.iso(NOW))
        })
        val updatedId = applier.apply(
            request(), decision(Action.UPDATE, eventId, "合法更新"), emptyList()
        ).itemIds.single()
        val downgradeId = applier.apply(
            request(), decision(Action.UPDATE, 999_999L, "目标不存在降级"), emptyList()
        ).itemIds.single()

        assertEquals(1, repository.undoLatestBatch())
        assertNotNull(items().get(downgradeId)?.deletedAt)
        assertEquals(null, items().get(updatedId)?.deletedAt)
        assertEquals(null, items().get(createdId)?.deletedAt)

        assertEquals(1, repository.undoLatestBatch())
        assertNotNull(items().get(updatedId)?.deletedAt)
        assertEquals(null, items().get(createdId)?.deletedAt)
        assertEquals("archived", eventStatus(eventId))

        assertEquals(1, repository.undoLatestBatch())
        assertNotNull(items().get(createdId)?.deletedAt)
    }

    private fun newApplier() = DecisionApplier(
        items(), EventRepository(helper), DraftRepository(helper), helper, FixedClock(NOW)
    )

    private fun request() = AnalysisRequest(InputSource.TEXT, "测试原文", null, null, null)

    private fun decision(
        action: Action = Action.CREATE,
        targetEventId: Long? = null,
        title: String = "AI 创建"
    ) = Decision(
        action, targetEventId, 0.95, "测试决策", title,
        ScheduleTime.iso(NOW + DAY), ItemType.TASK, null, null
    )

    private fun createTransaction(id: String, createdAt: Long) {
        db.insertOrThrow("change_transaction", null, ContentValues().apply {
            put("id", id)
            put("status", "applied")
            put("created_at", ScheduleTime.iso(createdAt))
            put("applied_at", ScheduleTime.iso(createdAt))
        })
    }

    private fun createItem(id: Long, aiCreated: Boolean): Long {
        db.insertOrThrow("item", null, ContentValues().apply {
            put("id", id)
            put("type", "task")
            put("title", "AI 任务 $id")
            put("due", ScheduleTime.iso(NOW + DAY))
            put("done", 0)
            put("ai_created", if (aiCreated) 1 else 0)
            put("created_at", ScheduleTime.iso(NOW))
        })
        return id
    }

    private fun audit(action: String, itemId: Long, transactionId: String?, createdAt: Long = NOW) {
        db.insertOrThrow("audit_log", null, ContentValues().apply {
            put("action", action)
            put("item_id", itemId)
            if (transactionId != null) put("transaction_id", transactionId) else putNull("transaction_id")
            put("reason", "test")
            put("created_at", ScheduleTime.iso(createdAt))
        })
    }

    private fun items(): ItemRepository = ItemRepository(helper)

    private fun eventStatus(id: Long): String = db.rawQuery(
        "SELECT status FROM event WHERE id = ?", arrayOf(id.toString())
    ).use { it.moveToFirst(); it.getString(0) }

    private fun count(sql: String, vararg args: Any): Long =
        db.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use {
            it.moveToFirst()
            it.getLong(0)
        }

    private class MutableClock(var value: Long) : Clock {
        override fun now(): Long = value
    }

    private class FixedClock(private val now: Long) : Clock {
        override fun now(): Long = now
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val DAY = 86_400_000L
    }
}
