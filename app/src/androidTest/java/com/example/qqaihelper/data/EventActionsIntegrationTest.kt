package com.example.qqaihelper.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EventActionsIntegrationTest {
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
    fun createsRenamesAndEditsNullableDatesWithoutAggregatingChildren() {
        val eventId = events.createManual("Project", null, null, NOW)
        val empty = checkNotNull(events.get(eventId))
        assertEquals("active", empty.status)
        assertNull(empty.startAt)
        assertNull(empty.endAt)

        addItem(eventId)
        events.rename(eventId, "New project", NOW + 1)
        val renamed = checkNotNull(events.get(eventId))
        assertEquals("New project", renamed.title)
        assertNull(renamed.startAt)
        assertNull(renamed.endAt)

        events.updateDetails(eventId, "Final project", NOW, NOW + 500, NOW + 2)
        assertEquals(ScheduleTime.iso(NOW), events.get(eventId)?.startAt)
        assertEquals(ScheduleTime.iso(NOW + 500), events.get(eventId)?.endAt)
        assertThrows(IllegalArgumentException::class.java) {
            events.updateDetails(eventId, "Invalid project", NOW + 500, NOW, NOW + 3)
        }
        assertEquals("Final project", events.get(eventId)?.title)
        assertEquals(listOf("event_create", "event_rename", "event_update"), audit().map { it.action })
        assertEquals(3, audit().map { it.transactionId }.distinct().size)
        assertTrue(audit().all { it.status == "applied" })
    }

    @Test
    fun attachesDetachesAndMovesSeveralItemsWithOneAuditedTransaction() {
        val source = events.createManual("Source", null, null, NOW)
        val destination = events.createManual("Destination", null, null, NOW)
        val first = addItem(source, aiCreated = true)
        val second = addItem(null, aiCreated = true)
        val third = addItem(source, done = true)
        val originalFirst = checkNotNull(items.get(first))

        events.attach(second, source, NOW + 1)
        assertEquals(source, items.get(second)?.eventId)
        assertFalse(checkNotNull(items.get(second)).aiCreated)
        events.detach(second, NOW + 2)
        assertNull(items.get(second)?.eventId)

        val moved = events.moveItems(listOf(first, second, first), destination, NOW + 3)
        assertEquals(setOf(first, second, third), moved.reminderItemIds)
        assertEquals(originalFirst.copy(eventId = destination, aiCreated = false, updatedAt = ScheduleTime.iso(NOW + 3)), items.get(first))
        assertEquals(destination, items.get(second)?.eventId)
        assertEquals(source, items.get(third)?.eventId)
        assertEquals("archived", events.get(source)?.status)
        assertEquals("active", events.get(destination)?.status)
        assertEquals(mapOf(source to 1, destination to 2), events.listWithSummary().associate { it.id to it.itemCount })

        val changes = audit().filter { it.itemId != null }
        assertEquals(listOf("event_attach_item", "event_detach_item", "event_move_item", "event_move_item"), changes.map { it.action })
        assertEquals(listOf(second, second, first, second), changes.map { it.itemId })
        assertEquals(changes[2].transactionId, changes[3].transactionId)
        assertNotNull(changes[2].transactionId)
        assertTrue(changes.all { it.status == "applied" })

        events.moveItems(listOf(first, second), null, NOW + 4)
        assertEquals(listOf(first, second), items.queryEffective(NOW).map { it.id })
        assertTrue(items.queryEffective(NOW).all { it.eventId == null && it.mergedInto == null })
    }

    @Test
    fun archivedFutureItemsDisappearAndReappearAfterExplicitUnarchive() {
        val eventId = events.createManual("Project", null, null, NOW)
        val item = addItem(eventId)
        events.archive(eventId, NOW + 1)
        assertTrue(items.queryEffective(NOW).isEmpty())
        events.unarchive(eventId, NOW + 2)
        assertEquals(listOf(item), items.queryEffective(NOW).map { it.id })
        assertEquals(listOf("event_create", "event_archive", "event_unarchive"), audit().map { it.action })
    }

    @Test
    fun rejectsMissingOrDeletedRowsWithoutPartialMovementOrAudit() {
        val source = events.createManual("Source", null, null, NOW)
        val target = events.createManual("Target", null, null, NOW)
        val first = addItem(source, aiCreated = true)
        val removed = addItem(source)
        val original = items.get(first)
        items.softDelete(removed, NOW + 1)
        val before = audit()
        val txCount = transactionCount()

        assertThrows(IllegalStateException::class.java) {
            events.moveItems(listOf(first, removed), target, NOW + 2)
        }
        assertThrows(IllegalStateException::class.java) {
            events.moveItems(listOf(first, 1000L), target, NOW + 2)
        }
        assertThrows(SQLiteConstraintException::class.java) {
            events.moveItems(listOf(first), 1000L, NOW + 2)
        }
        assertEquals(original, items.get(first))
        assertEquals(0, events.listWithSummary().first { it.id == target }.itemCount)
        assertEquals(before, audit())
        assertEquals(txCount, transactionCount())
    }

    @Test
    fun rollsBackMovementWhenSecondAuditInsertFails() {
        val eventId = events.createManual("Project", null, null, NOW)
        val first = addItem(null, aiCreated = true)
        val second = addItem(null)
        val before = audit()
        val txCount = transactionCount()
        helper.writableDatabase.execSQL(
            """CREATE TRIGGER refuse_second_item_audit BEFORE INSERT ON audit_log
               WHEN NEW.item_id = $second BEGIN SELECT RAISE(ABORT, 'reject test audit'); END"""
        )

        assertThrows(SQLiteConstraintException::class.java) {
            events.moveItems(listOf(first, second), eventId, NOW + 1)
        }
        assertNull(items.get(first)?.eventId)
        assertTrue(checkNotNull(items.get(first)).aiCreated)
        assertNull(items.get(second)?.eventId)
        assertEquals(before, audit())
        assertEquals(txCount, transactionCount())
    }

    private fun addItem(eventId: Long?, aiCreated: Boolean = false, done: Boolean = false): Long = items.create(
        Item(
            id = 0, eventId = eventId, type = ItemType.TASK, title = "Checklist",
            due = ScheduleTime.iso(NOW + 60_000), dueInferred = false, dueRaw = null,
            nextOccurrence = null, rrule = null, done = done, content = "Original details",
            sourceItems = null, mergedInto = null, deletedAt = null, sourceApp = "source.app",
            sourceSender = null, importance = null, aiCreated = aiCreated,
            createdAt = ScheduleTime.iso(NOW), updatedAt = null
        ), NOW
    )

    private fun transactionCount(): Int = helper.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM change_transaction", null
    ).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getInt(0)
    }

    private fun audit(): List<Audit> = helper.readableDatabase.rawQuery(
        """SELECT a.action, a.item_id, a.transaction_id, t.status FROM audit_log a
           LEFT JOIN change_transaction t ON t.id = a.transaction_id ORDER BY a.id""", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(Audit(cursor.getString(0), if (cursor.isNull(1)) null else cursor.getLong(1), cursor.getString(2), cursor.getString(3)))
            }
        }
    }

    private data class Audit(val action: String, val itemId: Long?, val transactionId: String?, val status: String?)

    companion object {
        private val NOW = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli()
    }
}
