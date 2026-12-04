package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for [MaintenanceRepository.maintain]: the daily background
 * pass that advances `next_occurrence` for repeating schedules (DESIGN.md:1085-1099)
 * and archives events whose children all became invalid (DESIGN.md:1282-1305).
 */
@RunWith(AndroidJUnit4::class)
class MaintenanceRepositoryTest {

    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var items: ItemRepository
    private lateinit var events: EventRepository
    private lateinit var maintenance: MaintenanceRepository

    private val zone: ZoneId = ZoneId.of("UTC")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        items = ItemRepository(helper)
        events = EventRepository(helper)
        maintenance = MaintenanceRepository(helper, zone)
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun maintainAdvancesExpiredRepeatingScheduleWithoutTouchingDue() {
        val firstDue = NOW - TimeUnit.DAYS.toMillis(10) // weekly class that started 10 days ago
        val id = items.create(
            item(
                type = ItemType.SCHEDULE, title = "软件工程导论",
                due = iso(firstDue),
                nextOccurrence = iso(NOW - TimeUnit.DAYS.toMillis(3)), // stale, in the past
                rrule = "FREQ=WEEKLY;BYDAY=MO"
            ),
            NOW
        )

        val changed = maintenance.maintain(NOW)

        assertTrue("at least the repeating item advanced", changed >= 1)
        val reloaded = items.get(id)!!
        // due (first occurrence) is historical and must never be rewritten.
        assertEquals(iso(firstDue), reloaded.due)
        // next_occurrence moved strictly into the future and is a later instant.
        assertTrue(
            "next_occurrence must be advanced past now",
            ScheduleTime.epoch(reloaded.nextOccurrence!!) > NOW
        )
        assertTrue(
            ScheduleTime.epoch(reloaded.nextOccurrence!!) > NOW - TimeUnit.DAYS.toMillis(3)
        )
        // Still effective because next_occurrence is in the future.
        assertTrue(items.queryEffective(NOW).any { it.id == id })
    }

    @Test
    fun maintainUpdatesRepeatingTaskReminderWithNextOccurrence() {
        val firstDue = NOW - TimeUnit.DAYS.toMillis(8)
        val id = items.create(item(type = ItemType.TASK, title = "重复任务",
            due = iso(firstDue), nextOccurrence = iso(NOW - TimeUnit.DAYS.toMillis(1)),
            rrule = "FREQ=WEEKLY;BYDAY=MO"), NOW)
        maintenance.maintain(NOW)
        val next = items.get(id)!!.nextOccurrence!!
        db.rawQuery("SELECT trigger_at FROM reminder WHERE item_id=?", arrayOf(id.toString())).use {
            assertTrue(it.moveToFirst())
            assertEquals(next, it.getString(0))
        }
    }

    @Test
    fun maintainLeavesNonRepeatingAndFutureItemsAlone() {
        val plainId = items.create(
            item(type = ItemType.SCHEDULE, title = "一次性会议", due = iso(NOW + TimeUnit.DAYS.toMillis(2))),
            NOW
        )
        val pastNonRepeatingId = items.create(
            item(type = ItemType.SCHEDULE, title = "已过去的会", due = iso(NOW - TimeUnit.DAYS.toMillis(1))),
            NOW
        )

        maintenance.maintain(NOW)

        // No rrule → next_occurrence stays null; due untouched.
        val plain = items.get(plainId)!!
        assertEquals(null, plain.nextOccurrence)
        assertEquals(iso(NOW + TimeUnit.DAYS.toMillis(2)), plain.due)
        // A past non-repeating schedule is simply expired, not advanced.
        val past = items.get(pastNonRepeatingId)!!
        assertEquals(null, past.nextOccurrence)
        assertEquals(iso(NOW - TimeUnit.DAYS.toMillis(1)), past.due)
    }

    @Test
    fun maintainArchivesEventWhoseChildrenAllExpiredAndRevivesOnNewItem() {
        val eventId = events.create(event(title = "已结束的招聘"), NOW)
        val childId = items.create(
            item(eventId = eventId, type = ItemType.SCHEDULE, title = "上周笔试", due = iso(NOW - TimeUnit.DAYS.toMillis(1))),
            NOW
        )
        // Item is already expired at creation-time `now`, so the event may already be archived;
        // regardless, maintain() must ensure the archive state is consistent.
        maintenance.maintain(NOW)
        assertEquals("archived", events.get(eventId)?.status)
        assertFalse(items.queryEffective(NOW).any { it.id == childId })

        // Adding a future effective child revives the event to active.
        val newId = items.create(
            item(eventId = eventId, type = ItemType.TASK, title = "补投简历", due = iso(NOW + TimeUnit.DAYS.toMillis(1))),
            NOW
        )
        maintenance.maintain(NOW)
        assertEquals("active", events.get(eventId)?.status)
        assertTrue(items.queryEffective(NOW).any { it.id == newId })
    }

    @Test
    fun maintainWithInvalidRruleLeavesRowUnchangedAndContinues() {
        // A corrupt rrule must not crash the whole pass nor mutate that row.
        val badId = items.create(
            item(
                type = ItemType.SCHEDULE, title = "坏规则",
                due = iso(NOW - TimeUnit.DAYS.toMillis(5)),
                nextOccurrence = iso(NOW - TimeUnit.DAYS.toMillis(1)),
                rrule = "FREQ=HOURLY"
            ),
            NOW
        )
        val goodId = items.create(
            item(
                type = ItemType.SCHEDULE, title = "好规则",
                due = iso(NOW - TimeUnit.DAYS.toMillis(5)),
                nextOccurrence = iso(NOW - TimeUnit.DAYS.toMillis(1)),
                rrule = "FREQ=DAILY"
            ),
            NOW
        )

        maintenance.maintain(NOW)

        val bad = items.get(badId)!!
        assertEquals("invalid rrule row keeps its stale next_occurrence", iso(NOW - TimeUnit.DAYS.toMillis(1)), bad.nextOccurrence)
        val good = items.get(goodId)!!
        assertTrue("valid rrule row advanced", ScheduleTime.epoch(good.nextOccurrence!!) > NOW)
    }

    @Test
    fun maintainIsIdempotentForAlreadyFutureOccurrences() {
        val id = items.create(
            item(
                type = ItemType.SCHEDULE, title = "未来重复",
                due = iso(NOW + TimeUnit.DAYS.toMillis(1)),
                nextOccurrence = iso(NOW + TimeUnit.DAYS.toMillis(1)),
                rrule = "FREQ=DAILY"
            ),
            NOW
        )
        val before = items.get(id)!!.nextOccurrence
        val changedFirst = maintenance.maintain(NOW)
        val afterFirst = items.get(id)!!.nextOccurrence
        assertEquals("future occurrence must not be advanced", before, afterFirst)

        val changedSecond = maintenance.maintain(NOW)
        assertEquals("second pass changes nothing new for this row", afterFirst, items.get(id)!!.nextOccurrence)
        // changedFirst/changedSecond may include archive bookkeeping; assert no negative.
        assertTrue(changedFirst >= 0 && changedSecond >= 0)
    }

    // ==================== helpers ====================

    private fun item(
        id: Long = 0, eventId: Long? = null, type: ItemType, title: String, due: String,
        nextOccurrence: String? = null, rrule: String? = null
    ) = Item(
        id = id, eventId = eventId, type = type, title = title, due = due,
        dueInferred = false, dueRaw = null, nextOccurrence = nextOccurrence, rrule = rrule,
        done = false, content = null, sourceItems = null, mergedInto = null, deletedAt = null,
        sourceApp = null, sourceSender = null, importance = null, aiCreated = false,
        createdAt = iso(NOW), updatedAt = null
    )

    private fun event(title: String) = Event(
        id = 0, title = title, category = null, status = "active", startAt = null,
        endAt = null, mergedFrom = null, createdAt = iso(NOW), updatedAt = null
    )

    private fun iso(millis: Long): String = ScheduleTime.iso(millis)

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
