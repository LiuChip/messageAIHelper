package com.example.qqaihelper.reminder

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType

/** SQLite source of truth for reminders; AlarmManager IPC stays outside the DB transaction. */
object ReminderStore {
    fun record(db: SQLiteDatabase, item: Item, nowMillis: Long) {
        val nowIso = com.example.qqaihelper.data.ScheduleTime.iso(nowMillis)
        val expired = db.rawQuery(
            "SELECT COALESCE(next_occurrence, due) FROM item WHERE id = ? AND COALESCE(next_occurrence, due) < ?",
            arrayOf(item.id.toString(), nowIso)
        ).use { it.moveToFirst() }
        if (expired || item.type != ItemType.TASK || item.done || item.deletedAt != null || item.mergedInto != null) {
            db.delete("reminder", "item_id = ?", arrayOf(item.id.toString()))
            return
        }
        db.insertWithOnConflict(
            "reminder", null,
            ContentValues().apply {
                put("item_id", item.id)
                put("trigger_at", item.nextOccurrence ?: item.due)
                put("request_code", item.id.hashCode())
                put("status", "scheduled")
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }
}
