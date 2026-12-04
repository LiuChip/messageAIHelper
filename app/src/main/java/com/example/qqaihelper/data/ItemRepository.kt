package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.icu.lang.UCharacter
import com.example.qqaihelper.reminder.ReminderStore

/**
 * 条目仓库：唯一有效集定义的持有者（DESIGN.md:1269-1280）。
 *
 * 铁律：
 * - [EffectiveSql] 是全项目唯一的有效判定 SQL，Kotlin/Python 共用同一语义；
 * - 调用方传 epoch milliseconds，仓库在边界转换为规范化 ISO-8601 UTC 文本
 *   后参数绑定（design-notes:103）；
 * - 不做时间窗、不做 top-N、不做相似度筛选——有效集必须全量返回。
 *
 * 所有会改变条目有效性的写入（create/update/setDone/softDelete）都在同一
 * 事务内刷新所属 event 的归档状态（DESIGN.md:1282-1305）。
 */
class ItemRepository(private val helper: SQLiteOpenHelper) {

    companion object {
        /**
         * 有效性谓词（不含 event_status 子句）——全项目唯一的“条目是否有效”定义。
         * [EffectiveSql] 与 [EventArchiveRefresher] 都从这里构建，避免谓词漂移。
         * `?` 绑定 epoch `now` 转换后的规范化 ISO-8601 UTC 字符串。
         */
        internal const val ValidityWhere: String =
            "deleted_at IS NULL AND merged_into IS NULL AND done = 0 " +
                "AND COALESCE(next_occurrence, due) >= ?"

        /**
         * 唯一有效集 SQL（design-notes:96-100 / DESIGN.md:1274-1279）。
         * 在 [ValidityWhere] 之上追加事件未归档子句（规则⑤），并按
         * COALESCE(next_occurrence, due), id 排序。`:now` 以 `?` 绑定。
         */
        const val EffectiveSql: String =
            "SELECT * FROM v_joined_item WHERE " + ValidityWhere +
                " AND (event_status IS NULL OR event_status != 'archived')" +
                " ORDER BY COALESCE(next_occurrence, due), id"
    }

    /** 全部有效条目（未过期、未完成、未软删、未合并、事件未归档），无截断。 */
    fun queryEffective(now: Long): List<Item> {
        val nowIso = ScheduleTime.iso(now)
        return helper.readableDatabase.rawQuery(EffectiveSql, arrayOf(nowIso)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(mapItem(cursor))
            }
        }
    }

    /** Search visible history by text and optional half-open due range. */
    fun search(text: String, from: Long? = null, until: Long? = null): List<Item> {
        val conditions = mutableListOf("deleted_at IS NULL", "merged_into IS NULL")
        val args = mutableListOf<String>()
        val query = UCharacter.foldCase(text.trim(), true)
        fun matches(value: String?): Boolean =
            value != null && UCharacter.foldCase(value, true).contains(query)
        if (from != null) {
            conditions += "due >= ?"
            args += ScheduleTime.iso(from)
        }
        if (until != null) {
            conditions += "due < ?"
            args += ScheduleTime.iso(until)
        }
        val sql = "SELECT * FROM item WHERE ${conditions.joinToString(" AND ")} ORDER BY due, id"
        return helper.readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            // SQLite LIKE only folds ASCII; scan all date/visibility candidates in order.
            val fields = listOf("title", "content", "source_app", "source_sender")
                .map(cursor::getColumnIndexOrThrow)
            buildList {
                while (cursor.moveToNext()) {
                    if (query.isEmpty() || fields.any { matches(cursor.getString(it)) }) {
                        add(mapItem(cursor))
                    }
                }
            }
        }
    }

    /** 按 id 读取单条（含软删/已合并行——物理行永不消失）；不存在返回 null。 */
    fun get(id: Long): Item? = load(helper.readableDatabase, id)

    /** 新建条目；返回 rowId。若挂有 event，同事务刷新其归档状态。 */
    fun create(item: Item, now: Long): Long {
        val db = helper.writableDatabase
        return db.inTransaction {
            val values = toValues(item)
            if (item.id != 0L) values.put("id", item.id)
            val id = db.insertOrThrow("item", null, values)
            EventArchiveRefresher.refresh(db, item.eventId, now)
            ReminderStore.record(db, item.copy(id = id), now)
            id
        }
    }

    /** 全列更新（created_at 除外，防止调用方误改历史）；同事务刷新旧/新所属 event 的归档状态。 */
    fun update(item: Item, now: Long) {
        val db = helper.writableDatabase
        db.inTransaction {
            val previousEventId = load(db, item.id)?.eventId
            val values = toValues(item)
            values.remove("created_at")
            val updated = db.update("item", values, "id = ?", arrayOf(item.id.toString()))
            check(updated == 1) { "Item ${item.id} not found for update" }
            EventArchiveRefresher.refresh(db, previousEventId, now)
            EventArchiveRefresher.refresh(db, item.eventId, now)
            ReminderStore.record(db, item, now)
        }
    }

    /** Applies an editor's changes to the latest available row in a single transaction. */
    internal fun editAvailable(id: Long, now: Long, edit: (Item) -> Item): List<Long>? {
        val db = helper.writableDatabase
        return db.inTransaction {
            val current = load(db, id)
            if (current == null || current.deletedAt != null || current.mergedInto != null) {
                return@inTransaction null
            }
            val edited = edit(current)
            if (edited != current) {
                update(edited.copy(aiCreated = false, updatedAt = ScheduleTime.iso(now)), now)
            }
            listOfNotNull(current.eventId, edited.eventId).distinct()
        }
    }

    /** 完成/取消完成；同事务刷新所属 event 归档状态。 */
    fun setDone(id: Long, done: Boolean, now: Long) {
        val db = helper.writableDatabase
        db.inTransaction {
            val eventId = eventIdOf(db, id)
            val values = ContentValues().apply {
                put("done", if (done) 1 else 0)
                put("updated_at", ScheduleTime.iso(now))
            }
            val updated = db.update("item", values, "id = ?", arrayOf(id.toString()))
            check(updated == 1) { "Item $id not found for setDone" }
            EventArchiveRefresher.refresh(db, eventId, now)
            db.rawQuery("SELECT * FROM item WHERE id = ?", arrayOf(id.toString())).use {
                if (it.moveToFirst()) ReminderStore.record(db, mapItem(it), now)
            }
        }
    }

    /** 软删除（置 deleted_at，物理行保留，审计与回滚依赖它）。 */
    fun softDelete(id: Long, now: Long) {
        val db = helper.writableDatabase
        db.inTransaction {
            val eventId = eventIdOf(db, id)
            val isoNow = ScheduleTime.iso(now)
            val values = ContentValues().apply {
                put("deleted_at", isoNow)
                put("updated_at", isoNow)
            }
            val updated = db.update("item", values, "id = ?", arrayOf(id.toString()))
            check(updated == 1) { "Item $id not found for softDelete" }
            EventArchiveRefresher.refresh(db, eventId, now)
            db.rawQuery("SELECT * FROM item WHERE id = ?", arrayOf(id.toString())).use {
                if (it.moveToFirst()) ReminderStore.record(db, mapItem(it), now)
            }
        }
    }

    // ==================== internal ====================

    private fun load(db: SQLiteDatabase, id: Long): Item? =
        db.rawQuery("SELECT * FROM item WHERE id = ?", arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst()) mapItem(cursor) else null
        }

    private fun eventIdOf(db: SQLiteDatabase, id: Long): Long? =
        db.rawQuery("SELECT event_id FROM item WHERE id = ?", arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst()) nullableLong(cursor, "event_id") else null
        }

    private fun toValues(item: Item): ContentValues = ContentValues().apply {
        if (item.eventId != null) put("event_id", item.eventId) else putNull("event_id")
        put("type", item.type.name.lowercase())
        put("title", item.title)
        put("due", item.due)
        put("due_inferred", if (item.dueInferred) 1 else 0)
        put("due_raw", item.dueRaw)
        put("next_occurrence", item.nextOccurrence)
        put("rrule", item.rrule)
        put("done", if (item.done) 1 else 0)
        put("content", item.content)
        put("source_items", item.sourceItems)
        if (item.mergedInto != null) put("merged_into", item.mergedInto) else putNull("merged_into")
        put("deleted_at", item.deletedAt)
        put("source_app", item.sourceApp)
        put("source_sender", item.sourceSender)
        put("importance", item.importance)
        put("ai_created", if (item.aiCreated) 1 else 0)
        put("created_at", item.createdAt)
        put("updated_at", item.updatedAt)
    }

    private fun mapItem(cursor: Cursor): Item = Item(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        eventId = nullableLong(cursor, "event_id"),
        type = ItemType.valueOf(
            cursor.getString(cursor.getColumnIndexOrThrow("type")).uppercase()
        ),
        title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
        due = cursor.getString(cursor.getColumnIndexOrThrow("due")),
        dueInferred = cursor.getInt(cursor.getColumnIndexOrThrow("due_inferred")) == 1,
        dueRaw = nullableString(cursor, "due_raw"),
        nextOccurrence = nullableString(cursor, "next_occurrence"),
        rrule = nullableString(cursor, "rrule"),
        done = cursor.getInt(cursor.getColumnIndexOrThrow("done")) == 1,
        content = nullableString(cursor, "content"),
        sourceItems = nullableString(cursor, "source_items"),
        mergedInto = nullableLong(cursor, "merged_into"),
        deletedAt = nullableString(cursor, "deleted_at"),
        sourceApp = nullableString(cursor, "source_app"),
        sourceSender = nullableString(cursor, "source_sender"),
        importance = nullableString(cursor, "importance"),
        aiCreated = cursor.getInt(cursor.getColumnIndexOrThrow("ai_created")) == 1,
        createdAt = cursor.getString(cursor.getColumnIndexOrThrow("created_at")),
        updatedAt = nullableString(cursor, "updated_at")
    )

    private fun nullableString(cursor: Cursor, column: String): String? {
        val index = cursor.getColumnIndexOrThrow(column)
        return if (cursor.isNull(index)) null else cursor.getString(index)
    }

    private fun nullableLong(cursor: Cursor, column: String): Long? {
        val index = cursor.getColumnIndexOrThrow(column)
        return if (cursor.isNull(index)) null else cursor.getLong(index)
    }
}
