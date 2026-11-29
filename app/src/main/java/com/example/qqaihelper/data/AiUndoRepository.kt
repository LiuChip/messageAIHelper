package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import com.example.qqaihelper.reminder.ReminderScheduler

/** Soft-deletes the newest AI creation batch and records an idempotent audit trail. */
class AiUndoRepository(
    context: Context,
    private val helper: ScheduleDbHelper,
    private val clock: Clock = AppGraph.SystemClock
) {
    private val scheduler = ReminderScheduler(context.applicationContext)

    constructor(context: Context) : this(
        context,
        ScheduleDbHelper(context.applicationContext),
        AppGraph.SystemClock
    )

    fun undoLatestBatch(): Int {
        var undone = 0
        val db = helper.writableDatabase
        db.inTransaction {
            val batch = db.rawQuery(
                """SELECT t.id FROM change_transaction t
                   WHERE t.status = 'applied' AND t.applied_at IS NOT NULL
                   ORDER BY t.created_at DESC LIMIT 1""",
                emptyArray()
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return@inTransaction

            val ids = mutableListOf<Long>()
            db.rawQuery(
                """SELECT i.id FROM item i
                   LEFT JOIN audit_log undo ON undo.action = 'ai_undo' AND undo.transaction_id = ?
                   WHERE i.ai_created = 1 AND undo.id IS NULL
                   AND EXISTS (
                       SELECT 1 FROM audit_log creation
                       WHERE creation.transaction_id = ? AND creation.item_id = i.id
                           AND creation.action = 'ai_create'
                   )""",
                arrayOf(batch, batch)
            ).use {
                while (it.moveToNext()) ids.add(it.getLong(0))
            }

            if (ids.isEmpty()) {
                // Producers that do not yet emit ai_create rows can still use a unique
                // AI batch id; once claimed, a retry cannot affect manual items.
                if (count(db, "SELECT COUNT(*) FROM audit_log WHERE action = 'ai_undo' AND transaction_id = ?", batch) > 0L) {
                    return@inTransaction
                }
                val createdAt = db.rawQuery(
                    "SELECT created_at FROM change_transaction WHERE id = ?",
                    arrayOf(batch)
                ).use { if (it.moveToFirst()) it.getString(0) else null }
                db.rawQuery("SELECT id FROM item WHERE ai_created = 1 AND created_at = ?", arrayOf(createdAt)).use {
                    while (it.moveToNext()) ids.add(it.getLong(0))
                }
            }

            val now = clock.now()
            ids.forEach { id ->
                val values = ContentValues().apply {
                    put("deleted_at", ScheduleTime.iso(now))
                    put("updated_at", ScheduleTime.iso(now))
                }
                val updated = db.update(
                    "item", values,
                    "id = ? AND ai_created = 1 AND deleted_at IS NULL",
                    arrayOf(id.toString())
                )
                if (updated > 0) {
                    scheduler.cancel(id)
                    db.insertOrThrow("audit_log", null, ContentValues().apply {
                        put("action", "ai_undo")
                        put("item_id", id)
                        put("transaction_id", batch)
                        put("reason", "undo latest AI batch")
                        put("created_at", ScheduleTime.iso(now))
                    })
                    undone++
                }
            }
        }
        return undone
    }

    private fun count(db: android.database.sqlite.SQLiteDatabase, sql: String, arg: String): Long =
        db.rawQuery(sql, arrayOf(arg)).use {
            it.moveToFirst()
            it.getLong(0)
        }
}
