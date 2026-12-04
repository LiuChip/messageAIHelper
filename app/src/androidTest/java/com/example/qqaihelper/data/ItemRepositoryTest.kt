package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for the single effective-set query (DESIGN.md:1269-1333)
 * and the Item/Event repository contracts. Runs against real Android SQLite.
 *
 * Time helpers reuse the production [ScheduleTime] (androidTest is a friend
 * module and can see `internal`), so the tests can never drift from the
 * normalized ISO-8601 UTC format the repositories actually store.
 */
@RunWith(AndroidJUnit4::class)
class ItemRepositoryTest {

    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var items: ItemRepository
    private lateinit var events: EventRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        items = ItemRepository(helper)
        events = EventRepository(helper)
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    // ==================== effective set: the five rules ====================

    @Test
    fun effectiveQueryImplementsAllFiveRules() {
        // The 9-sample validation table from DESIGN.md:1312-1322, with the four
        // effective rows given staggered times so the result order (6,4,2,1)
        // differs from id order — this genuinely exercises ORDER BY
        // COALESCE(next_occurrence, due), id rather than only the id tie-break.
        insertItemRaw(id = 1, type = "schedule", title = "华为笔试", due = iso(FUTURE + 4 * MIN))
        insertItemRaw(
            id = 2, type = "schedule", title = "软件工程导论", due = iso(PAST),
            nextOccurrence = iso(FUTURE + 3 * MIN), rrule = "FREQ=WEEKLY;BYDAY=MO"
        )
        insertItemRaw(id = 3, type = "schedule", title = "上周的会", due = iso(PAST))
        insertItemRaw(id = 4, type = "task", title = "改简历", due = iso(FUTURE + 2 * MIN))
        insertItemRaw(id = 5, type = "task", title = "投 10 家", due = iso(FUTURE), done = 1)
        insertItemRaw(
            id = 6, type = "memo", title = "已投 15 家", due = iso(FUTURE + 1 * MIN),
            dueInferred = 1, dueRaw = "近期"
        )
        insertItemRaw(id = 7, type = "memo", title = "被删的备忘", due = iso(FUTURE), deletedAt = iso(NOW))
        insertItemRaw(id = 8, type = "memo", title = "被合并的备忘", due = iso(FUTURE), mergedInto = 6)
        val archivedEvent = insertEventRaw(title = "旧事件", status = "archived")
        insertItemRaw(id = 9, type = "schedule", title = "旧事件里的日程", due = iso(FUTURE), eventId = archivedEvent)

        val effective = items.queryEffective(NOW)

        // Effective ids are exactly {1,2,4,6}; ordered by effective time then id.
        assertEquals(listOf(6L, 4L, 2L, 1L), effective.map { it.id })
    }

    @Test
    fun repeatingScheduleStaysEffectiveAfterFirstDuePasses() {
        // Repository-level restatement of sample 2: due in the past but
        // next_occurrence in the future keeps a repeating schedule effective.
        val id = items.create(
            item(
                type = ItemType.SCHEDULE, title = "每周例会",
                due = iso(PAST), nextOccurrence = iso(FUTURE), rrule = "FREQ=WEEKLY;BYDAY=MO"
            ),
            NOW
        )
        val effective = items.queryEffective(NOW)
        assertTrue(effective.any { it.id == id })
        // due itself is never rewritten by validity queries.
        assertEquals(iso(PAST), items.get(id)?.due)
    }

    @Test
    fun effectiveQueryHasNoTopNOrTimeWindowLimit() {
        // 120 effective items must all come back — the iron law forbids truncation.
        repeat(120) { index ->
            insertItemRaw(
                id = (index + 1).toLong(), type = "task", title = "任务$index",
                due = iso(FUTURE + TimeUnit.MINUTES.toMillis(index.toLong()))
            )
        }
        assertEquals(120, items.queryEffective(NOW).size)
    }

    // ==================== due inference contract ====================

    @Test
    fun dueInferenceUsesExactly180Days() {
        val inferredDue = iso(NOW + TimeUnit.DAYS.toMillis(180))
        val id = items.create(
            item(
                type = ItemType.MEMO, title = "近期交周报",
                due = inferredDue, dueInferred = true, dueRaw = "近期"
            ),
            NOW
        )
        val loaded = items.get(id)
        assertNotNull(loaded)
        assertEquals(inferredDue, loaded!!.due)
        assertTrue(loaded.dueInferred)
        assertEquals("近期", loaded.dueRaw)
        // Exactly now + 180 days, stored as normalized ISO text (never epoch).
        assertEquals(NOW + TimeUnit.DAYS.toMillis(180), ScheduleTime.epoch(loaded.due))
        assertTrue(loaded.due.matches(ScheduleTime.PATTERN))
    }

    // ==================== CRUD, soft delete, transactions ====================

    @Test
    fun crudIsSoftDeleteAndTransactional() {
        val eventId = events.create(event(title = "秋招"), NOW)
        val id = items.create(
            item(eventId = eventId, type = ItemType.TASK, title = "改简历", due = iso(FUTURE)),
            NOW
        )

        // create → visible in effective set
        assertTrue(items.queryEffective(NOW).any { it.id == id })
        val originalCreatedAt = items.get(id)!!.createdAt

        // update → title changed, physical row updated, created_at preserved
        val original = items.get(id)!!
        items.update(
            original.copy(title = "改简历 v2", createdAt = "1999-01-01T00:00:00.000Z", updatedAt = iso(NOW + 1000)),
            NOW + 1000
        )
        val updated = items.get(id)!!
        assertEquals("改简历 v2", updated.title)
        assertEquals("update must never overwrite created_at", originalCreatedAt, updated.createdAt)

        // setDone → leaves effective set but row physically remains
        items.setDone(id, done = true, now = NOW + 2000)
        assertFalse(items.queryEffective(NOW).any { it.id == id })
        val doneRow = items.get(id)
        assertNotNull(doneRow)
        assertTrue(doneRow!!.done)

        // setDone(false) → effective again
        items.setDone(id, done = false, now = NOW + 3000)
        assertTrue(items.queryEffective(NOW).any { it.id == id })

        // softDelete → leaves effective set, physical row remains with deleted_at set
        items.softDelete(id, now = NOW + 4000)
        assertFalse(items.queryEffective(NOW).any { it.id == id })
        val deleted = items.get(id)
        assertNotNull("soft delete must not remove the physical row", deleted)
        assertEquals(iso(NOW + 4000), deleted!!.deletedAt)
        assertEquals(1L, longQuery("SELECT COUNT(*) FROM item WHERE id = ?", id.toString()))
    }

    @Test
    fun setDoneAtomicallyArchivesEventWithoutEffectiveChildren() {
        val eventId = events.create(event(title = "只有一个任务"), NOW)
        val id = items.create(
            item(eventId = eventId, type = ItemType.TASK, title = "唯一任务", due = iso(FUTURE)),
            NOW
        )
        assertEquals("active", events.get(eventId)?.status)

        items.setDone(id, done = true, now = NOW)

        // Item update and event archive happen in one transaction.
        assertEquals("archived", events.get(eventId)?.status)
        assertFalse(items.queryEffective(NOW).any { it.id == id })
    }

    @Test
    fun attachToMissingEventFailsAndLeavesItemUntouched() {
        val id = items.create(item(type = ItemType.TASK, title = "孤儿", due = iso(FUTURE)), NOW)
        try {
            events.attach(id, eventId = 99999, now = NOW)
            fail("Foreign key must reject attach to a missing event")
        } catch (_: SQLiteConstraintException) {
            // expected
        }
        assertNull(items.get(id)?.eventId)
    }

    // ==================== EventRepository ====================

    @Test
    fun eventSummaryCountsMatchView() {
        val eventId = events.create(event(title = "招聘", category = "招聘"), NOW)
        items.create(item(eventId = eventId, type = ItemType.SCHEDULE, title = "笔试", due = iso(FUTURE)), NOW)
        items.create(item(eventId = eventId, type = ItemType.TASK, title = "准备", due = iso(FUTURE)), NOW)
        val doneId = items.create(item(eventId = eventId, type = ItemType.TASK, title = "投递", due = iso(FUTURE)), NOW)
        items.create(item(eventId = eventId, type = ItemType.MEMO, title = "备注", due = iso(FUTURE)), NOW)
        items.setDone(doneId, done = true, now = NOW)

        val summary = events.listWithSummary().single { it.id == eventId }
        assertEquals("招聘", summary.title)
        assertEquals("招聘", summary.category)
        assertEquals(4, summary.itemCount)
        assertEquals(1, summary.scheduleCount)
        assertEquals(2, summary.taskCount)
        assertEquals(1, summary.taskDone)
        assertEquals(1, summary.taskOpen)
    }

    @Test
    fun emptyEventStaysActiveAndArchiveFlipsWithChildren() {
        // A brand-new empty container stays active (design-notes:105).
        val eventId = events.create(event(title = "空容器"), NOW)
        assertEquals("active", events.get(eventId)?.status)

        // Attach a valid item → still active.
        val id = items.create(item(type = ItemType.TASK, title = "挂进来", due = iso(FUTURE)), NOW)
        events.attach(id, eventId, NOW)
        assertEquals("active", events.get(eventId)?.status)

        // Detach → event has no children at all; status is unchanged (stays active).
        events.detach(id, NOW)
        assertEquals("active", events.get(eventId)?.status)

        // Attach again, then soft delete → has children, none effective → archived.
        events.attach(id, eventId, NOW)
        items.softDelete(id, now = NOW)
        assertEquals("archived", events.get(eventId)?.status)

        // A new effective child flips it back to active automatically.
        val newId = items.create(
            item(eventId = eventId, type = ItemType.SCHEDULE, title = "新日程", due = iso(FUTURE)),
            NOW
        )
        assertEquals("active", events.get(eventId)?.status)
        assertTrue(items.queryEffective(NOW).any { it.id == newId })
    }

    @Test
    fun renameAndManualArchiveUnarchive() {
        val eventId = events.create(event(title = "旧名"), NOW)
        events.rename(eventId, "新名", NOW)
        assertEquals("新名", events.get(eventId)?.title)
        assertEquals(iso(NOW), events.get(eventId)?.updatedAt)

        events.archive(eventId, NOW)
        assertEquals("archived", events.get(eventId)?.status)

        events.unarchive(eventId, NOW)
        assertEquals("active", events.get(eventId)?.status)
    }

    @Test
    fun itemsInsideManuallyArchivedEventLeaveEffectiveSet() {
        val eventId = events.create(event(title = "手动归档"), NOW)
        val id = items.create(
            item(eventId = eventId, type = ItemType.SCHEDULE, title = "未来日程", due = iso(FUTURE)),
            NOW
        )
        assertTrue(items.queryEffective(NOW).any { it.id == id })

        events.archive(eventId, NOW)

        // Rule ⑤: an unexpired item inside an archived event is NOT effective.
        assertFalse(items.queryEffective(NOW).any { it.id == id })
    }

    // ==================== reminder persistence ====================

    @Test
    fun futureTaskRecordsAndCompletesReminderInsideRepositoryWrites() {
        val id = items.create(item(type = ItemType.TASK, title = "到期提醒"), NOW)
        assertEquals(iso(FUTURE), reminderTrigger(id))

        items.setDone(id, done = true, now = NOW)
        assertNull("完成必须在同一事务内删除 reminder", reminderTrigger(id))

        items.setDone(id, done = false, now = NOW)
        assertEquals("重新打开必须恢复提醒", iso(FUTURE), reminderTrigger(id))
    }

    @Test
    fun softDeleteClearsReminderAndUpdateToMemoStopsIt() {
        val id = items.create(item(type = ItemType.TASK, title = "类型切换"), NOW)
        val current = requireNotNull(items.get(id))

        items.update(current.copy(type = ItemType.MEMO), NOW)
        assertNull("task 改 memo 必须删除 reminder", reminderTrigger(id))

        items.update(requireNotNull(items.get(id)).copy(type = ItemType.TASK), NOW)
        assertEquals(iso(FUTURE), reminderTrigger(id))
        items.softDelete(id, NOW)
        assertNull("软删除必须同步删除 reminder", reminderTrigger(id))
    }

    @Test
    fun pastDueTaskDoesNotPersistReminder() {
        val id = items.create(item(type = ItemType.TASK, due = iso(NOW - 1)), NOW)
        assertNull(reminderTrigger(id))
    }

    // ==================== helpers ====================

    private fun reminderTrigger(id: Long): String? = db.rawQuery(
        "SELECT trigger_at FROM reminder WHERE item_id = ?", arrayOf(id.toString())
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    private fun insertEventRaw(title: String, status: String = "active"): Long =
        db.insertOrThrow(
            "event", null,
            ContentValues().apply {
                put("title", title)
                put("status", status)
                put("created_at", iso(NOW))
            }
        )

    private fun insertItemRaw(
        id: Long,
        type: String,
        title: String,
        due: String,
        eventId: Long? = null,
        done: Int = 0,
        nextOccurrence: String? = null,
        rrule: String? = null,
        deletedAt: String? = null,
        mergedInto: Long? = null,
        dueInferred: Int = 0,
        dueRaw: String? = null
    ) {
        db.insertOrThrow(
            "item", null,
            ContentValues().apply {
                put("id", id)
                if (eventId != null) put("event_id", eventId) else putNull("event_id")
                put("type", type)
                put("title", title)
                put("due", due)
                put("due_inferred", dueInferred)
                if (dueRaw != null) put("due_raw", dueRaw)
                if (nextOccurrence != null) put("next_occurrence", nextOccurrence)
                if (rrule != null) put("rrule", rrule)
                put("done", done)
                if (deletedAt != null) put("deleted_at", deletedAt)
                if (mergedInto != null) put("merged_into", mergedInto)
                put("created_at", iso(NOW))
            }
        )
    }

    private fun item(
        id: Long = 0,
        eventId: Long? = null,
        type: ItemType = ItemType.SCHEDULE,
        title: String = "测试条目",
        due: String = iso(FUTURE),
        dueInferred: Boolean = false,
        dueRaw: String? = null,
        nextOccurrence: String? = null,
        rrule: String? = null,
        done: Boolean = false,
        content: String? = null,
        sourceItems: String? = null,
        mergedInto: Long? = null,
        deletedAt: String? = null,
        sourceApp: String? = null,
        sourceSender: String? = null,
        importance: String? = null,
        aiCreated: Boolean = false,
        createdAt: String = iso(NOW),
        updatedAt: String? = null
    ) = Item(
        id = id, eventId = eventId, type = type, title = title, due = due,
        dueInferred = dueInferred, dueRaw = dueRaw, nextOccurrence = nextOccurrence,
        rrule = rrule, done = done, content = content, sourceItems = sourceItems,
        mergedInto = mergedInto, deletedAt = deletedAt, sourceApp = sourceApp,
        sourceSender = sourceSender, importance = importance, aiCreated = aiCreated,
        createdAt = createdAt, updatedAt = updatedAt
    )

    private fun event(
        id: Long = 0,
        title: String,
        category: String? = null,
        status: String = "active",
        startAt: String? = null,
        endAt: String? = null,
        mergedFrom: String? = null,
        createdAt: String = iso(NOW),
        updatedAt: String? = null
    ) = Event(
        id = id, title = title, category = category, status = status,
        startAt = startAt, endAt = endAt, mergedFrom = mergedFrom,
        createdAt = createdAt, updatedAt = updatedAt
    )

    private fun longQuery(sql: String, vararg args: String): Long =
        db.rawQuery(sql, args).use { c ->
            c.moveToFirst()
            c.getLong(0)
        }

    private fun iso(millis: Long): String = ScheduleTime.iso(millis)

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val MIN = 60_000L
        val FUTURE: Long = NOW + TimeUnit.DAYS.toMillis(1)
        val PAST: Long = NOW - TimeUnit.DAYS.toMillis(1)
    }
}
