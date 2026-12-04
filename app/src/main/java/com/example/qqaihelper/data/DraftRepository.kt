package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteOpenHelper

/** 草稿行的最小读取形状（字段与 draft 表一一对应，供草稿箱列表使用）。 */
data class DraftEntry(
    val id: Long,
    val source: String,
    val rawContent: String,
    val proposedJson: String,
    val reason: String,
    val status: String,
    val createdAt: String
)

/**
 * 人工确认草稿仓库（draft 表最小真实 CRUD，任务 10）。
 *
 * 任务边界：本仓库只提供持久化原语；「什么该进草稿」（confidence<0.7、
 * target 不存在降级等代码侧判定）是任务 11 DecisionApplier 的职责，
 * 任务 10 的协调器不写草稿（返回 AnalysisResult(decision, emptyList(), null)）。
 *
 * 时间约定同其它仓库：显式 now 参数 → [ScheduleTime.iso] 落库，DB 内不存 epoch。
 */
class DraftRepository(private val helper: SQLiteOpenHelper) {

    /** 新建待确认草稿（status 默认 pending），返回 rowId；created_at 取 [now]。 */
    fun insertDraft(
        source: String,
        rawContent: String,
        proposedJson: String,
        reason: String,
        now: Long
    ): Long {
        val values = ContentValues().apply {
            put("source", source)
            put("raw_content", rawContent)
            put("proposed_json", proposedJson)
            put("reason", reason)
            put("created_at", ScheduleTime.iso(now))
        }
        return helper.writableDatabase.insertOrThrow("draft", null, values)
    }

    /** 全部待确认草稿，按插入先后（id 升序）返回。 */
    fun listPending(): List<DraftEntry> =
        helper.readableDatabase.rawQuery(
            "SELECT id, source, raw_content, proposed_json, reason, status, created_at " +
                "FROM draft WHERE status = 'pending' ORDER BY id ASC", null
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(mapDraft(cursor)) }
        }

    /** 更新草稿状态（approved / rejected 等）；id 不存在则抛异常。 */
    fun updateStatus(id: Long, status: String) {
        val updated = helper.writableDatabase.update(
            "draft",
            ContentValues().apply { put("status", status) },
            "id = ?",
            arrayOf(id.toString())
        )
        check(updated == 1) { "Draft $id not found for updateStatus" }
    }

    /** 删除草稿；id 不存在则抛异常。 */
    fun delete(id: Long) {
        val deleted = helper.writableDatabase.delete(
            "draft", "id = ?", arrayOf(id.toString())
        )
        check(deleted == 1) { "Draft $id not found for delete" }
    }

    private fun mapDraft(cursor: Cursor): DraftEntry = DraftEntry(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        source = cursor.getString(cursor.getColumnIndexOrThrow("source")),
        rawContent = cursor.getString(cursor.getColumnIndexOrThrow("raw_content")),
        proposedJson = cursor.getString(cursor.getColumnIndexOrThrow("proposed_json")),
        reason = cursor.getString(cursor.getColumnIndexOrThrow("reason")),
        status = cursor.getString(cursor.getColumnIndexOrThrow("status")),
        createdAt = cursor.getString(cursor.getColumnIndexOrThrow("created_at"))
    )
}
