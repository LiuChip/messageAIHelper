package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 事件容器的一行汇总，直接来自 `v_event_summary` 视图（DESIGN.md:1256-1266）。
 * 一次查询拿到全部计数，日程页分组渲染不做 N+1。
 */
data class EventSummary(
    val id: Long,
    val title: String,
    val category: String?,
    val status: String,
    val startAt: String?,
    val endAt: String?,
    val itemCount: Int,
    val scheduleCount: Int,
    val taskCount: Int,
    val taskDone: Int,
    val taskOpen: Int
)

/**
 * 事件容器仓库：创建/改名/归档/取消归档/挂载与摘出条目。
 *
 * - 手动 archive/unarchive 是用户覆盖（DESIGN.md:1290 第③时机）；
 * - attach/detach 与条目写入同事务刷新归档状态；
 * - attach 到不存在的 event 由外键约束直接拒绝（SQLiteConstraintException），
 *   事务回滚，条目保持原状。
 */
class EventRepository(private val helper: SQLiteOpenHelper) {

    /** 新建事件容器；空容器保持 active（design-notes:105）。返回 rowId。 */
    fun create(event: Event, now: Long): Long {
        val db = helper.writableDatabase
        return db.inTransaction {
            val values = ContentValues().apply {
                if (event.id != 0L) put("id", event.id)
                put("title", event.title)
                put("category", event.category)
                put("status", event.status)
                put("start_at", event.startAt)
                put("end_at", event.endAt)
                put("merged_from", event.mergedFrom)
                put("created_at", event.createdAt)
                put("updated_at", event.updatedAt)
            }
            val id = db.insertOrThrow("event", null, values)
            EventArchiveRefresher.refresh(db, id, now)
            id
        }
    }

    /** 按 id 读取事件；不存在返回 null。 */
    fun get(id: Long): Event? =
        helper.readableDatabase.rawQuery(
            "SELECT * FROM event WHERE id = ?", arrayOf(id.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) mapEvent(cursor) else null
        }

    /** 改名。 */
    fun rename(id: Long, title: String, now: Long) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("title", title)
            put("updated_at", ScheduleTime.iso(now))
        }
        val updated = db.update("event", values, "id = ?", arrayOf(id.toString()))
        check(updated == 1) { "Event $id not found for rename" }
    }

    /** 把条目挂到事件下；事件不存在时外键拒绝并回滚。 */
    fun attach(itemId: Long, eventId: Long, now: Long) {
        val db = helper.writableDatabase
        db.inTransaction {
            val previousEventId = eventIdOf(db, itemId)
            val values = ContentValues().apply {
                put("event_id", eventId)
                put("updated_at", ScheduleTime.iso(now))
            }
            val updated = db.update("item", values, "id = ?", arrayOf(itemId.toString()))
            check(updated == 1) { "Item $itemId not found for attach" }
            EventArchiveRefresher.refresh(db, previousEventId, now)
            EventArchiveRefresher.refresh(db, eventId, now)
        }
    }

    /** 把条目摘出事件（回到未归类）。 */
    fun detach(itemId: Long, now: Long) {
        val db = helper.writableDatabase
        db.inTransaction {
            val previousEventId = eventIdOf(db, itemId)
            val values = ContentValues().apply {
                putNull("event_id")
                put("updated_at", ScheduleTime.iso(now))
            }
            val updated = db.update("item", values, "id = ?", arrayOf(itemId.toString()))
            check(updated == 1) { "Item $itemId not found for detach" }
            EventArchiveRefresher.refresh(db, previousEventId, now)
        }
    }

    /** 手动归档（用户覆盖自动判定）。 */
    fun archive(id: Long, now: Long) = setStatus(id, "archived", now)

    /** 取消归档（可逆）。 */
    fun unarchive(id: Long, now: Long) = setStatus(id, "active", now)

    /** 全部事件的汇总行（日程页分组数据源），按 id 排序。 */
    fun listWithSummary(): List<EventSummary> =
        helper.readableDatabase.rawQuery(
            """SELECT id, title, category, status, start_at, end_at,
                      COALESCE(item_count, 0), COALESCE(schedule_count, 0),
                      COALESCE(task_count, 0), COALESCE(task_done, 0), COALESCE(task_open, 0)
               FROM v_event_summary ORDER BY id""",
            null
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(mapSummary(cursor))
            }
        }

    // ==================== internal ====================

    private fun setStatus(id: Long, status: String, now: Long) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("status", status)
            put("updated_at", ScheduleTime.iso(now))
        }
        val updated = db.update("event", values, "id = ?", arrayOf(id.toString()))
        check(updated == 1) { "Event $id not found for status change" }
    }

    private fun eventIdOf(db: SQLiteDatabase, itemId: Long): Long? =
        db.rawQuery("SELECT event_id FROM item WHERE id = ?", arrayOf(itemId.toString()))
            .use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndexOrThrow("event_id")
                if (cursor.isNull(index)) null else cursor.getLong(index)
            }

    private fun mapEvent(cursor: Cursor): Event = Event(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
        category = nullableString(cursor, "category"),
        status = cursor.getString(cursor.getColumnIndexOrThrow("status")),
        startAt = nullableString(cursor, "start_at"),
        endAt = nullableString(cursor, "end_at"),
        mergedFrom = nullableString(cursor, "merged_from"),
        createdAt = cursor.getString(cursor.getColumnIndexOrThrow("created_at")),
        updatedAt = nullableString(cursor, "updated_at")
    )

    private fun mapSummary(cursor: Cursor): EventSummary = EventSummary(
        id = cursor.getLong(0),
        title = cursor.getString(1),
        category = if (cursor.isNull(2)) null else cursor.getString(2),
        status = cursor.getString(3),
        startAt = if (cursor.isNull(4)) null else cursor.getString(4),
        endAt = if (cursor.isNull(5)) null else cursor.getString(5),
        itemCount = cursor.getInt(6),
        scheduleCount = cursor.getInt(7),
        taskCount = cursor.getInt(8),
        taskDone = cursor.getInt(9),
        taskOpen = cursor.getInt(10)
    )

    private fun nullableString(cursor: Cursor, column: String): String? {
        val index = cursor.getColumnIndexOrThrow(column)
        return if (cursor.isNull(index)) null else cursor.getString(index)
    }
}
