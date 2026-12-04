package com.example.qqaihelper.data

import android.content.ContentValues
import android.database.sqlite.SQLiteOpenHelper
import java.time.ZoneId

/**
 * 每日后台维护（DESIGN.md:1085-1099、1282-1305；由任务 6 的 WorkManager 驱动）：
 *
 *  1. 推进重复日程：`next_occurrence < now AND rrule IS NOT NULL` 的行，
 *     按 rrule 推算下一时刻写回 `next_occurrence`；`due`（首次发生）永不改写。
 *     非法规则的行保持原样并跳过，不中断整趟扫描（任务5约束：保留原数据）。
 *  2. 事件自动归档：全部子项无效（或过期）的 active 事件 → archived；
 *     重新出现有效子项的 archived 事件 → active（归档可逆）。
 *     空事件（无任何子项）保持现状态——新建容器不被误归档（design-notes:105）。
 *
 * 整趟维护在单个事务内完成：中途失败则全部回滚，不留下部分推进的状态。
 * 返回发生变化的行数（推进的条目 + 状态翻转的事件）。
 */
class MaintenanceRepository(
    private val helper: SQLiteOpenHelper,
    private val zone: ZoneId = ZoneId.systemDefault()
) {

    fun maintain(now: Long, onCommitted: (List<Long>) -> Unit = {}): Int {
        val db = helper.writableDatabase
        val nowIso = ScheduleTime.iso(now)
        val advancedIds = mutableListOf<Long>()
        return db.inTransaction {
            var changed = advanceRepeatingOccurrences(now, nowIso, advancedIds)
            changed += archiveInvalidEvents(nowIso)
            changed += reviveEventsWithEffectiveChildren(nowIso)
            changed
        }.also { onCommitted(advancedIds) }
    }

    // ==================== 1. next_occurrence 推进 ====================

    private fun advanceRepeatingOccurrences(now: Long, nowIso: String, advancedIds: MutableList<Long>): Int {
        val db = helper.writableDatabase
        // 候选：带 rrule、next_occurrence 已过期、且行本身存活（未删未合并未完成）。
        val candidates = db.rawQuery(
            """SELECT id, due, next_occurrence, rrule FROM item
               WHERE rrule IS NOT NULL
                 AND next_occurrence IS NOT NULL
                 AND next_occurrence < ?
                 AND deleted_at IS NULL
                 AND merged_into IS NULL
                 AND done = 0""",
            arrayOf(nowIso)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        Candidate(
                            id = cursor.getLong(0),
                            due = cursor.getString(1),
                            nextOccurrence = cursor.getString(2),
                            rrule = cursor.getString(3)
                        )
                    )
                }
            }
        }

        var advanced = 0
        for (candidate in candidates) {
            val next = try {
                RecurrenceCalculator.next(
                    after = now,
                    firstDue = ScheduleTime.epoch(candidate.due),
                    rule = candidate.rrule,
                    zone = zone
                )
            } catch (_: IllegalArgumentException) {
                null // 非法规则：保留原数据，跳过本行（任务5约束）。
            } catch (_: java.time.DateTimeException) {
                null // 损坏的时间文本：同样跳过。
            } ?: continue

            val values = ContentValues().apply {
                put("next_occurrence", ScheduleTime.iso(next))
                put("updated_at", nowIso)
            }
            advanced += db.update("item", values, "id = ?", arrayOf(candidate.id.toString()))
            // Recreate the SQLite reminder inside this transaction; AlarmManager IPC is post-commit.
            ItemRepository(helper).get(candidate.id)?.let { item ->
                com.example.qqaihelper.reminder.ReminderStore.record(db, item, now)
            }
            advancedIds += candidate.id
        }
        return advanced
    }

    // ==================== 2. 事件自动归档 ====================

    /** DESIGN.md:1293-1300 归档 SQL；空事件（无子项）除外，保持 active。 */
    private fun archiveInvalidEvents(nowIso: String): Int {
        val db = helper.writableDatabase
        db.execSQL(
            """UPDATE event SET status = 'archived', updated_at = ?
               WHERE status = 'active'
                 AND id IN (SELECT DISTINCT event_id FROM item WHERE event_id IS NOT NULL)
                 AND id NOT IN (
                     SELECT DISTINCT event_id FROM item
                     WHERE event_id IS NOT NULL
                       AND deleted_at IS NULL
                       AND merged_into IS NULL
                       AND done = 0
                       AND COALESCE(next_occurrence, due) >= ?
                 )""",
            arrayOf(nowIso, nowIso)
        )
        // SQLite 不直接给出 UPDATE 影响行数；用 changes() 读取。
        return changesSinceLastStatement(db)
    }

    /**
     * 反向（DESIGN.md:1302-1305）：重新出现有效子项的归档事件回到 active。
     * 维护「archived ⟺ 无有效子项」的定义性不变量——重复日程被推进到未来后，
     * 其事件必须随之复活。
     *
     * 已知限制（任务4质量审查 #4，留待 schema 决策）：event 表没有
     * `archived_by_user` 标志，手动归档的事件若仍有有效子项，会被本步骤
     * 自动复活。在引入手动归档标志前，这是 design-notes:105 自动规则的
     * 既定行为。
     */
    private fun reviveEventsWithEffectiveChildren(nowIso: String): Int {
        val db = helper.writableDatabase
        db.execSQL(
            """UPDATE event SET status = 'active', updated_at = ?
               WHERE status = 'archived'
                 AND id IN (
                     SELECT DISTINCT event_id FROM item
                     WHERE event_id IS NOT NULL
                       AND deleted_at IS NULL
                       AND merged_into IS NULL
                       AND done = 0
                       AND COALESCE(next_occurrence, due) >= ?
                 )""",
            arrayOf(nowIso, nowIso)
        )
        return changesSinceLastStatement(db)
    }

    private fun changesSinceLastStatement(db: android.database.sqlite.SQLiteDatabase): Int =
        db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }

    private data class Candidate(
        val id: Long,
        val due: String,
        val nextOccurrence: String,
        val rrule: String
    )
}
