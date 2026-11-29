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
import com.example.qqaihelper.data.InputSource
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ProfileRepository
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 统一分析入口的铁律测试（DESIGN.md:1789-1913、1936-1956；任务 10）。
 *
 * 铁律「所有分析路径都必须附上有效日程」由代码强制：
 * - 三条输入路径（NOTIFICATION / TEXT / DOCUMENT）共用同一个 [AnalysisCoordinator]，
 *   每次调用内部查询 queryEffective(now) + 画像 top30，调用方无法遗漏；
 * - 有效集全量注入，无 top-N、无时间窗、无截断（120 条变体验证）；
 * - 空集也必须显式注入 `[]`；
 * - 日志「Analyze[$source] 注入日程 N 条 + 画像 M 条」可观测。
 *
 * 真实 SQLite（ApplicationProvider + deleteDatabase，同 ScheduleDbHelperTest 模式），
 * LLM 用捕获 system/user 的 fake（内嵌本文件），DecisionParser 解析真实回包。
 */
@RunWith(AndroidJUnit4::class)
class AnalysisCoordinatorTest {

    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var items: ItemRepository
    private lateinit var profiles: ProfileRepository
    private lateinit var drafts: DraftRepository
    private lateinit var fakeLlm: RecordingLlmClient
    private lateinit var coordinator: AnalysisCoordinator

    private val cannedDecisionJson = """{"action":"ignore","confidence":0.9,"reason":"r"}"""
    private val cannedDecision = Decision(
        action = Action.IGNORE,
        targetEventId = null,
        confidence = 0.9,
        reason = "r",
        title = null,
        dueText = null,
        type = null,
        content = null,
        dueRaw = null
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        items = ItemRepository(helper)
        profiles = ProfileRepository(helper)
        drafts = DraftRepository(helper)
        fakeLlm = RecordingLlmClient(cannedDecisionJson)
        coordinator = AnalysisCoordinator(items, profiles, fakeLlm, FixedClock(NOW))
        // 日志（第 2 层保障）落文件，清空避免跨用例串扰
        AppLogger.init(context)
        AppLogger.clearLog()
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    // ==================== 铁律一：全量有效集注入（无筛选） ====================

    @Test
    fun effectiveContextIsInjectedForEverySource() {
        val activeEvent = insertEventRaw("求职")
        val e1 = createItem("改简历", NOW + 10 * MINUTE, type = ItemType.TASK)
        val e2 = createItem(
            "组会", NOW - 30 * DAY, type = ItemType.SCHEDULE,
            nextOccurrence = NOW + 3 * DAY, rrule = "FREQ=WEEKLY;BYDAY=MO"
        )
        val e3 = createItem("投递 10 家", NOW + 2 * DAY, type = ItemType.TASK, eventId = activeEvent)
        val e4 = createItem("体检", NOW + 7 * DAY)
        val e5 = createItem("取护照", NOW + 30 * DAY)
        val e6 = createItem("交材料", NOW + 90 * DAY, type = ItemType.TASK)
        val e7 = createItem("远期答辩", NOW + 180 * DAY, type = ItemType.SCHEDULE)
        val e8 = createItem("买礼物", NOW + 60 * DAY)
        // 噪声行：五种失效方式都不许进入有效集（ItemRepositoryTest 已测查询本身）
        createItem("过期任务", NOW - DAY, type = ItemType.TASK)
        createItem("已完成 memo", NOW + DAY, done = true)
        createItem("已删 memo", NOW + DAY, deletedAt = NOW)
        createItem("已合并 memo", NOW + DAY, mergedInto = e8)
        val archivedEvent = insertEventRaw("旧事件", status = "archived")
        insertItemUnderEventRaw(archivedEvent, "归档事件里的日程", NOW + DAY)

        val result = runBlocking {
            coordinator.analyze(
                request(
                    source = InputSource.NOTIFICATION,
                    rawContent = "明天下午3点开会",
                    sourceApp = "com.tencent.mm",
                    sourceSender = "张三"
                )
            )
        }

        assertEquals(1, fakeLlm.calls.size)
        val call = fakeLlm.calls.single()

        // 系统提示词：先读【当前有效日程】再读【本次输入】，三决策 + 9 键输出契约，无 link
        assertTrue("system 需含【当前有效日程】", call.system.contains("【当前有效日程】"))
        assertTrue("system 需含【本次输入】", call.system.contains("【本次输入】"))
        assertTrue(call.system.contains("create"))
        assertTrue(call.system.contains("update"))
        assertTrue(call.system.contains("ignore"))
        assertFalse("早期 link 决策已废弃", call.system.contains("link"))
        assertTrue(call.system.contains("target_event_id"))
        assertTrue(call.system.contains("due_text"))
        assertTrue(call.system.contains("due_raw"))
        assertEquals(30_000L, call.timeoutMs)

        // 用户提示词：原文与来源注入
        assertTrue(call.user.contains("明天下午3点开会"))
        assertTrue(call.user.contains("com.tencent.mm"))
        assertTrue(call.user.contains("张三"))

        // 有效集全量（8 条）且恰好 8 条：无 top-N、无截断、噪声不混入
        val array = effectiveArray(call.user)
        assertEquals(8, array.length())
        val injectedIds = (0 until array.length()).map { array.getJSONObject(it).getLong("id") }
        assertEquals(listOf(e1, e2, e3, e4, e5, e6, e7, e8).sorted(), injectedIds.sorted())
        assertEquals(8, injectedIds.toSet().size) // 无重复
        // 远期（180 天后）不被时间窗裁掉
        assertTrue(injectedIds.contains(e7))

        // 条目 JSON 的最小字段集
        val first = array.getJSONObject(0)
        val keys = mutableSetOf<String>()
        first.keys().forEach { keys.add(it) }
        assertEquals(
            setOf("id", "type", "title", "due", "next_occurrence", "rrule", "event_id"),
            keys
        )
        val byId = (0 until array.length())
            .map { array.getJSONObject(it) }
            .associateBy { it.getLong("id") }
        assertEquals("FREQ=WEEKLY;BYDAY=MO", byId.getValue(e2).getString("rrule"))
        assertEquals(activeEvent, byId.getValue(e3).getLong("event_id"))

        // 第 2 层保障：注入量日志
        assertTrue(
            "日志需含注入量行",
            logText().contains("Analyze[NOTIFICATION] 注入日程 8 条 + 画像 0 条")
        )

        // 协调器本任务保持纯净：只解析决策，不落库不建草稿
        assertEquals(AnalysisResult(cannedDecision, emptyList(), null), result)
    }

    @Test
    fun oneHundredTwentyEffectiveItemsAllAppearInPrompt() {
        val inserted = (1..120).map { i ->
            createItem("事项%03d".format(i), NOW + i * DAY)
        }

        runBlocking {
            coordinator.analyze(request(source = InputSource.DOCUMENT, rawContent = "一整份文档"))
        }

        val array = effectiveArray(fakeLlm.calls.single().user)
        assertEquals(120, array.length())
        val injected = (0 until array.length()).map { array.getJSONObject(it).getLong("id") }
        // 精确全集：无 top-N、无截断、无混入
        assertEquals(inserted.sorted(), injected.sorted())
        assertTrue(logText().contains("注入日程 120 条"))
    }

    @Test
    fun emptyDatabaseInjectsEmptyJsonArray() {
        val result = runBlocking {
            coordinator.analyze(request(source = InputSource.TEXT, rawContent = "闲聊"))
        }

        val user = fakeLlm.calls.single().user
        // 空集也必须显式注入 []，而不是缺段
        assertEquals(0, effectiveArray(user).length())
        assertTrue(logText().contains("Analyze[TEXT] 注入日程 0 条 + 画像 0 条"))
        assertEquals(AnalysisResult(cannedDecision, emptyList(), null), result)
    }

    // ==================== 铁律二：三条输入路径走同一个入口 ====================

    @Test
    fun allThreeSourcesUseSameCoordinator() {
        createItem("晨会", NOW + DAY)
        createItem("复盘", NOW + 2 * DAY)
        insertProfile("fact-a", createdAt = NOW)

        val sources = listOf(InputSource.NOTIFICATION, InputSource.TEXT, InputSource.DOCUMENT)
        sources.forEachIndexed { index, source ->
            if (index > 0) createItem("追加%02d".format(index), NOW + 3 * DAY)
            val rawContent = "来自${source.name}的消息"
            val analysisRequest = when (source) {
                InputSource.NOTIFICATION ->
                    request(source, rawContent, sourceApp = "com.tencent.mm", sourceSender = "张三")
                InputSource.TEXT ->
                    request(source, rawContent)
                InputSource.DOCUMENT ->
                    request(source, rawContent, documentUri = "content://doc.pdf")
            }
            val result = runBlocking { coordinator.analyze(analysisRequest) }
            // 三个来源都得到同等的解析结果（本任务不落库）
            assertEquals(AnalysisResult(cannedDecision, emptyList(), null), result)
        }

        // 每次调用恰好一次 LLM 请求，且各自重新查询有效集（计数递增证明无缓存）
        assertEquals(3, fakeLlm.calls.size)
        val counts = fakeLlm.calls.map { effectiveArray(it.user).length() }
        assertEquals(listOf(2, 3, 4), counts)

        // 每个来源的提示词都带自己的正文；通知来源带 app/发送者
        fakeLlm.calls.forEachIndexed { index, call ->
            assertTrue(call.user.contains("来自${sources[index].name}的消息"))
            val expectedLogLine =
                "Analyze[${sources[index]}] 注入日程 ${counts[index]} 条 + 画像 1 条"
            assertTrue("日志需含 $expectedLogLine", logText().contains(expectedLogLine))
        }
        assertTrue(fakeLlm.calls[0].user.contains("com.tencent.mm"))
    }

    // ==================== 画像：仅有效 top30、最近优先 ====================

    @Test
    fun profileTop30Only() {
        // 35 条 active，created_at 由旧到新阶梯排列 → top30 = fact-35..fact-06（新的在前）
        for (i in 1..35) {
            insertProfile("fact-%02d".format(i), createdAt = NOW - (36 - i) * MINUTE)
        }
        // 最新创建但已过期 / 已停用 → 必须被过滤（若不过滤它们会排在最前）
        insertProfile("fact-expired", createdAt = NOW, expiresAt = NOW - MINUTE)
        val inactiveId = insertProfile("fact-inactive", createdAt = NOW)
        db.update(
            "profile", ContentValues().apply { put("status", "inactive") },
            "id = ?", arrayOf(inactiveId.toString())
        )

        runBlocking {
            coordinator.analyze(request(source = InputSource.TEXT, rawContent = "随手记"))
        }

        val array = profileArray(fakeLlm.calls.single().user)
        assertEquals(30, array.length())
        val facts = (0 until array.length()).map { array.getJSONObject(it).getString("fact") }
        // 最近优先（created_at 倒序），且恰好截到 30 条
        assertEquals((35 downTo 6).map { "fact-%02d".format(it) }, facts)
        assertFalse(facts.contains("fact-expired"))
        assertFalse(facts.contains("fact-inactive"))
        assertTrue(logText().contains("注入日程 0 条 + 画像 30 条"))
    }

    @Test
    fun markUsedPromotesFactToFrontOfTopN() {
        // 排序契约的另一支：COALESCE(last_used, created_at) —— 最近使用过的
        // 事实必须越过只按 created_at 排序的更晚事实，跳到队首。
        for (i in 1..3) {
            insertProfile("fact-%02d".format(i), createdAt = NOW - (4 - i) * MINUTE)
        }
        // fact-01 最旧，但把它标记为「刚使用」→ 应排第一。
        profiles.markUsed(1, NOW)

        runBlocking {
            coordinator.analyze(request(source = InputSource.TEXT, rawContent = "随手记"))
        }

        val array = profileArray(fakeLlm.calls.single().user)
        assertEquals(3, array.length())
        val facts = (0 until array.length()).map { array.getJSONObject(it).getString("fact") }
        assertEquals(listOf("fact-01", "fact-03", "fact-02"), facts)
    }

    // ==================== DraftRepository 最小 CRUD（供任务 11 使用） ====================

    @Test
    fun insertDraftAndQueryBack() {
        val proposedJson = """{"action":"create","confidence":0.5,"reason":"低置信度"}"""
        val id = drafts.insertDraft(
            source = "TEXT",
            rawContent = "明天交材料",
            proposedJson = proposedJson,
            reason = "低置信度",
            now = NOW
        )
        assertTrue(id > 0)

        val pending = drafts.listPending()
        assertEquals(1, pending.size)
        val entry = pending.single()
        assertEquals(id, entry.id)
        assertEquals("TEXT", entry.source)
        assertEquals("明天交材料", entry.rawContent)
        assertEquals(proposedJson, entry.proposedJson)
        assertEquals("低置信度", entry.reason)
        assertEquals("pending", entry.status)
        assertEquals(ScheduleTime.iso(NOW), entry.createdAt)

        drafts.updateStatus(id, "approved")
        assertTrue(drafts.listPending().isEmpty())
        assertEquals(
            "approved",
            db.rawQuery("SELECT status FROM draft WHERE id = ?", arrayOf(id.toString()))
                .use { it.moveToFirst(); it.getString(0) }
        )

        drafts.delete(id)
        assertEquals(
            0L,
            db.rawQuery("SELECT COUNT(*) FROM draft WHERE id = ?", arrayOf(id.toString()))
                .use { it.moveToFirst(); it.getLong(0) }
        )
    }

    // ==================== fakes 与辅助 ====================

    /** 固定时钟：所有断言基于 NOW，不依赖真机时间。 */
    private class FixedClock(private val epochMs: Long) : Clock {
        override fun now(): Long = epochMs
    }

    private class LlmCall(val system: String, val user: String, val timeoutMs: Long)

    /** 捕获 system/user/timeout 的假 LLM，返回可解析的合法决策 JSON。 */
    private class RecordingLlmClient(private val reply: String) : LlmClient {
        // 同步容器：当前测试全为 runBlocking 串行，但未来并发调用者测试不会静默丢记录。
        val calls = java.util.Collections.synchronizedList(mutableListOf<LlmCall>())
        override suspend fun complete(system: String, user: String, timeoutMs: Long): String {
            calls += LlmCall(system, user, timeoutMs)
            return reply
        }
    }

    private fun request(
        source: InputSource,
        rawContent: String,
        sourceApp: String? = null,
        sourceSender: String? = null,
        documentUri: String? = null
    ): AnalysisRequest = AnalysisRequest(
        source = source,
        rawContent = rawContent,
        sourceApp = sourceApp,
        sourceSender = sourceSender,
        documentUri = documentUri
    )

    private fun createItem(
        title: String,
        due: Long,
        type: ItemType = ItemType.MEMO,
        eventId: Long? = null,
        nextOccurrence: Long? = null,
        rrule: String? = null,
        done: Boolean = false,
        deletedAt: Long? = null,
        mergedInto: Long? = null
    ): Long {
        val item = Item(
            id = 0L,
            eventId = eventId,
            type = type,
            title = title,
            due = ScheduleTime.iso(due),
            dueInferred = false,
            dueRaw = null,
            nextOccurrence = nextOccurrence?.let { ScheduleTime.iso(it) },
            rrule = rrule,
            done = done,
            content = null,
            sourceItems = null,
            mergedInto = mergedInto,
            deletedAt = deletedAt?.let { ScheduleTime.iso(it) },
            sourceApp = null,
            sourceSender = null,
            importance = null,
            aiCreated = false,
            createdAt = ScheduleTime.iso(NOW),
            updatedAt = null
        )
        return items.create(item, NOW)
    }

    private fun insertEventRaw(title: String, status: String = "active"): Long =
        db.insertOrThrow(
            "event", null,
            ContentValues().apply {
                put("title", title)
                put("status", status)
                put("created_at", ScheduleTime.iso(NOW))
            }
        )

    /** 归档事件下的条目走裸 SQL：ItemRepository.create 的刷新器会把有生效子项的事件改回 active。 */
    private fun insertItemUnderEventRaw(eventId: Long, title: String, due: Long): Long =
        db.insertOrThrow(
            "item", null,
            ContentValues().apply {
                put("event_id", eventId)
                put("type", "schedule")
                put("title", title)
                put("due", ScheduleTime.iso(due))
                put("created_at", ScheduleTime.iso(NOW))
            }
        )

    private fun insertProfile(
        fact: String,
        createdAt: Long,
        expiresAt: Long? = null
    ): Long = profiles.insert(
        fact = fact,
        confidence = 0.9,
        source = "test",
        expiresAt = expiresAt,
        now = createdAt
    )

    /** 用户提示词里有效集段落的 JSON 数组：标记行（【当前有效日程】…）的下一行。 */
    private fun effectiveArray(prompt: String): JSONArray =
        JSONArray(lineAfterMarker(prompt, "【当前有效日程】"))

    /** 用户提示词里画像段落的 JSON 数组：标记行（【用户画像】…）的下一行。 */
    private fun profileArray(prompt: String): JSONArray =
        JSONArray(lineAfterMarker(prompt, "【用户画像】"))

    private fun lineAfterMarker(prompt: String, marker: String): String {
        val lines = prompt.lines()
        val index = lines.indexOfFirst { it.startsWith(marker) }
        assertTrue("用户提示词必须包含 $marker 段落", index >= 0)
        return lines[index + 1]
    }

    private fun logText(): String = AppLogger.getLogFile().readText()

    private companion object {
        val NOW: Long = 1_800_000_000_000L
        val MINUTE: Long = TimeUnit.MINUTES.toMillis(1)
        val DAY: Long = TimeUnit.DAYS.toMillis(1)
    }
}
