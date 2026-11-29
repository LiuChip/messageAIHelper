package com.example.qqaihelper.data

import java.util.concurrent.TimeUnit

/**
 * 冲突检测：判定「提议时间」是否与已有有效条目重叠。
 *
 * 规则（DESIGN.md「与已有事件时间重叠 → 标注可能冲突，而不是覆盖」）：
 * - 区间为半开区间 `[start, end)`：首尾相接不算冲突。
 * - item 没有 end_at，统一默认时长 60 分钟（design-notes 决议 #4）。
 * - 只读检测，绝不写系统日历、绝不改动已有条目。
 */
object ConflictDetector {

    /** item 无结束时间时的默认时长。 */
    val DEFAULT_DURATION_MS: Long = TimeUnit.MINUTES.toMillis(60)

    /**
     * 在有效快照里找出与提议开始时间重叠的第一条条目；无重叠返回 null。
     *
     * 检测面只含「确定时间」的条目：`due_inferred=1` 的条目是 180 天
     * 推断占位（不是真实时间主张），不参与判定——真日程不该撞上模糊
     * 条目的假时间。
     *
     * @param proposedStartEpoch 提议开始时间（epoch 毫秒，仅用于计算，不落库）
     * @param effective 当前有效条目（ItemRepository.queryEffective 的结果）
     */
    fun findConflict(proposedStartEpoch: Long, effective: List<Item>): Item? {
        val proposedEnd = proposedStartEpoch + DEFAULT_DURATION_MS
        return effective.asSequence()
            .filter { !it.dueInferred }
            .firstOrNull { item ->
                val start = ScheduleTime.epoch(item.nextOccurrence ?: item.due)
                val end = start + DEFAULT_DURATION_MS
                proposedStartEpoch < end && start < proposedEnd
            }
    }
}
