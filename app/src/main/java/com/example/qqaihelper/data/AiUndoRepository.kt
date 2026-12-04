package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.example.qqaihelper.reminder.ReminderScheduler

/** Soft-deletes the newest AI creation batch and records an idempotent audit trail. */
class AiUndoRepository(
    context: Context,
    private val helper: ScheduleDbHelper,
    private val clock: Clock = AppGraph.SystemClock
) {
    private val scheduler = ReminderScheduler(context.applicationContext)

    constructor(context: Context) : this(
        context, ScheduleDbHelper(context.applicationContext), AppGraph.SystemClock
    )

    fun undoLatestBatch() = undoLatestBatchInternal()

    private fun undoLatestBatchInternal(): Int {
        var undone = 0
        val alarmIds = mutableListOf<Long>()
        val ownedBatches = mutableListOf<String>()
        val legacyBatches = mutableListOf<String>()
        val db = helper.writableDatabase
        db.inTransaction {
            db.rawQuery(
                """SELECT t.id, EXISTS(
                       SELECT 1 FROM audit_log a WHERE a.transaction_id = t.id
                   ) FROM change_transaction t
                   WHERE t.status = 'applied' AND t.applied_at IS NOT NULL
                   ORDER BY COALESCE((SELECT MAX(a.id) FROM audit_log a
                       WHERE a.transaction_id = t.id), -1) DESC""",
                emptyArray()
            ).use {
                while (it.moveToNext()) {
                    if (it.getLong(1) == 1L) ownedBatches.add(it.getString(0))
                    else legacyBatches.add(it.getString(0))
                }
            }
            // Audit IDs reflect insertion order even with a fixed clock; rowid and
            // created_at do not. Empty/ignored/rejected batches cannot block older writes.
            for (batch in ownedBatches) {
                val ids = db.rawQuery(
                    """SELECT i.id FROM item i
                       LEFT JOIN audit_log undo ON undo.action = 'ai_undo'
                           AND undo.transaction_id = ? AND undo.item_id = i.id
                       WHERE i.ai_created = 1 AND i.deleted_at IS NULL AND undo.id IS NULL
                       AND EXISTS (
                           SELECT 1 FROM audit_log creation
                           WHERE creation.transaction_id = ? AND creation.item_id = i.id
                           AND creation.action IN ('ai_create', 'ai_update', 'ai_downgrade')
                       )""",
                    arrayOf(batch, batch)
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
                undone += undoItems(db, batch, ids, alarmIds)
                if (undone > 0) break
            }
            // Compatibility applies only after every owned batch is exhausted. Never
            // infer ownership for rows that already have a transaction-bearing audit.
            if (undone == 0) {
                for (batch in legacyBatches) {
                    val ids = db.rawQuery(
                        """SELECT i.id FROM item i, change_transaction legacy
                           WHERE legacy.id = ? AND i.created_at = legacy.created_at
                           AND i.ai_created = 1 AND i.deleted_at IS NULL
                           AND NOT EXISTS (
                               SELECT 1 FROM audit_log claimed
                               WHERE claimed.item_id = i.id AND claimed.transaction_id IS NOT NULL
                           ) ORDER BY i.id""",
                        arrayOf(batch)
                    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
                    undone += undoItems(db, batch, ids, alarmIds)
                    if (undone > 0) break
                }
            }
        }
        // AlarmManager is an IPC side effect: reconcile only after the DB commit.
        alarmIds.forEach { id ->
            runCatching { scheduler.reconcile(id) }
                .onFailure { Log.e(TAG, "撤销已提交的提醒清理失败 itemId=$id", it) }
        }
        return undone
    }

    private fun undoItems(
        db: SQLiteDatabase,
        batch: String,
        ids: List<Long>,
        alarmIds: MutableList<Long>
    ): Int {
        var undone = 0
        val now = clock.now()
        ids.forEach { id ->
            val eventId = db.rawQuery(
                "SELECT event_id FROM item WHERE id = ?", arrayOf(id.toString())
            ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            val updated = db.update(
                "item",
                ContentValues().apply {
                    put("deleted_at", ScheduleTime.iso(now))
                    put("updated_at", ScheduleTime.iso(now))
                },
                "id = ? AND ai_created = 1 AND deleted_at IS NULL",
                arrayOf(id.toString())
            )
            if (updated > 0) {
                db.insertOrThrow("audit_log", null, ContentValues().apply {
                    put("action", "ai_undo")
                    put("item_id", id)
                    put("transaction_id", batch)
                    put("reason", "undo latest AI batch")
                    put("created_at", ScheduleTime.iso(now))
                })
                EventArchiveRefresher.refresh(db, eventId, now)
                db.delete("reminder", "item_id = ?", arrayOf(id.toString()))
                alarmIds += id
                undone++
            }
        }
        return undone
    }

    private companion object {
        const val TAG = "AiUndoRepository"
    }
}
