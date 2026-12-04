package com.example.qqaihelper.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EventArchiveOverrideTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var events: EventRepository
    private lateinit var items: ItemRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        events = EventRepository(helper)
        items = ItemRepository(helper)
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun manualArchiveSurvivesChildWritesUntilExplicitUnarchive() {
        val eventId = createEvent()
        val firstId = addChild(eventId)
        events.archive(eventId, now)
        val secondId = addChild(eventId)

        assertEquals("archived", events.get(eventId)?.status)
        assertTrue(items.queryEffective(now).isEmpty())

        events.unarchive(eventId, now)
        assertEquals(listOf(firstId, secondId), items.queryEffective(now).map { it.id })
    }

    @Test
    fun dailyMaintenanceRevivesAutoArchivedEventButNotManuallyArchivedEvent() {
        val manual = createEvent()
        val automatic = createEvent()
        val manualChild = addChild(manual)
        val automaticChild = addChild(automatic)
        events.archive(manual, now)
        // Simulate the pre-maintenance state of an automatically archived event with a newly
        // effective child (e.g. after advancing next_occurrence).
        helper.writableDatabase.execSQL("UPDATE event SET status = 'archived' WHERE id = ?", arrayOf(automatic))

        val maintenance = MaintenanceRepository(helper)
        maintenance.maintain(now)
        assertEquals("archived", events.get(manual)?.status)
        assertEquals("active", events.get(automatic)?.status)
        assertEquals(listOf(automaticChild), items.queryEffective(now).map { it.id })

        events.unarchive(manual, now)
        maintenance.maintain(now + 120_000)
        assertEquals("archived", events.get(manual)?.status)
        assertTrue(items.queryEffective(now + 120_000).isEmpty())

        // The earlier manual archive must no longer guard automatic revival.
        addChild(manual, now + 120_000)
        assertEquals("active", events.get(manual)?.status)
        assertEquals(manual, items.get(manualChild)?.eventId)
    }

    @Test
    fun manualArchiveAndMovesRecalculateStoredReminders() {
        val eventId = createEvent()
        val otherEvent = createEvent()
        val taskId = addChild(eventId, type = ItemType.TASK)
        assertTrue(hasReminder(taskId))

        events.archive(eventId, now)
        assertEquals(false, hasReminder(taskId))
        events.unarchive(eventId, now)
        assertTrue(hasReminder(taskId))

        events.archive(otherEvent, now)
        events.moveItems(listOf(taskId), otherEvent, now)
        assertEquals(false, hasReminder(taskId))
        events.detach(taskId, now)
        assertTrue(hasReminder(taskId))
    }

    @Test
    fun failureOfSecondAuditRollsBackTheWholeBatch() {
        val destination = createEvent()
        val first = addChild(null)
        val second = addChild(null)
        val db = helper.writableDatabase
        db.execSQL(
            """CREATE TRIGGER refuse_second_audit BEFORE INSERT ON audit_log
               WHEN NEW.item_id = $second BEGIN SELECT RAISE(ABORT, 'reject test audit'); END"""
        )

        assertThrows(SQLiteConstraintException::class.java) {
            events.moveItems(listOf(first, second), destination, now)
        }
        assertEquals(listOf(null, null), listOf(items.get(first)?.eventId, items.get(second)?.eventId))
        db.rawQuery("SELECT id FROM audit_log UNION ALL SELECT id FROM change_transaction", null).use {
            assertFalse(it.moveToFirst())
        }

        db.execSQL("DROP TRIGGER refuse_second_audit")
        events.moveItems(listOf(first, second, first), destination, now)
        db.rawQuery(
            """SELECT COUNT(*), COUNT(DISTINCT a.transaction_id), t.status FROM audit_log a
               JOIN change_transaction t ON a.transaction_id = t.id WHERE action = 'event_move_item'""", null
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(2, it.getInt(0))
            assertEquals(1, it.getInt(1))
            assertEquals("applied", it.getString(2))
        }
    }

    @Test
    fun dailyMaintenanceReconcilesArchivedChildrenWithoutSweepingUncategorizedReminders() {
        val eventId = createEvent()
        val assigned = addChild(eventId, type = ItemType.TASK)
        val uncategorized = addChild(null, type = ItemType.TASK)
        assertTrue(hasReminder(assigned))
        assertTrue(hasReminder(uncategorized))

        val maintenance = MaintenanceRepository(helper)
        var reported = false
        assertEquals(1, maintenance.maintain(now + 120_000) { ids ->
            assertEquals(listOf(assigned), ids)
            assertFalse(helper.writableDatabase.inTransaction())
            assertEquals("archived", events.get(eventId)?.status)
            assertFalse(hasReminder(assigned))
            assertTrue(hasReminder(uncategorized))
            reported = true
        })
        assertTrue(reported)
    }

    @Test
    fun dailyMaintenanceRestoresRepeatingTaskReminderWhenAutomaticallyRevived() {
        val eventId = createEvent()
        val taskId = addChild(eventId, at = now - 120_000, type = ItemType.TASK, repeating = true, writeAt = now)
        assertEquals("archived", events.get(eventId)?.status)
        assertEquals(false, hasReminder(taskId))

        val maintenance = MaintenanceRepository(helper)
        assertEquals(2, maintenance.maintain(now) { ids ->
            assertEquals(listOf(taskId), ids) // Advances and event revival refer to the same task.
            assertEquals(false, helper.writableDatabase.inTransaction())
            assertEquals("active", events.get(eventId)?.status)
            assertTrue(hasReminder(taskId))
        })
    }

    private fun hasReminder(itemId: Long) = helper.readableDatabase.rawQuery(
        "SELECT 1 FROM reminder WHERE item_id = ?", arrayOf(itemId.toString())
    ).use { it.moveToFirst() }

    private fun createEvent(): Long = events.create(
        Event(0, "Project", null, "active", null, null, null, ScheduleTime.iso(now), null), now
    )

    private fun addChild(
        eventId: Long?,
        at: Long = now,
        type: ItemType = ItemType.SCHEDULE,
        repeating: Boolean = false,
        writeAt: Long = at
    ): Long {
        val due = ScheduleTime.iso(at + 60_000)
        return items.create(
            Item(
                id = 0, eventId = eventId, type = type, title = "Appointment",
                due = due, dueInferred = false, dueRaw = null, nextOccurrence = due.takeIf { repeating },
                rrule = "FREQ=DAILY".takeIf { repeating }, done = false, content = null, sourceItems = null,
                mergedInto = null, deletedAt = null, sourceApp = null, sourceSender = null,
                importance = null, aiCreated = false, createdAt = ScheduleTime.iso(at), updatedAt = null
            ), writeAt
        )
    }

    private val now = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli()
}
