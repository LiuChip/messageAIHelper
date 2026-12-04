package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.qqaihelper.reminder.ReminderStore
import java.util.UUID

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

    /** 新建手工容器；开始、结束时间均可空，也不从条目推导。 */
    fun createManual(title: String, startAt: Long?, endAt: Long?, now: Long): Long {
        validateDetails(title, startAt, endAt)
        val timestamp = ScheduleTime.iso(now)
        val db = helper.writableDatabase
        return db.inTransaction {
            val event = Event(
                id = 0, title = title.trim(), category = null, status = "active",
                startAt = startAt?.let(ScheduleTime::iso), endAt = endAt?.let(ScheduleTime::iso),
                mergedFrom = null, createdAt = timestamp, updatedAt = timestamp
            )
            val id = insertEvent(db, event)
            audit(db, "event_create", beginAudit(db, timestamp), timestamp, eventReason(id))
            id
        }
    }

    /** 兼容现有调用方的容器创建；空容器保持原状态（design-notes:105）。 */
    fun create(event: Event, now: Long): Long {
        val db = helper.writableDatabase
        return db.inTransaction {
            val id = insertEvent(db, event)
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

    /** 改名，不改动日期。 */
    fun rename(id: Long, title: String, now: Long) {
        updateEvent(id, "event_rename", now, ContentValues().apply { put("title", title) })
    }

    fun updateDetails(id: Long, title: String, startAt: Long?, endAt: Long?, now: Long) {
        validateDetails(title, startAt, endAt)
        updateEvent(id, "event_update", now, ContentValues().apply {
            put("title", title.trim())
            put("start_at", startAt?.let(ScheduleTime::iso))
            put("end_at", endAt?.let(ScheduleTime::iso))
        })
    }

    /** 把条目挂到事件下；事件不存在时外键拒绝并回滚。 */
    fun attach(itemId: Long, eventId: Long, now: Long) {
        moveItems(listOf(itemId), eventId, now, "event_attach_item", null)
    }

    /** 把条目摘出事件（回到未归类）。 */
    fun detach(itemId: Long, now: Long) {
        moveItems(listOf(itemId), null, now, "event_detach_item", null)
    }

    data class MoveResult(val itemIds: Set<Long>, val reminderItemIds: Set<Long>)

    /** One destination, including null (uncategorized); all moves and their audit commit together. */
    fun moveItems(itemIds: Collection<Long>, destinationEventId: Long?, now: Long): MoveResult =
        moveItems(itemIds, destinationEventId, now, "event_move_item", null)

    /** Reject a stale selection if any row has moved since the picker loaded it. */
    internal fun moveSelectedItems(sources: Map<Long, Long?>, destinationEventId: Long?, now: Long): MoveResult =
        moveItems(sources.keys, destinationEventId, now, "event_move_item", sources)

    /** 手动归档（用户覆盖自动判定）。 */
    fun archive(id: Long, now: Long) {
        setArchived(id, true, now)
    }

    /** 取消归档并恢复自动判定。 */
    fun unarchive(id: Long, now: Long) {
        setArchived(id, false, now)
    }

    /** Returns the child task IDs to reconcile with AlarmManager after commit. */
    internal fun setArchived(id: Long, archived: Boolean, now: Long): List<Long> = updateEvent(
        id, if (archived) EVENT_ARCHIVE_ACTION else EVENT_UNARCHIVE_ACTION, now,
        ContentValues().apply { put("status", if (archived) "archived" else "active") },
        updateReminders = true
    )

    /** 全部事件的汇总行（日程页分组数据源），按 id 排序。 */
    fun listWithSummary(): List<EventSummary> =
        helper.readableDatabase.rawQuery("$SUMMARY_SELECT ORDER BY id", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(mapSummary(cursor))
            }
        }

    internal fun getSummary(id: Long): EventSummary? =
        helper.readableDatabase.rawQuery("$SUMMARY_SELECT WHERE id = ?", arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst()) mapSummary(cursor) else null
        }

    internal data class MoveCandidate(val id: Long, val title: String, val sourceTitle: String?, val sourceEventId: Long?)

    /** Read only the fields displayed in the picker; allow correcting expired or archived items. */
    internal fun moveCandidates(eventId: Long, movingIn: Boolean): List<MoveCandidate> {
        val membership = if (movingIn) "(event_id IS NULL OR event_id != ?)" else "event_id = ?"
        return helper.readableDatabase.rawQuery(
            """SELECT id, title, event_title, event_id FROM v_joined_item
               WHERE $MOVABLE_ITEM AND $membership ORDER BY COALESCE(next_occurrence, due), id""",
            arrayOf(eventId.toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val sourceEventId = if (cursor.isNull(3)) null else cursor.getLong(3)
                    add(MoveCandidate(cursor.getLong(0), cursor.getString(1), cursor.getString(2), sourceEventId))
                }
            }
        }
    }

    // ==================== internal ====================

    private fun insertEvent(db: SQLiteDatabase, event: Event): Long =
        db.insertOrThrow("event", null, ContentValues().apply {
            if (event.id != 0L) put("id", event.id)
            put("title", event.title)
            put("category", event.category)
            put("status", event.status)
            put("start_at", event.startAt)
            put("end_at", event.endAt)
            put("merged_from", event.mergedFrom)
            put("created_at", event.createdAt)
            put("updated_at", event.updatedAt)
        })

    private fun validateDetails(title: String, startAt: Long?, endAt: Long?) {
        require(title.isNotBlank()) { "Event title must not be blank" }
        require(startAt == null || endAt == null || startAt <= endAt) { "Event end must not precede start" }
    }

    private fun updateEvent(
        id: Long, action: String, now: Long, values: ContentValues, updateReminders: Boolean = false
    ): List<Long> {
        val db = helper.writableDatabase
        val timestamp = ScheduleTime.iso(now)
        values.put("updated_at", timestamp)
        return db.inTransaction {
            val updated = db.update("event", values, "id = ?", arrayOf(id.toString()))
            check(updated == 1) { "Event $id not found for $action" }
            audit(db, action, beginAudit(db, timestamp), timestamp, eventReason(id))
            if (updateReminders) ReminderStore.recordEvent(db, id, now) else emptyList()
        }
    }

    private fun moveItems(
        itemIds: Collection<Long>, destinationEventId: Long?, now: Long, action: String,
        expectedSources: Map<Long, Long?>?
    ): MoveResult {
        if (itemIds.isEmpty()) return MoveResult(emptySet(), emptySet())
        val db = helper.writableDatabase
        val timestamp = ScheduleTime.iso(now)
        return db.inTransaction {
            val affectedEvents = mutableSetOf<Long>()
            val movedItems = mutableSetOf<Long>()
            val values = ContentValues().apply {
                put("event_id", destinationEventId)
                put("ai_created", 0)
                put("updated_at", timestamp)
            }
            var transactionId: String? = null
            for (itemId in itemIds.distinct()) {
                val sourceEventId = liveEventIdOf(db, itemId)
                if (expectedSources != null) {
                    check(sourceEventId == expectedSources.getValue(itemId)) { "Item $itemId changed event while editing" }
                }
                if (sourceEventId == destinationEventId) continue
                val updated = db.update("item", values, "id = ? AND $MOVABLE_ITEM", arrayOf(itemId.toString()))
                check(updated == 1) { "Item $itemId no longer available to move" }
                val tx = transactionId ?: beginAudit(db, timestamp).also { transactionId = it }
                audit(db, action, tx, timestamp, "from_event=$sourceEventId;to_event=$destinationEventId", itemId)
                movedItems += itemId
                sourceEventId?.let { affectedEvents += it }
                destinationEventId?.let { affectedEvents += it }
            }
            val reminderItems = movedItems.toMutableSet()
            for (eventId in affectedEvents) {
                if (EventArchiveRefresher.refresh(db, eventId, now)) {
                    reminderItems += ReminderStore.eventTaskIds(db, eventId)
                }
            }
            for (itemId in reminderItems) ReminderStore.record(db, itemId, now)
            MoveResult(movedItems, reminderItems)
        }
    }

    private fun liveEventIdOf(db: SQLiteDatabase, itemId: Long): Long? =
        db.rawQuery("SELECT event_id FROM item WHERE id = ? AND $MOVABLE_ITEM", arrayOf(itemId.toString()))
            .use { cursor ->
                check(cursor.moveToFirst()) { "Item $itemId no longer available to move" }
                if (cursor.isNull(0)) null else cursor.getLong(0)
            }

    private fun beginAudit(db: SQLiteDatabase, timestamp: String): String {
        val id = UUID.randomUUID().toString()
        db.insertOrThrow("change_transaction", null, ContentValues().apply {
            put("id", id)
            put("status", "applied")
            put("created_at", timestamp)
            put("applied_at", timestamp)
        })
        return id
    }

    private fun audit(
        db: SQLiteDatabase, action: String, transactionId: String, timestamp: String,
        reason: String, itemId: Long? = null
    ) {
        db.insertOrThrow("audit_log", null, ContentValues().apply {
            put("action", action)
            put("item_id", itemId)
            put("transaction_id", transactionId)
            put("reason", reason)
            put("created_at", timestamp)
        })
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

    companion object {
        private const val MOVABLE_ITEM = "deleted_at IS NULL AND merged_into IS NULL"
        private val SUMMARY_SELECT = """
            SELECT id, title, category, status, start_at, end_at,
                   COALESCE(item_count, 0), COALESCE(schedule_count, 0),
                   COALESCE(task_count, 0), COALESCE(task_done, 0), COALESCE(task_open, 0)
            FROM v_event_summary
        """.trimIndent()
    }
}

internal const val EVENT_ARCHIVE_ACTION = "event_archive"
internal const val EVENT_UNARCHIVE_ACTION = "event_unarchive"
internal const val EVENT_REASON_PREFIX = "event_id="
private fun eventReason(eventId: Long): String = "$EVENT_REASON_PREFIX$eventId"
