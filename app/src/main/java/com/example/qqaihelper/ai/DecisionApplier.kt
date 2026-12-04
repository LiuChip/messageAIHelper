package com.example.qqaihelper.ai

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.qqaihelper.data.Action
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.AnalysisResult
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.ConflictDetector
import com.example.qqaihelper.data.Decision
import com.example.qqaihelper.data.DraftRepository
import com.example.qqaihelper.data.Event
import com.example.qqaihelper.data.EventRepository
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleTime
import com.example.qqaihelper.data.inTransaction
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.json.JSONObject.NULL

/**
 * 代码侧判定（任务 11）：把 LLM 的 [Decision] 变成 DB 写入或草稿。
 *
 * 判定规则（DESIGN.md:2511-2518，全部由代码强制，不信任 LLM 自我把关）：
 * 1. `confidence < 0.7` → 不写 item，进草稿箱（draft，status pending），
 *    结果引用 draftId 供人工确认；
 * 2. `action = update` 但目标事件不存在（或已归档/为 null）→ 降级为 create，
 *    降级原因写入 audit reason；
 * 3. 时间在过去 → 直接拒绝：不写 item、不进草稿，仅 rejected audit；
 * 4. 与已有有效条目时间重叠 → 只标「可能冲突」进草稿，绝不覆盖已有条目；
 * 5. 合法 create → 落 item（ai_created=1），目标 event 真实 SQL 校验后才挂载；
 * 6. ignore → 不落 item，仅 audit；
 * 7. 无日期（或自然语言日期）→ 严格 now+180 天，due_inferred=1，保 due_raw。
 *
 * 时间约定：计算一律用 epoch Long；落库一律 [ScheduleTime.iso] 的 ISO 文本，
 * 绝不把 epoch 存进数据库。
 *
 * 边界决议（任务 11 范围内，见 evidence/batch-1/task11.txt）：
 * - 任务 11 无自然语言日期解析器：due_text/due_raw 只有精确且**日历合法**的
 *   ISO 文本才视为已解析；形似 ISO 但日历非法（月 13、2 月 30 日、25 时）
 *   按「未解析」回退 now+180 天推断，原词存进 due_raw；
 * - 冲突检测只针对「已解析的确定时间」：180 天推断值不是真实时间主张，
 *   模糊事项彼此不构成冲突（否则所有无日期条目都撞在同一时刻）；已有条目
 *   侧同理——推断 due 的既有条目不参与冲突判定（占位时间不是真实主张，
 *   真日程不该撞上它的假时间）；
 * - 合法 update 的语义是「给目标事件补一条新条目」：原条目字段一字不动，
 *   容器内既有条目时间重合属正常（如补交截止时间）不做拦截；与**其他
 *   事件**的确定时间仍做冲突检测（DESIGN 规则 4 未限定作用域），
 *   检测面为快照剔除目标事件自身条目。
 *
 * 事务：单次 [apply] 的全部写操作（item+audit 或 draft+audit）包在一个
 * DB 事务里，任何一步失败整体回滚（draft 原子性）。
 *
 * 本类不写系统日历；冲突只标记不覆盖。
 */
class DecisionApplier(
    private val itemRepository: ItemRepository,
    private val eventRepository: EventRepository,
    private val draftRepository: DraftRepository,
    private val helper: SQLiteOpenHelper,
    private val clock: Clock,
    private val draftWriter: (
        source: String,
        rawContent: String,
        proposedJson: String,
        reason: String,
        now: Long
    ) -> Long = { source, rawContent, proposedJson, reason, now ->
        draftRepository.insertDraft(source, rawContent, proposedJson, reason, now)
    },
    /** 提交后对已落 item 的提醒同步（I1 修复）。默认空实现便于纯 JVM 测试。 */
    private val reminderSync: (item: Item) -> Unit = {}
) {

    /**
     * 按判定规则落库/落草稿。
     *
     * @param request 原始分析请求（来源字段、原文用于草稿与兜底标题）
     * @param decision LLM 决策（保持不可变，原样返回在结果里）
     * @param effectiveSnapshot 当前有效条目快照（[ItemRepository.queryEffective] 的结果，
     *        由调用方在分析开始时取好，避免 applier 内重复查询）
     */
    fun apply(
        request: AnalysisRequest,
        decision: Decision,
        effectiveSnapshot: List<Item>
    ): AnalysisResult {
        val now = clock.now()
        val db = helper.writableDatabase
        val result = db.inTransaction {
            // 批次归属：每次分析一个 change_transaction（C1 修复），后续 ai_undo
            // 以批次为单位一键撤销。ID 稳定写入 audit_log.transaction_id。
            val transactionId = UUID.randomUUID().toString()
            insertTransaction(db, transactionId, now)
            if (decision.confidence < CONFIDENCE_THRESHOLD) {
                // 规则 1：低置信度 → 草稿 + 转人工审计
                draftForHuman(
                    request, decision,
                    "（置信度 ${decision.confidence} < $CONFIDENCE_THRESHOLD，转人工确认）",
                    ACTION_LOW_CONFIDENCE, db, transactionId, now
                )
            } else if (decision.action == Action.IGNORE) {
                // 规则 6：ignore → 仅审计
                audit(db, ACTION_IGNORE, null, transactionId, decision.reason, now)
                AnalysisResult(decision, emptyList(), null)
            } else {
                applyWriting(request, decision, effectiveSnapshot, db, transactionId, now)
            }
        }
        // I1 修复：提交成功后对落库 task 同步提醒（AlarmManager IPC 不放 DB 事务内）。
        // 撤销（ai_created 软删）时由 AiUndoRepository.cancel 兜底清理闹钟。
        result.itemIds.forEach { id ->
            itemRepository.get(id)?.let { item ->
                runCatching { reminderSync(item) }
                    .onFailure { android.util.Log.e(TAG, "已提交条目的提醒同步失败，保留分析结果 itemId=$id", it) }
            }
        }
        return result
    }

    // ==================== 内部路径 ====================

    /**
     * 写 item 的三条路径：拒绝（过去）、降级 create、合法 update/create。
     */
    private fun applyWriting(
        request: AnalysisRequest,
        decision: Decision,
        effectiveSnapshot: List<Item>,
        db: SQLiteDatabase,
        transactionId: String,
        now: Long
    ): AnalysisResult {
        // 时间解析：精确 ISO 才算已解析；否则 now+180 天推断（due_raw 保原词）。
        val resolution = resolveDue(decision, request, now)

        // 规则 3：过去时间直接拒绝——不写 item、不进草稿，仅 rejected audit。
        if (resolution.past) {
            audit(
                db, ACTION_REJECTED_PAST, null, transactionId,
                "${decision.reason}；时间在过去（${resolution.iso}），直接拒绝", now
            )
            return AnalysisResult(decision, emptyList(), null)
        }

        // 规则 2 前置：目标事件真实 SQL 校验（不存在或已归档都视为无效）。
        val target: Event? = decision.targetEventId?.let { eventRepository.get(it) }
        val validTarget = target != null && target.status != STATUS_ARCHIVED

        // 规则 2：update 无有效目标 → 降级 create（不挂载，audit 记录降级原因）。
        if (decision.action == Action.UPDATE && !validTarget) {
            // 降级后的 create 同样受冲突检测约束（确定时间才检测）。
            val conflict = conflictOf(resolution, effectiveSnapshot)
            if (conflict != null) {
                return draftForHuman(
                    request, decision, conflictNote(conflict), ACTION_CONFLICT,
                    db, transactionId, now
                )
            }
            val itemId = insertItem(request, decision, resolution, attachEventId = null, now)
            audit(
                db, ACTION_DOWNGRADE, itemId, transactionId,
                "${decision.reason}；目标事件不存在或已归档，降级为 create", now
            )
            return AnalysisResult(decision, listOf(itemId), null)
        }

        // 规则 5（update 分支）：合法 update 只给目标事件补一条新条目，
        // 原条目字段一字不动；容器内既有条目时间重合属正常，不做拦截。
        // 与其他事件的确定时间仍做冲突检测（DESIGN 规则 4 未限定作用域），
        // 检测面为快照剔除目标事件自身条目。
        if (decision.action == Action.UPDATE) {
            val attachedTarget = requireNotNull(target) {
                "UPDATE 分支到达此处前 validTarget 已校验，target 不可能为 null"
            }
            val conflict = conflictOf(
                resolution, effectiveSnapshot.filter { it.eventId != attachedTarget.id }
            )
            if (conflict != null) {
                return draftForHuman(
                    request, decision, conflictNote(conflict), ACTION_CONFLICT,
                    db, transactionId, now
                )
            }
            val itemId = insertItem(
                request, decision, resolution, attachEventId = attachedTarget.id, now
            )
            audit(db, ACTION_UPDATE, itemId, transactionId, decision.reason, now)
            return AnalysisResult(decision, listOf(itemId), null)
        }

        // 规则 4：create 先做冲突检测（仅确定时间；重叠只标「可能冲突」进草稿）。
        val conflict = conflictOf(resolution, effectiveSnapshot)
        if (conflict != null) {
            return draftForHuman(
                request, decision, conflictNote(conflict), ACTION_CONFLICT,
                db, transactionId, now
            )
        }

        // 规则 5：合法 create 落 item（ai_created=1），目标真实存在且未归档才挂载；
        // 归档事件绝不挂载（挂载会经 create 的刷新器把归档容器复活）。
        val itemId = insertItem(
            request, decision, resolution,
            attachEventId = target?.takeIf { validTarget }?.id, now
        )
        audit(db, ACTION_CREATE, itemId, transactionId, decision.reason, now)
        return AnalysisResult(decision, listOf(itemId), null)
    }

    /** 草稿路径：审计 + 草稿同事务写入，返回引用 draftId 的结果。 */
    private fun draftForHuman(
        request: AnalysisRequest,
        decision: Decision,
        note: String,
        auditAction: String,
        db: SQLiteDatabase,
        transactionId: String,
        now: Long
    ): AnalysisResult {
        val reason = "${decision.reason}$note"
        audit(db, auditAction, null, transactionId, reason, now)
        val draftId = draftWriter(
            request.source.name, request.rawContent, decisionJson(decision), reason, now
        )
        return AnalysisResult(decision, emptyList(), draftId)
    }

    /**
     * 冲突检测：只有已解析的确定时间才参与（推断值不是真实时间主张）。
     */
    private fun conflictOf(
        resolution: DueResolution,
        effectiveSnapshot: List<Item>
    ): Item? =
        if (resolution.inferred) null
        else ConflictDetector.findConflict(resolution.epoch, effectiveSnapshot)

    private fun conflictNote(conflict: Item): String =
        "；与已有日程『${conflict.title}』可能冲突"

    // ==================== 时间解析 ====================

    /** 单次决策的时间解析结果。past 由注入 Clock 判定，不读真机时钟。 */
    private class DueResolution(
        val epoch: Long,
        val iso: String,
        val inferred: Boolean,
        val dueRaw: String?,
        val past: Boolean
    )

    /**
     * 规则 7 的落地：due_text/due_raw 里只有精确且**日历上合法**的 ISO 文本
     * 才算「已解析」（任务 11 无 NL 解析器）；否则 now+180 天推断，原词
     * （due_raw 优先，其次 due_text，最后原文兜底）存进 due_raw 列。
     *
     * 防御：LLM 可能产出形如 ISO 但日历非法的串（`2027-13-01`、
     * `2027-02-30T25:00` 等）——正则只查形状，[ScheduleTime.epoch] 的
     * SMART 解析会静默滚到别的时刻或直接抛 [DateTimeParseException]。
     * 这里统一按「解析失败」处理：回退 180 天推断、原词保留 due_raw，
     * 绝不让异常逃出 [apply]、也绝不静默改写 LLM 写下的时间主张。
     */
    private fun resolveDue(
        decision: Decision,
        request: AnalysisRequest,
        now: Long
    ): DueResolution {
        val explicit = explicitEpoch(decision)
        return if (explicit != null) {
            DueResolution(
                epoch = explicit,
                iso = ScheduleTime.iso(explicit),
                inferred = false,
                dueRaw = decision.dueRaw,
                past = explicit < now
            )
        } else {
            val epoch = now + INFERRED_DUE_OFFSET_MS
            DueResolution(
                epoch = epoch,
                iso = ScheduleTime.iso(epoch),
                inferred = true,
                dueRaw = decision.dueRaw ?: decision.dueText ?: request.rawContent,
                past = false
            )
        }
    }

    private fun explicitEpoch(decision: Decision): Long? {
        val candidates = listOfNotNull(decision.dueText, decision.dueRaw)
        for (candidate in candidates) {
            if (ScheduleTime.PATTERN.matches(candidate)) {
                try {
                    val epoch = ScheduleTime.epoch(candidate)
                    // 往返校验：SMART 解析会把 2 月 30 日静默滚成 2 月 28 日、
                    // 25 时静默滚到次日 1 时——解析不抛异常不等于文本合法。
                    // 只有已经是规范定宽形式的文本才能原样复原；复原不一致
                    // 的一律视为「未解析」，走推断回退，原词留在 due_raw。
                    if (ScheduleTime.iso(epoch) == candidate) return epoch
                } catch (_: DateTimeParseException) {
                    // 形似 ISO 但字段越界（25:00 等，SMART 也抛）→ 视为未解析。
                }
            }
        }
        return null
    }

    // ==================== 落库与审计 ====================

    /** 规则 5：AI 创建的 item 一律 ai_created=1（一键撤销依赖此列）。 */
    private fun insertItem(
        request: AnalysisRequest,
        decision: Decision,
        resolution: DueResolution,
        attachEventId: Long?,
        now: Long
    ): Long {
        val item = Item(
            id = 0L,
            eventId = attachEventId,
            // LLM 未给 type 时按 MEMO 落库（DESIGN item 三类中备忘是最低
            // 假设——不冒充日程/任务，用户可在草稿确认后改）。
            type = decision.type ?: ItemType.MEMO,
            // 空白标题（""）与 null 同样走原文兜底，不留空标题行。
            title = decision.title?.take(TITLE_FALLBACK_LEN)?.takeIf { it.isNotBlank() }
                ?: request.rawContent.take(TITLE_FALLBACK_LEN).ifBlank { "未命名" },
            due = resolution.iso,
            dueInferred = resolution.inferred,
            // 空白原词（""）视同无词，存 null 而不是空串。
            dueRaw = resolution.dueRaw?.takeIf { it.isNotBlank() },
            nextOccurrence = null,
            rrule = null,
            done = false,
            content = decision.content?.takeIf { it.isNotBlank() },
            sourceItems = null,
            mergedInto = null,
            deletedAt = null,
            sourceApp = request.sourceApp,
            sourceSender = request.sourceSender,
            importance = null,
            aiCreated = true,
            createdAt = ScheduleTime.iso(now),
            updatedAt = null
        )
        return itemRepository.create(item, now)
    }

    /** 决策回放 JSON：存进草稿的 proposed_json，供人工确认界面原样重放。 */
    private fun decisionJson(decision: Decision): String = JSONObject().apply {
        put("action", decision.action.name.lowercase())
        put("target_event_id", decision.targetEventId ?: NULL)
        put("confidence", decision.confidence)
        put("reason", decision.reason)
        put("title", decision.title ?: NULL)
        put("due_text", decision.dueText ?: NULL)
        put("type", decision.type?.let { it.name.lowercase() } ?: NULL)
        put("content", decision.content ?: NULL)
        put("due_raw", decision.dueRaw ?: NULL)
    }.toString()

    /** 每次分析一个批次行（C1 修复）：ai_undo 按批次撤销的锚点。 */
    private fun insertTransaction(db: SQLiteDatabase, transactionId: String, now: Long) {
        db.insertOrThrow(
            "change_transaction", null,
            ContentValues().apply {
                put("id", transactionId)
                put("status", STATUS_APPLIED)
                put("created_at", ScheduleTime.iso(now))
                put("applied_at", ScheduleTime.iso(now))
            }
        )
    }

    private fun audit(
        db: SQLiteDatabase,
        action: String,
        itemId: Long?,
        transactionId: String,
        reason: String,
        now: Long
    ) {
        db.insertOrThrow(
            "audit_log", null,
            ContentValues().apply {
                put("action", action)
                if (itemId != null) put("item_id", itemId) else putNull("item_id")
                put("transaction_id", transactionId)
                put("reason", reason)
                put("created_at", ScheduleTime.iso(now))
            }
        )
    }

    private companion object {
        const val TAG = "DecisionApplier"
        const val CONFIDENCE_THRESHOLD = 0.7
        val INFERRED_DUE_OFFSET_MS: Long = TimeUnit.DAYS.toMillis(180)
        const val TITLE_FALLBACK_LEN = 50
        const val STATUS_ARCHIVED = "archived"
        const val STATUS_APPLIED = "applied"

        const val ACTION_IGNORE = "ai_ignore"
        const val ACTION_LOW_CONFIDENCE = "ai_low_confidence"
        const val ACTION_REJECTED_PAST = "ai_rejected_past"
        const val ACTION_CONFLICT = "ai_conflict"
        const val ACTION_DOWNGRADE = "ai_downgrade"
        const val ACTION_CREATE = "ai_create"
        const val ACTION_UPDATE = "ai_update"
    }
}
