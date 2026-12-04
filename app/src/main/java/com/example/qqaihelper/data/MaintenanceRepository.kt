package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.qqaihelper.reminder.ReminderStore
import java.time.ZoneId

/** Performs recurrence advancement and automatic event archiving in one transaction. */
class MaintenanceRepository(
    private val helper: SQLiteOpenHelper,
    private val zone: ZoneId = ZoneId.systemDefault()
) {
    fun maintain(now: Long, onCommitted: (List<Long>) -> Unit = {}): Int {
        val db = helper.writableDatabase
        val nowIso = ScheduleTime.iso(now)
        val affectedTaskIds = linkedSetOf<Long>()
        val changedEvents = linkedSetOf<Long>()
        val changed = db.inTransaction {
            var rows = advanceRepeatingOccurrences(db, now, nowIso, affectedTaskIds)
            val archived = archiveInvalidEvents(db, nowIso)
            val revived = reviveEventsWithEffectiveChildren(db, nowIso)
            changedEvents += archived
            changedEvents += revived
            for (eventId in changedEvents) {
                affectedTaskIds += ReminderStore.recordEvent(db, eventId, now)
            }
            rows + changedEvents.size
        }
        onCommitted(affectedTaskIds.toList())
        return changed
    }

    private fun advanceRepeatingOccurrences(
        db: SQLiteDatabase, now: Long, nowIso: String, affectedTaskIds: MutableSet<Long>
    ): Int {
        val candidates = db.rawQuery(
            """SELECT id, type, due, next_occurrence, rrule FROM item
               WHERE rrule IS NOT NULL AND next_occurrence IS NOT NULL AND next_occurrence < ?
                 AND deleted_at IS NULL AND merged_into IS NULL AND done = 0""",
            arrayOf(nowIso)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(
                    Candidate(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                        cursor.getString(3), cursor.getString(4))
                )
            }
        }
        var changed = 0
        for (candidate in candidates) {
            val next = try {
                RecurrenceCalculator.next(
                    after = now, firstDue = ScheduleTime.epoch(candidate.due),
                    rule = candidate.rrule, zone = zone
                )
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.time.DateTimeException) {
                null
            } ?: continue

            changed += db.update("item", ContentValues().apply {
                put("next_occurrence", ScheduleTime.iso(next))
                put("updated_at", nowIso)
            }, "id = ?", arrayOf(candidate.id.toString()))
            ReminderStore.record(db, candidate.id, now)
            if (candidate.type == "task") affectedTaskIds += candidate.id
        }
        return changed
    }

    private fun archiveInvalidEvents(db: SQLiteDatabase, nowIso: String): List<Long> = updateEvents(
        db, "archived", nowIso,
        """status = 'active'
           AND id IN (SELECT DISTINCT event_id FROM item WHERE event_id IS NOT NULL)
           AND id NOT IN (
               SELECT DISTINCT event_id FROM item
               WHERE event_id IS NOT NULL AND deleted_at IS NULL AND merged_into IS NULL
                 AND done = 0 AND COALESCE(next_occurrence, due) >= ?
           )""", arrayOf(nowIso)
    )

    private fun reviveEventsWithEffectiveChildren(db: SQLiteDatabase, nowIso: String): List<Long> = updateEvents(
        db, "active", nowIso,
        """status = 'archived'
           AND ${EventArchiveRefresher.notManuallyArchived("event.id")}
           AND id IN (
               SELECT DISTINCT event_id FROM item
               WHERE event_id IS NOT NULL AND deleted_at IS NULL AND merged_into IS NULL
                 AND done = 0 AND COALESCE(next_occurrence, due) >= ?
           )""", arrayOf(nowIso)
    )

    private fun updateEvents(db: SQLiteDatabase, status: String, nowIso: String, where: String, args: Array<String>): List<Long> {
        val existing = db.rawQuery("SELECT id FROM event WHERE $where", args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        val changed = mutableListOf<Long>()
        for (id in existing) {
            if (db.update("event", ContentValues().apply {
                    put("status", status)
                    put("updated_at", nowIso)
                }, "id = ? AND status != ?", arrayOf(id.toString(), status)) == 1) changed += id
        }
        return changed
    }

    private data class Candidate(
        val id: Long,
        val type: String,
        val due: String,
        val nextOccurrence: String,
        val rrule: String
    )
}
