package com.example.qqaihelper.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.qqaihelper.AppLogger
import com.example.qqaihelper.data.Action
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.AnalysisResult
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.Decision
import com.example.qqaihelper.data.DraftRepository
import com.example.qqaihelper.data.EventRepository
import com.example.qqaihelper.data.InputSource
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ProfileRepository
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 代码侧判定矩阵测试（任务 11；DESIGN.md:2511-2518 判定规则全部代码强制）。
 *
 * 矩阵（plan RED 行逐项）：
 * 1. confidence < 0.7           → 进草稿箱（无 item 写入，status pending，结果引用 draftId）；
 *    边界 0.7 本身不算低——严格小于。
 * 2. update 但 target 不存在     → 降级为 create（reason 记录降级，落 audit）；
 *    target 为 null 同样降级；target 是归档事件同样降级且不挂载。
 * 3. 时间在过去                  → 直接拒绝（无 item、无草稿，仅 rejected audit）。
 * 4. 与已有有效条目区间重叠       → 只标「可能冲突」进草稿，绝不覆盖已有条目
 *    （[start,end) 半开区间，无结束默认 60 分钟）。
 * 5. ignore                     → 不落 item，仅 audit。
 * 6. 合法 create                 → 落 item（ai_created=1，due 边界转 ISO，绝不存 epoch）；
 *    有合法 target_event_id 时挂到该事件。
 * 7. 合法 update                 → 只给目标事件补一条新 item，原字段一字不动。
 * 8. 无日期 create               → 严格 now+180 天，due_inferred=1，保 due_raw；
 *    自然语言 due_text（如「明天下午三点」）同样按 180 天推断回退。
 *
 * 另含（VERIFY/质量项）：端到端真实协调器决策（fake LLM → DecisionParser → applier）、
 * 非法 JSON 永不清空现有 item、draft 失败时整事务回滚（draft 原子性）、
 * 过去时间采用注入 Clock（全部断言基于固定 NOW，不依赖真机时间）。
 *
 * 真实 SQLite（ApplicationProvider + deleteDatabase，同 AnalysisCoordinatorTest 模式）。
 */
@RunWith(AndroidJUnit4::class)
class DecisionApplierTest {

    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var items: ItemRepository
    private lateinit var events: EventRepository
    private lateinit var drafts: DraftRepository
    private lateinit var profiles: ProfileRepository
    private lateinit var applier: DecisionApplier
    private lateinit var coordinator: AnalysisCoordinator

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        items = ItemRepository(helper)
        events = EventRepository(helper)
        drafts = DraftRepository(helper)
        profiles = ProfileRepository(helper)
        applier = DecisionApplier(items, events, drafts, helper, FixedClock(NOW))
        coordinator = AnalysisCoordinator(
            items, profiles, RecordingLlmClient("""{"action":"ignore","confidence":0.9,"reason":"r"}"""),
            FixedClock(NOW)
        )
        AppLogger.init(context)
        AppLogger.clearLog()
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun taskReminderIsRecordedInSameDatabaseTransaction() {
        val due = ScheduleTime.iso(NOW + DAY)
        val result = applier.apply(
            textRequest(), decision(title = "事务提醒", dueText = due, type = ItemType.TASK),
            items.queryEffective(NOW)
        )
        val id = result.itemIds.single()
        db.rawQuery(
            "SELECT trigger_at, request_code, status FROM reminder WHERE item_id = ?",
            arrayOf(id.toString())
        ).use {
            assertTrue("分析事务必须持久化提醒记录", it.moveToFirst())
            assertEquals(due, it.getString(0))
            assertEquals(id.hashCode(), it.getInt(1))
            assertEquals("scheduled", it.getString(2))
        }
        applier.apply(
            textRequest(), decision(
                title = "普通备忘", dueText = ScheduleTime.iso(NOW + 2 * DAY), type = ItemType.MEMO
            ),
            items.queryEffective(NOW)
        )
        val memoId = db.rawQuery("SELECT id FROM item WHERE title = '普通备忘'", null).use {
            it.moveToFirst(); it.getLong(0)
        }
        db.rawQuery("SELECT 1 FROM reminder WHERE item_id = ?", arrayOf(memoId.toString())).use {
            assertFalse("备忘不得产生提醒", it.moveToFirst())
        }
    }

    // ==================== 矩阵 1：confidence < 0.7 进草稿箱 ====================

    @Test
    fun reminderFailureAfterCommitReturnsPersistedResult() {
        val failingReminder = DecisionApplier(
            items, events, drafts, helper, FixedClock(NOW),
            reminderSync = { error("simulated alarm IPC failure") }
        )
        val result = failingReminder.apply(
            textRequest(),
            decision(title = "事务已提交", dueText = ScheduleTime.iso(NOW + DAY)),
            items.queryEffective(NOW)
        )

        val itemId = result.itemIds.single()
        assertNotNull("Alarm 失败不能抹去已提交 item", items.get(itemId))
        assertEquals("ai_create", auditActions().single())
    }

    @Test
    fun lowConfidenceGoesToDraftInsteadOfItem() {
        val d = decision(
            action = Action.CREATE, confidence = 0.5,
            reason = "低置信度判断", title = "体检",
            dueText = ScheduleTime.iso(NOW + 3 * DAY)
        )
        val request = textRequest("明天体检")

        val result = applier.apply(request, d, items.queryEffective(NOW))

        assertEquals(0L, itemCount())
        assertEquals(d, result.decision)
        assertTrue(result.itemIds.isEmpty())
        assertNotNull("结果必须引用 draftId", result.draftId)

        val pending = drafts.listPending()
        assertEquals(1, pending.size)
        val entry = pending.single()
        assertEquals(result.draftId, entry.id)
        assertEquals("TEXT", entry.source)
        assertEquals("明天体检", entry.rawContent)
        assertTrue("草稿 reason 需注明转人工", entry.reason.contains("转人工"))
        assertTrue("草稿 reason 保留原判断", entry.reason.contains("低置信度判断"))
        assertTrue("草稿保存提议 JSON", entry.proposedJson.contains("\"action\":\"create\""))
        assertTrue(entry.proposedJson.contains("体检"))
        assertEquals("pending", entry.status)
        assertEquals(listOf("ai_low_confidence"), auditActions())
    }

    @Test
    fun confidenceBoundary070IsAppliedNotDrafted() {
        // 0.7 本身不是「低于 0.7」——严格小于才进草稿
        val d = decision(confidence = 0.7, title = "边界条目", dueText = ScheduleTime.iso(NOW + DAY))

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(1L, itemCount())
        assertEquals(0L, draftCount())
        assertEquals(1, result.itemIds.size)
        assertNull(result.draftId)
    }

    // ==================== 矩阵 2：update 无目标 → 降级 create ====================

    @Test
    fun updateWithMissingTargetDowngradesToCreate() {
        // 目标事件不存在
        val nonexistent = decision(
            action = Action.UPDATE, targetEventId = 999L, confidence = 0.85,
            reason = "补充", title = "降级后条目",
            dueText = ScheduleTime.iso(NOW + 2 * DAY), type = ItemType.TASK
        )
        val resultA = applier.apply(textRequest(), nonexistent, items.queryEffective(NOW))

        assertEquals(1L, itemCount())
        val itemA = items.get(resultA.itemIds.single())!!
        assertNull("无有效目标不挂载", itemA.eventId)
        assertTrue("降级后的 create 仍是 AI 创建", itemA.aiCreated)
        assertEquals(listOf("ai_downgrade"), auditActions())
        assertTrue("降级必须记录在 reason", auditRows().single().second.contains("降级"))

        // target 为 null 同样降级
        val nullTarget = decision(
            action = Action.UPDATE, targetEventId = null, confidence = 0.9,
            reason = "补充2", title = "第二条", dueText = ScheduleTime.iso(NOW + 3 * DAY)
        )
        applier.apply(textRequest(), nullTarget, items.queryEffective(NOW))

        assertEquals(2L, itemCount())
        assertEquals(2, auditActions().count { it == "ai_downgrade" })
        assertEquals(0L, draftCount())
    }

    @Test
    fun updateWithArchivedTargetDowngradesAndDoesNotAttach() {
        val archivedEvent = insertEventRaw("旧容器", status = "archived")
        val d = decision(
            action = Action.UPDATE, targetEventId = archivedEvent, confidence = 0.9,
            reason = "目标已归档", title = "归档降级",
            dueText = ScheduleTime.iso(NOW + DAY)
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        val item = items.get(result.itemIds.single())!!
        assertNull("归档事件不是有效目标，不挂载", item.eventId)
        assertEquals(1L, itemCount())
        assertEquals(listOf("ai_downgrade"), auditActions())
    }

    // ==================== 矩阵 3：过去时间直接拒绝 ====================

    @Test
    fun pastDueIsRejectedWithAuditOnlyAndNoItem() {
        createItem("既有安排", NOW + DAY)
        val pastIso = ScheduleTime.iso(NOW - DAY)
        val d = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "过期安排", title = "过去的事", dueText = pastIso
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals("拒绝不写 item，既有条目不受影响", 1L, itemCount())
        assertEquals("过去时间不进草稿（rejected audit）", 0L, draftCount())
        assertTrue(result.itemIds.isEmpty())
        assertNull(result.draftId)
        val audits = auditRows()
        assertEquals(1, audits.size)
        assertEquals("ai_rejected_past", audits.single().first)
        assertTrue("拒绝 reason 需含被拒时间", audits.single().second.contains(pastIso))
    }

    // ==================== 矩阵 4：区间重叠只标冲突，绝不覆盖 ====================

    @Test
    fun overlappingCreateGoesToDraftAndNeverOverwritesExisting() {
        val existing = createItem("原有会议", NOW + 2 * HOUR, content = "原内容")
        val overlapIso = ScheduleTime.iso(NOW + 2 * HOUR)
        val d = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "时间重叠测试", title = "撞车安排", dueText = overlapIso
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals("重叠不写新 item", 1L, itemCount())
        val unchanged = items.get(existing)!!
        assertEquals("原有条目一字不动", "原有会议", unchanged.title)
        assertEquals(ScheduleTime.iso(NOW + 2 * HOUR), unchanged.due)
        assertEquals("原内容", unchanged.content)
        assertNull(unchanged.updatedAt)

        val pending = drafts.listPending()
        assertEquals(1, pending.size)
        assertEquals(result.draftId, pending.single().id)
        assertTrue("草稿 reason 需标「可能冲突」", pending.single().reason.contains("可能冲突"))
        assertTrue(pending.single().reason.contains("时间重叠测试"))
        assertTrue(result.itemIds.isEmpty())
        assertEquals(listOf("ai_conflict"), auditActions())

        // 对照：不重叠的远期 create 正常落库（[2h,3h) 与 [10h,11h) 不相交）
        val ok = decision(
            confidence = 0.9, reason = "不重叠",
            title = "远期安排", dueText = ScheduleTime.iso(NOW + 10 * HOUR)
        )
        applier.apply(textRequest(), ok, items.queryEffective(NOW))
        assertEquals(2L, itemCount())
        assertEquals("草稿仍只有重叠那条", 1, drafts.listPending().size)
    }

    @Test
    fun touchingIntervalsDoNotConflict() {
        // 半开区间 [start,end)：[2h,3h) 与 [3h,4h) 首尾相接不算重叠
        createItem("边界会议", NOW + 2 * HOUR)
        val d = decision(
            confidence = 0.9, reason = "紧随其后",
            title = "下一场", dueText = ScheduleTime.iso(NOW + 3 * HOUR)
        )

        applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(2L, itemCount())
        assertEquals(0L, draftCount())
        assertEquals(listOf("ai_create"), auditActions())
    }

    // ==================== 矩阵 5：ignore 仅 audit ====================

    @Test
    fun ignoreOnlyWritesAuditRow() {
        val d = decision(action = Action.IGNORE, confidence = 0.9, reason = "广告，忽略")

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(0L, itemCount())
        assertEquals(0L, draftCount())
        assertEquals(AnalysisResult(d, emptyList(), null), result)
        val audits = auditRows()
        assertEquals(listOf("ai_ignore"), audits.map { it.first })
        assertTrue(audits.single().second.contains("广告"))
    }

    // ==================== 矩阵 6：合法 create 落 item（ai_created=1） ====================

    @Test
    fun validCreatePersistsItemWithAiCreatedFlag() {
        val request = AnalysisRequest(
            source = InputSource.NOTIFICATION, rawContent = "明天体检",
            sourceApp = "com.tencent.mm", sourceSender = "张三", documentUri = null
        )
        val dueIso = ScheduleTime.iso(NOW + 3 * DAY)
        val d = decision(
            action = Action.CREATE, targetEventId = null, confidence = 0.9,
            reason = "新任务", title = "体检", dueText = dueIso,
            type = ItemType.TASK, content = "带身份证"
        )

        val result = applier.apply(request, d, items.queryEffective(NOW))

        assertEquals(d, result.decision)
        assertNull(result.draftId)
        assertEquals(1, result.itemIds.size)
        val item = items.get(result.itemIds.single())!!
        assertEquals(ItemType.TASK, item.type)
        assertEquals("体检", item.title)
        assertEquals("due 边界转 ISO，不存 epoch", dueIso, item.due)
        assertFalse(item.dueInferred)
        assertNull(item.dueRaw)
        assertEquals("带身份证", item.content)
        assertEquals("com.tencent.mm", item.sourceApp)
        assertEquals("张三", item.sourceSender)
        assertNull(item.eventId)
        // ai_created 列真实写 1（一键撤销依赖它）
        val rawFlag = db.rawQuery(
            "SELECT ai_created FROM item WHERE id = ?", arrayOf(item.id.toString())
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, rawFlag)
        assertEquals(listOf("ai_create"), auditActions())
        val auditItemId = db.rawQuery("SELECT item_id FROM audit_log", null)
            .use { it.moveToFirst(); it.getLong(0) }
        assertEquals(item.id, auditItemId)
    }

    @Test
    fun validCreateAttachesToExistingTargetEvent() {
        val event = insertEventRaw("校招")
        val d = decision(
            action = Action.CREATE, targetEventId = event, confidence = 0.9,
            reason = "挂到事件", title = "笔试",
            dueText = ScheduleTime.iso(NOW + 4 * DAY), type = ItemType.SCHEDULE
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(event, items.get(result.itemIds.single())!!.eventId)
    }

    @Test
    fun createWithArchivedTargetDoesNotAttachOrResurrect() {
        // 复审补测：create 的 target 已归档 → 不挂载，且绝不复活归档事件
        // （ItemRepository.create 的刷新器有把容器拉回 active 的副作用）。
        val archivedEvent = insertEventRaw("已归档容器", status = "archived")
        val d = decision(
            action = Action.CREATE, targetEventId = archivedEvent, confidence = 0.9,
            reason = "指向归档", title = "挂不上",
            dueText = ScheduleTime.iso(NOW + DAY)
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        val item = items.get(result.itemIds.single())!!
        assertNull("归档 target 不挂载", item.eventId)
        val eventStatus = db.rawQuery(
            "SELECT status FROM event WHERE id = ?", arrayOf(archivedEvent.toString())
        ).use { it.moveToFirst(); it.getString(0) }
        assertEquals("归档事件不得被复活", "archived", eventStatus)
        assertEquals(listOf("ai_create"), auditActions())
    }

    // ==================== 矩阵 7：合法 update 只补充，原字段不动 ====================

    @Test
    fun validUpdateSupplementsEventPreservingOriginalFields() {
        val event = insertEventRaw("实验报告容器")
        val original = createItem(
            "交实验报告", NOW + 5 * DAY,
            type = ItemType.SCHEDULE, eventId = event, content = "原内容"
        )
        val dueIso = ScheduleTime.iso(NOW + 5 * DAY)
        val d = decision(
            action = Action.UPDATE, targetEventId = event, confidence = 0.9,
            reason = "补充具体时间", title = "补充：下午两点交",
            dueText = dueIso, content = "下午2点"
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(1, result.itemIds.size)
        val supplement = items.get(result.itemIds.single())!!
        assertEquals(event, supplement.eventId)
        assertEquals("补充：下午两点交", supplement.title)
        assertEquals("下午2点", supplement.content)
        assertEquals(dueIso, supplement.due)
        assertTrue(supplement.aiCreated)

        val x = items.get(original)!!
        assertEquals("原有条目字段一字不动", "交实验报告", x.title)
        assertEquals(ScheduleTime.iso(NOW + 5 * DAY), x.due)
        assertEquals("原内容", x.content)
        assertNull("原条目 updated_at 不被触碰", x.updatedAt)
        assertEquals(2L, itemCount())
        assertEquals(listOf("ai_update"), auditActions())
    }

    // ==================== 矩阵 8：无日期 create → now+180 天保 due_raw ====================

    @Test
    fun noDateCreateUsesNowPlus180Days() {
        val expected = ScheduleTime.iso(NOW + 180 * DAY)

        // 完全无日期：due_raw = 原词
        val noDate = decision(confidence = 0.9, reason = "近期再说", title = "模糊事项", dueRaw = "近期")
        applier.apply(textRequest(), noDate, items.queryEffective(NOW))
        val eff1 = items.queryEffective(NOW)
        assertEquals(1, eff1.size)
        assertEquals("严格 now+180 天", expected, eff1.single().due)
        assertTrue(eff1.single().dueInferred)
        assertEquals("近期", eff1.single().dueRaw)

        // 自然语言 due_text（任务 11 无 NL 解析器）同样回退 180 天并保 due_raw
        val natural = decision(
            confidence = 0.9, reason = "口语时间", title = "口语时间",
            dueText = "明天下午三点"
        )
        applier.apply(textRequest(), natural, items.queryEffective(NOW))
        val eff2 = items.queryEffective(NOW)
        assertEquals(2, eff2.size)
        val second = eff2.first { it.title == "口语时间" }
        assertEquals(expected, second.due)
        assertTrue(second.dueInferred)
        assertEquals("明天下午三点", second.dueRaw)
    }

    // ==================== 端到端：真实协调器决策 → applier ====================

    @Test
    fun coordinatorEndToEndAppliesRealDecision() {
        val dueIso = ScheduleTime.iso(NOW + DAY)
        val reply = """{"action":"create","target_event_id":null,"confidence":0.95,"reason":"新安排","title":"周五聚餐","due_text":"$dueIso","type":"schedule","content":null,"due_raw":null}"""
        coordinator = AnalysisCoordinator(
            items, profiles, RecordingLlmClient(reply), FixedClock(NOW)
        )
        val request = textRequest("周五晚上聚餐")

        val analysis = runBlocking { coordinator.analyze(request) }
        assertEquals(Action.CREATE, analysis.decision.action)
        assertEquals("周五聚餐", analysis.decision.title)

        val result = applier.apply(request, analysis.decision, items.queryEffective(NOW))

        assertEquals(1, result.itemIds.size)
        val item = items.get(result.itemIds.single())!!
        assertEquals("周五聚餐", item.title)
        assertEquals(dueIso, item.due)
        assertEquals(ItemType.SCHEDULE, item.type)
        assertTrue(item.aiCreated)
        assertEquals(1L, itemCount())
    }

    // ==================== VERIFY：非法 JSON 永不清空现有 item ====================

    @Test
    fun invalidJsonNeverClearsExistingItems() {
        createItem("安排一", NOW + DAY)
        createItem("安排二", NOW + 2 * DAY)
        coordinator = AnalysisCoordinator(
            items, profiles,
            RecordingLlmClient("""{"action":"create","confidence":0.9}"""), // 缺 reason
            FixedClock(NOW)
        )

        var thrown = false
        try {
            runBlocking { coordinator.analyze(textRequest()) }
        } catch (e: DecisionParseException) {
            thrown = true
        }
        assertTrue("非法 JSON 必须 DecisionParseException", thrown)

        assertEquals(2L, itemCount())
        assertEquals(2, items.queryEffective(NOW).size)
        assertEquals(0L, draftCount())
        assertEquals(0L, auditCount())
    }

    // ==================== draft 原子性：失败整事务回滚 ====================

    @Test
    fun draftFailureRollsBackAudit() {
        // DraftRepository 是 final 类：用 applier 的 draftWriter 缝隙注入失败
        val throwingApplier = DecisionApplier(
            items, events, drafts, helper, FixedClock(NOW),
            draftWriter = { _, _, _, _, _ ->
                throw IllegalStateException("draft insert failure (atomicity test)")
            }
        )
        val d = decision(confidence = 0.5, reason = "低置信度", title = "原子性条目")

        try {
            throwingApplier.apply(textRequest(), d, items.queryEffective(NOW))
            fail("draft 插入失败必须抛出")
        } catch (e: IllegalStateException) {
            // 预期：同事务内先写的 audit 行必须随之回滚
        }

        assertEquals("audit 行必须回滚", 0L, auditCount())
        assertEquals(0L, itemCount())
        assertEquals(0L, draftCount())
    }

    // ==================== 审查加固：形似 ISO 日历非法 → 按未解析回退 ====================

    @Test
    fun calendarInvalidIsoLikeFallsBackToInferred() {
        // 2027-02-30 不是合法日历日：SMART 解析会抛 DateTimeParseException
        // 或静默滚到 3 月 2 日——必须按「未解析」回退 180 天推断，原词留 due_raw。
        val d = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "非法日历日", title = "假 ISO",
            dueText = "2027-02-30T08:00:00.000Z"
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals(1, result.itemIds.size)
        val item = items.get(result.itemIds.single())!!
        assertEquals("形似 ISO 但日历非法 → 180 天推断", ScheduleTime.iso(NOW + 180 * DAY), item.due)
        assertTrue(item.dueInferred)
        assertEquals("原词保留 due_raw", "2027-02-30T08:00:00.000Z", item.dueRaw)
        assertEquals(listOf("ai_create"), auditActions())
    }

    // ==================== 审查加固：推断占位不参与冲突判定 ====================

    @Test
    fun inferredExistingItemDoesNotConflictWithRealSchedule() {
        // 既有条目是 180 天推断占位（due_inferred=1）：真日程不该撞上它的假时间。
        // 若不剔除推断条目，本用例所有条目会撞在同一 now+180d 时刻而进草稿。
        db.insertOrThrow(
            "item", null,
            ContentValues().apply {
                putNull("event_id")
                put("type", "memo")
                put("title", "模糊备忘")
                put("due", ScheduleTime.iso(NOW + 180 * DAY))
                put("due_inferred", 1)
                put("due_raw", "近期")
                put("done", 0)
                put("ai_created", 0)
                put("created_at", ScheduleTime.iso(NOW))
            }
        )
        // 真日程给一个与推断占位完全相同的时刻
        val sameInstant = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "真日程", title = "真实安排",
            dueText = ScheduleTime.iso(NOW + 180 * DAY)
        )

        val result = applier.apply(textRequest(), sameInstant, items.queryEffective(NOW))

        assertEquals("推断占位不算冲突，真日程直接落库", 1, result.itemIds.size)
        assertEquals(2L, itemCount())
        assertEquals("没有草稿", 0L, draftCount())
        val real = items.get(result.itemIds.single())!!
        assertEquals("真日程保持自己声明的时刻", ScheduleTime.iso(NOW + 180 * DAY), real.due)
        assertFalse("真日程不是推断", real.dueInferred)
    }

    // ==================== 审查加固：update 对其他事件做冲突检测 ====================

    @Test
    fun updateConflictsWithOtherEventItems() {
        // 目标事件 A + 其他事件 B 各有条目；update 到 A 时与 B 的确定时间
        // 重叠 → 进草稿（DESIGN 规则 4 未把冲突检测限定在容器内）。
        val eventA = insertEventRaw("目标容器")
        val eventB = insertEventRaw("其他容器")
        createItem("B 的安排", NOW + 2 * HOUR, eventId = eventB)
        val d = decision(
            action = Action.UPDATE, targetEventId = eventA, confidence = 0.9,
            reason = "撞 B", title = "补充条目",
            dueText = ScheduleTime.iso(NOW + 2 * HOUR)
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals("跨事件重叠不写 item", 1L, itemCount())
        assertNotNull("跨事件重叠进草稿", result.draftId)
        assertEquals(1, drafts.listPending().size)
        assertTrue(drafts.listPending().single().reason.contains("可能冲突"))
        assertEquals(listOf("ai_conflict"), auditActions())
    }

    @Test
    fun updateIgnoringOwnEventItemsConflicts() {
        // 对照组：update 与**目标容器自身**条目时间重合属正常补充，不拦截；
        // 其他事件没有条目时，同样的时刻应正常落库。
        val eventA = insertEventRaw("目标容器")
        createItem("A 自己的安排", NOW + 2 * HOUR, eventId = eventA)
        val d = decision(
            action = Action.UPDATE, targetEventId = eventA, confidence = 0.9,
            reason = "补充同类", title = "补充条目",
            dueText = ScheduleTime.iso(NOW + 2 * HOUR)
        )

        val result = applier.apply(textRequest(), d, items.queryEffective(NOW))

        assertEquals("容器内重合是正常补充", 1, result.itemIds.size)
        assertEquals(2L, itemCount())
        assertEquals(0L, draftCount())
        assertEquals(listOf("ai_update"), auditActions())
    }

    // ==================== 审查加固：空白标题/内容/原词守卫 ====================

    @Test
    fun blankTitleFallsBackToRawContent() {
        val d = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "空白标题", title = "   ",
            dueText = ScheduleTime.iso(NOW + DAY)
        )

        applier.apply(textRequest("拍 X 光片复查"), d, items.queryEffective(NOW))

        val item = items.queryEffective(NOW).single()
        assertEquals("空白标题走原文兜底", "拍 X 光片复查", item.title)
    }

    @Test
    fun blankContentAndDueRawStoredAsNull() {
        val d = decision(
            action = Action.CREATE, confidence = 0.9,
            reason = "空白守卫", title = "守卫测试",
            content = "  ", dueRaw = "   "
        )

        applier.apply(textRequest(), d, items.queryEffective(NOW))

        val item = items.queryEffective(NOW).single()
        assertNull("空白 content 存 null", item.content)
        assertNull("空白 due_raw 存 null（不冒充有原词）", item.dueRaw)
    }

    // ==================== fakes 与辅助 ====================

    /** 固定时钟：全部断言基于 NOW，过去时间判定不依赖真机时间（注入 Clock）。 */
    private class FixedClock(private val epochMs: Long) : Clock {
        override fun now(): Long = epochMs
    }

    private class LlmCall(val system: String, val user: String, val timeoutMs: Long)

    /** 捕获调用的假 LLM，返回固定回包（端到端用）。 */
    private class RecordingLlmClient(private val reply: String) : LlmClient {
        val calls = java.util.Collections.synchronizedList(mutableListOf<LlmCall>())
        override suspend fun complete(system: String, user: String, timeoutMs: Long): String {
            calls += LlmCall(system, user, timeoutMs)
            return reply
        }
    }

    private fun decision(
        action: Action = Action.CREATE,
        targetEventId: Long? = null,
        confidence: Double = 0.9,
        reason: String = "判断依据",
        title: String? = null,
        dueText: String? = null,
        type: ItemType? = null,
        content: String? = null,
        dueRaw: String? = null
    ): Decision = Decision(
        action = action,
        targetEventId = targetEventId,
        confidence = confidence,
        reason = reason,
        title = title,
        dueText = dueText,
        type = type,
        content = content,
        dueRaw = dueRaw
    )

    private fun textRequest(raw: String = "明天下午三点开会"): AnalysisRequest = AnalysisRequest(
        source = InputSource.TEXT, rawContent = raw,
        sourceApp = null, sourceSender = null, documentUri = null
    )

    private fun createItem(
        title: String,
        due: Long,
        type: ItemType = ItemType.MEMO,
        eventId: Long? = null,
        content: String? = null
    ): Long {
        val item = Item(
            id = 0L, eventId = eventId, type = type, title = title,
            due = ScheduleTime.iso(due), dueInferred = false, dueRaw = null,
            nextOccurrence = null, rrule = null, done = false, content = content,
            sourceItems = null, mergedInto = null, deletedAt = null,
            sourceApp = null, sourceSender = null, importance = null,
            aiCreated = false, createdAt = ScheduleTime.iso(NOW), updatedAt = null
        )
        return items.create(item, NOW)
    }

    /** 裸 SQL 建事件：避免 ItemRepository 副作用刷新器干扰归档状态。 */
    private fun insertEventRaw(title: String, status: String = "active"): Long =
        db.insertOrThrow(
            "event", null,
            ContentValues().apply {
                put("title", title)
                put("status", status)
                put("created_at", ScheduleTime.iso(NOW))
            }
        )

    private fun itemCount(): Long =
        db.rawQuery("SELECT COUNT(*) FROM item", null).use { it.moveToFirst(); it.getLong(0) }

    private fun draftCount(): Long =
        db.rawQuery("SELECT COUNT(*) FROM draft", null).use { it.moveToFirst(); it.getLong(0) }

    private fun auditCount(): Long =
        db.rawQuery("SELECT COUNT(*) FROM audit_log", null).use { it.moveToFirst(); it.getLong(0) }

    private fun auditActions(): List<String> = auditRows().map { it.first }

    private fun auditRows(): List<Pair<String, String>> =
        db.rawQuery("SELECT action, reason FROM audit_log ORDER BY id ASC", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1))
            }
        }

    private companion object {
        val NOW: Long = 1_800_000_000_000L
        val HOUR: Long = TimeUnit.HOURS.toMillis(1)
        val DAY: Long = TimeUnit.DAYS.toMillis(1)
    }
}
