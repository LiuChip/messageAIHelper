package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteOpenHelper

/** 画像事实的最小读取形状（注入 prompt 只需要这三个字段）。 */
data class ProfileFact(
    val id: Long,
    val fact: String,
    val confidence: Double
)

/**
 * 用户画像仓库（profile 表最小真实 CRUD，任务 10）。
 *
 * 时间约定与其它仓库一致：调用方传 epoch milliseconds，仓库在边界转换为
 * 规范化 ISO-8601 UTC 文本（[ScheduleTime.iso]）后参数绑定，DB 内不存 epoch。
 *
 * [listTopN] 的排序契约（测试按此断言）：
 * - 过滤：`status='active'` 且（`expires_at` 为空或 `>= now`）——过期/停用画像
 *   不注入（过期画像可能误导模型，同 DESIGN.md:1956 的理由）；
 * - 排序：`COALESCE(last_used, created_at) DESC, id ASC` —— **最近接触优先**：
 *   最近使用过的排前面，从未使用过的回退按创建时间倒序，同刻按插入先后；
 * - 截断：`LIMIT n`（注入侧的 top30）。
 *
 * 注意 top-N 只允许出现在画像上：画像是软偏好，而**有效日程绝不允许 top-N**
 * （DESIGN.md:1936-1956 明确废弃的候选筛选清单只针对日程）。
 */
class ProfileRepository(private val helper: SQLiteOpenHelper) {

    /**
     * 新建画像事实，返回 rowId；状态默认 active，created_at 取 [now]。
     *
     * @param expiresAt 过期时刻（epoch milliseconds，边界转 ISO）；null = 永不过期。
     * 传 epoch 而非预格式化 ISO 文本，保证与 [ScheduleTime.iso] 的定宽格式一致，
     * 避免 Lexical 比较被非定宽时间串破坏。
     */
    fun insert(
        fact: String,
        confidence: Double,
        source: String?,
        expiresAt: Long?,
        now: Long
    ): Long {
        val values = ContentValues().apply {
            put("fact", fact)
            put("confidence", confidence)
            put("source", source)
            put("expires_at", expiresAt?.let { ScheduleTime.iso(it) })
            put("created_at", ScheduleTime.iso(now))
        }
        return helper.writableDatabase.insertOrThrow("profile", null, values)
    }

    /** 有效画像 top-[limit]，最近接触优先（排序契约见类 KDoc）。 */
    fun listTopN(now: Long, limit: Int): List<ProfileFact> {
        val nowIso = ScheduleTime.iso(now)
        return helper.readableDatabase.rawQuery(
            """
            SELECT id, fact, confidence FROM profile
            WHERE status = 'active' AND (expires_at IS NULL OR expires_at >= ?)
            ORDER BY COALESCE(last_used, created_at) DESC, id ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(nowIso, limit.toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(mapFact(cursor))
            }
        }
    }

    /** 记录一次使用：last_used 置为 [now]、use_count 自增；未知 id 为无害空操作。 */
    fun markUsed(id: Long, now: Long) {
        helper.writableDatabase.execSQL(
            "UPDATE profile SET last_used = ?, use_count = use_count + 1 WHERE id = ?",
            arrayOf(ScheduleTime.iso(now), id.toString())
        )
    }

    private fun mapFact(cursor: Cursor): ProfileFact = ProfileFact(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        fact = cursor.getString(cursor.getColumnIndexOrThrow("fact")),
        confidence = cursor.getDouble(cursor.getColumnIndexOrThrow("confidence"))
    )
}
