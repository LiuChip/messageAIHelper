package com.example.qqaihelper.reminder

import android.database.sqlite.SQLiteDatabase
import com.example.qqaihelper.AppLogger
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** Live-only outbox. It has no item FK: deleted items can still have an alarm to cancel. */
internal object ReminderRecoveryStore {
    private val drainLock = Any()

    fun recordRestore(db: SQLiteDatabase, itemIds: Set<Long>) {
        if (itemIds.isEmpty()) return
        check(db.inTransaction())
        // Create lazily so the portable backup schema and DB version are unchanged.
        db.execSQL("CREATE TABLE IF NOT EXISTS reminder_recovery(item_id INTEGER PRIMARY KEY, generation TEXT NOT NULL)")
        val generation = UUID.randomUUID().toString()
        db.compileStatement("REPLACE INTO reminder_recovery(item_id, generation) VALUES (?, ?)").use { insert ->
            insert.bindString(2, generation)
            itemIds.forEach { id ->
                insert.bindLong(1, id)
                insert.executeInsert()
            }
        }
    }

    fun hasPending(db: SQLiteDatabase): Boolean = tableExists(db) &&
        db.rawQuery("SELECT 1 FROM reminder_recovery LIMIT 1", null).use { it.moveToFirst() }

    /** Attempt each job once, leaving failures and any concurrent replacements for retry. */
    fun drain(db: SQLiteDatabase, reconcile: (Long) -> Unit): Boolean = synchronized(drainLock) {
        if (!tableExists(db)) return@synchronized true
        val pending = db.rawQuery("SELECT item_id, generation FROM reminder_recovery ORDER BY item_id", null)
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) } }
        for ((id, generation) in pending) {
            try {
                reconcile(id)
                db.delete("reminder_recovery", "item_id = ? AND generation = ?", arrayOf(id.toString(), generation))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogger.e("Restore reminder $id reconciliation failed: ${error.javaClass.simpleName}")
            }
        }
        !hasPending(db)
    }

    private fun tableExists(db: SQLiteDatabase): Boolean = db.rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'reminder_recovery'", null
    ).use { it.moveToFirst() }
}
