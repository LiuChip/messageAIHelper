package com.example.qqaihelper.data

import android.database.sqlite.SQLiteDatabase

/**
 * Keeps event.status consistent with its children after every item write,
 * implementing DESIGN.md:1282-1305 (archive is a by-product of validity).
 *
 * Rules (design-notes:105):
 *  - event with no children at all keeps its current status (a brand-new empty
 *    container stays `active`);
 *  - event with children but none effective becomes `archived`;
 *  - event with at least one effective child becomes/stays `active`.
 *
 * "Effective child" reuses the exact validity predicate of the effective-set
 * query, minus the event_status clause (which would be self-referential here).
 */
internal object EventArchiveRefresher {

    fun refresh(db: SQLiteDatabase, eventId: Long?, nowMillis: Long) {
        if (eventId == null) return
        val nowIso = ScheduleTime.iso(nowMillis)

        val total = count(
            db,
            "SELECT COUNT(*) FROM item WHERE event_id = ?",
            eventId.toString()
        )
        if (total == 0L) return // empty container: leave status untouched

        val effective = count(
            db,
            // 复用 ItemRepository.ValidityWhere——全项目唯一的有效性谓词，
            // 不在此重复定义（去掉 event_status 子句避免自引用）。
            "SELECT COUNT(*) FROM item WHERE event_id = ? AND " + ItemRepository.ValidityWhere,
            eventId.toString(), nowIso
        )

        val newStatus = if (effective > 0L) "active" else "archived"
        db.execSQL(
            "UPDATE event SET status = ? WHERE id = ? AND status != ?",
            arrayOf(newStatus, eventId.toString(), newStatus)
        )
    }

    private fun count(db: SQLiteDatabase, sql: String, vararg args: String): Long =
        db.rawQuery(sql, args).use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0)
        }
}
