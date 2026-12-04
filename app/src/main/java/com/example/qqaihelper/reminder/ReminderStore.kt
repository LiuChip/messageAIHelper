package com.example.qqaihelper.reminder

import android.database.sqlite.SQLiteDatabase
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ScheduleTime

/** SQLite source of truth for reminders; AlarmManager IPC stays outside the DB transaction. */
object ReminderStore {
    private const val ELIGIBLE = "i.type = 'task' AND i.done = 0 AND i.deleted_at IS NULL " +
        "AND i.merged_into IS NULL AND (e.status IS NULL OR e.status != 'archived')"
    private const val TRIGGER = "COALESCE(i.next_occurrence, i.due)"
    private const val JOINED_ITEMS = "FROM item i LEFT JOIN event e ON e.id = i.event_id"

    fun record(db: SQLiteDatabase, item: Item, nowMillis: Long) = record(db, item.id, nowMillis)

    fun record(db: SQLiteDatabase, itemId: Long, nowMillis: Long) {
        // Preserve an already scheduled alarm when its trigger and eligibility are unchanged.
        // An inexact alarm can still be awaiting delivery after its nominal trigger.
        if (currentTrigger(db, itemId) != null) return
        db.delete("reminder", "item_id = ?", arrayOf(itemId.toString()))
        db.execSQL(
            """INSERT OR REPLACE INTO reminder (item_id, trigger_at, request_code, status)
               SELECT i.id, $TRIGGER, ?, 'scheduled' $JOINED_ITEMS
               WHERE i.id = ? AND $ELIGIBLE AND $TRIGGER >= ?""",
            arrayOf(itemId.hashCode(), itemId, ScheduleTime.iso(nowMillis))
        )
    }

    fun recordEvent(db: SQLiteDatabase, eventId: Long, nowMillis: Long): List<Long> =
        eventTaskIds(db, eventId).also { ids -> ids.forEach { record(db, it, nowMillis) } }

    internal fun eventTaskIds(db: SQLiteDatabase, eventId: Long): List<Long> = db.rawQuery(
        "SELECT id FROM item WHERE event_id = ? AND type = 'task'", arrayOf(eventId.toString())
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    internal fun currentTrigger(db: SQLiteDatabase, itemId: Long): Long? = db.rawQuery(
        """SELECT r.trigger_at $JOINED_ITEMS JOIN reminder r ON r.item_id = i.id
           WHERE i.id = ? AND $ELIGIBLE AND r.status = 'scheduled' AND r.trigger_at = $TRIGGER""",
        arrayOf(itemId.toString())
    ).use { cursor ->
        if (cursor.moveToFirst()) runCatching { ScheduleTime.epoch(cursor.getString(0)) }.getOrNull() else null
    }
}
