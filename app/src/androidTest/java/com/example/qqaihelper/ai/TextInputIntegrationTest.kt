package com.example.qqaihelper.ai

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.reminder.ReminderScheduler
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.example.qqaihelper.data.Action
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.AiUndoRepository
import com.example.qqaihelper.ui.ScheduleFragment
import com.example.qqaihelper.ui.ScheduleViewModel
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.Decision
import com.example.qqaihelper.data.DraftRepository
import com.example.qqaihelper.data.EventRepository
import com.example.qqaihelper.data.InputSource
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ProfileRepository
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import com.example.qqaihelper.ui.AnalysisState
import com.example.qqaihelper.ui.InputViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextInputIntegrationTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private lateinit var items: ItemRepository
    private lateinit var events: EventRepository
    private lateinit var drafts: DraftRepository
    private lateinit var profiles: ProfileRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HomeActivity.resetGraphForTests()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        items = ItemRepository(helper)
        events = EventRepository(helper)
        drafts = DraftRepository(helper)
        profiles = ProfileRepository(helper)
    }

    @After
    fun tearDown() {
        HomeActivity.resetGraphForTests()
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun confidentTextDecisionCreatesItemThroughViewModel() {
        val viewModel = viewModelFor(
            """{"action":"create","confidence":0.9,"reason":"明确日程","title":"明天开会","due_text":"2027-05-01T14:00:00.000Z","type":"schedule"}"""
        )

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewModel.analyzeText("明天下午两点开会")
        }
        val state = awaitState(viewModel)

        assertTrue("终态=$state", state is AnalysisState.Success)
        assertEquals(1, (state as AnalysisState.Success).itemIds.size)
        assertEquals(1L, countRows("item"))
        val item = items.get(state.itemIds.single())!!
        assertEquals("明天开会", item.title)
        assertEquals("2027-05-01T14:00:00.000Z", item.due)
        assertTrue(item.aiCreated)
    }

    @Test
    fun ignoreDecisionCreatesAuditOnly() {
        val viewModel = viewModelFor("""{"action":"ignore","confidence":0.9,"reason":"广告"}""")

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewModel.analyzeText("特价广告")
        }
        val state = awaitState(viewModel)

        assertTrue("ignore 是可观察终态（今日忽略可见的数据入口）", state is AnalysisState.Ignored)
        assertEquals(0L, countRows("item"))
        assertEquals(0L, countRows("draft"))
        assertEquals(1L, countRows("audit_log"))
    }

    @Test
    fun lowConfidenceDecisionCreatesDraftOnly() {
        val viewModel = viewModelFor("""{"action":"create","confidence":0.3,"reason":"低置信度","title":"可能的事"}""")

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewModel.analyzeText("可能有事")
        }
        val state = awaitState(viewModel)

        assertTrue("终态=$state", state is AnalysisState.Draft)
        assertEquals(0L, countRows("item"))
        assertEquals(1L, countRows("draft"))
        val draft = drafts.listPending().single()
        assertEquals("可能有事", draft.rawContent)
        assertTrue(draft.proposedJson.contains("可能的事"))
        assertTrue(draft.reason.contains("置信度 0.3"))
    }

    @Test
    fun inexactAlarmWarningIsPersistentInApp() {
        val preferences = context.getSharedPreferences("reminder_fallback", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        try {
            com.example.qqaihelper.reminder.ReminderFallbackStore(context).markInexact()
            ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    val warning = activity.findViewById<android.widget.TextView>(R.id.reminderFallbackWarning)
                    assertEquals(android.view.View.VISIBLE, warning.visibility)
                    assertEquals(activity.getString(R.string.reminder_inexact_persistent), warning.text.toString())
                }
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test
    fun emptyTextDisablesAnalyzeButton() {
        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottomNav)
                    .selectedItemId = R.id.input
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val input = activity.findViewById<TextInputEditText>(R.id.inputEditText)
                val button = activity.findViewById<MaterialButton>(R.id.analyzeButton)
                assertEquals(false, button.isEnabled)
                input.setText("待分析")
                assertEquals(true, button.isEnabled)
                input.setText("   ")
                assertEquals(false, button.isEnabled)
            }
        }
    }

    @Test
    fun realCompletionCheckboxCancelsAlarmAndReminderRecord() {
        val graph = HomeActivity.graphFor(context)
        val request = AnalysisRequest(InputSource.TEXT, "完成测试", null, null, null)
        val decision = Decision(
            Action.CREATE, null, 0.99, "真实 checkbox", "完成后取消闹钟",
            ScheduleTime.iso(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(3)),
            ItemType.TASK, null, null
        )
        val itemId = graph.decisionApplier.apply(
            request, decision, graph.items.queryEffective(graph.clock.now())
        ).itemIds.single()
        assertNotNull(pendingAlarm(itemId))
        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.scheduleList)
                assertEquals("真实生产条目应先显示在日程页", 1, list.adapter?.itemCount)
                val eventHolder = list.findViewHolderForAdapterPosition(0)!!
                val eventItems = eventHolder.itemView.findViewById<RecyclerView>(R.id.eventItems)
                val itemHolder = eventItems.findViewHolderForAdapterPosition(0)!!
                // CheckBox.performClick() 不切换 checked；必须真实改变状态才触发监听器。
                itemHolder.itemView.findViewById<android.widget.CheckBox>(R.id.scheduleItemDone).isChecked = true
            }
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                if (graph.items.get(itemId)?.done == true && pendingAlarm(itemId) == null) break
                Thread.sleep(50)
            }
            assertTrue(graph.items.get(itemId)!!.done)
            assertNull("完成真实 checkbox 必须取消 PendingIntent", pendingAlarm(itemId))
            graph.helper.readableDatabase.rawQuery("SELECT 1 FROM reminder WHERE item_id = ?", arrayOf(itemId.toString())).use {
                assertTrue("完成真实 checkbox 必须删除 reminder 记录", !it.moveToFirst())
            }
        }
    }

    @Test
    fun productionCreateSchedulesRealAlarmAndScheduleButtonUndoesIt() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}"
            ).close()
            val permissionDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < permissionDeadline &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Thread.sleep(20)
            }
            check(
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            ) { "测试环境未授予 POST_NOTIFICATIONS，无法验证提醒发布前置条件" }
        }
        val graph = HomeActivity.graphFor(context)
        val request = AnalysisRequest(InputSource.TEXT, "下周提交材料", null, null, null)
        val decision = Decision(
            Action.CREATE, null, 0.95, "真实生产组合根", "提交材料",
            ScheduleTime.iso(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(7)),
            ItemType.TASK, null, null
        )
        val itemId = graph.decisionApplier.apply(
            request, decision, graph.items.queryEffective(graph.clock.now())
        ).itemIds.single()

        assertNotNull("AppGraph 的真实 ReminderScheduler 应注册 Alarm", pendingAlarm(itemId))

        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                activity.supportFragmentManager.fragments.filterIsInstance<ScheduleFragment>().single()
                assertEquals(1, activity.findViewById<RecyclerView>(R.id.scheduleList).adapter?.itemCount)
                // 触发当前页面真实按钮绑定的监听器，而不是直接调用撤销仓库。
                // 该模拟器的 Espresso 坐标注入不会调用此 MaterialButton 的 OnClickListener。
                assertTrue(
                    "页面撤销按钮必须成功分发点击",
                    activity.findViewById<MaterialButton>(R.id.scheduleUndoAi).performClick()
                )
            }
            awaitScheduleUndo(itemId)
        }

        assertNull("Schedule 按钮撤销必须取消本批闹钟", pendingAlarm(itemId))
        assertNotNull("Schedule 按钮撤销必须软删 item", graph.items.get(itemId)?.deletedAt)
        assertTrue("撤销后列表数据源不应再返回该 item", graph.items.queryEffective(graph.clock.now()).none { it.id == itemId })
    }

    private fun awaitScheduleUndo(itemId: Long) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val refreshed = graphContainsNoItem(itemId)
            if (refreshed) {
                onView(withId(R.id.scheduleEmpty)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
                return
            }
            Thread.sleep(20)
        }
        throw AssertionError(
            "撤销后 Schedule 列表未在 10 秒内移除 item $itemId，" +
                "deletedAt=${HomeActivity.graphFor(context).items.get(itemId)?.deletedAt}，" +
                "alarm=${pendingAlarm(itemId) != null}"
        )
    }

    private fun graphContainsNoItem(itemId: Long): Boolean {
        var rendered = false
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val activity = instrumentation.runCatching {
                androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<HomeActivity>().singleOrNull()
            }.getOrNull()
            val list = activity?.findViewById<RecyclerView>(R.id.scheduleList)
            rendered = list?.adapter?.let { adapter ->
                adapter.itemCount == 0 && activity.findViewById<android.view.View>(R.id.scheduleEmpty).visibility == android.view.View.VISIBLE
            } == true
        }
        return rendered && HomeActivity.graphFor(context).items.get(itemId)?.deletedAt != null
    }

    private fun pendingAlarm(itemId: Long): PendingIntent? = PendingIntent.getBroadcast(
        context,
        itemId.hashCode(),
        Intent(ReminderScheduler.ACTION_REMINDER)
            .setPackage(context.packageName)
            .setClass(context, com.example.qqaihelper.reminder.ReminderReceiver::class.java)
            .setData(android.net.Uri.parse("qqaihelper://reminder/$itemId"))
            .putExtra(ReminderScheduler.EXTRA_ITEM_ID, itemId),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )

    private fun viewModelFor(reply: String): InputViewModel {
        val clock = FixedClock(NOW)
        val coordinator = AnalysisCoordinator(items, profiles, FakeLlmClient(reply), clock)
        val applier = DecisionApplier(items, events, drafts, helper, clock)
        return InputViewModel(coordinator, applier) { items.queryEffective(NOW) }
    }

    private fun awaitState(viewModel: InputViewModel): AnalysisState {
        val latch = CountDownLatch(1)
        var terminal: AnalysisState? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewModel.state.observeForever { state ->
                if (state !is AnalysisState.Idle && state !is AnalysisState.Loading) {
                    terminal = state
                    latch.countDown()
                }
            }
        }
        assertTrue("分析结果未及时发布", latch.await(10, TimeUnit.SECONDS))
        return terminal!!
    }

    private fun countRows(table: String): Long =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
            it.moveToFirst()
            it.getLong(0)
        }

    private class FixedClock(private val epochMs: Long) : Clock {
        override fun now(): Long = epochMs
    }

    private class FakeLlmClient(private val reply: String) : LlmClient {
        override suspend fun complete(system: String, user: String, timeoutMs: Long): String = reply
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
