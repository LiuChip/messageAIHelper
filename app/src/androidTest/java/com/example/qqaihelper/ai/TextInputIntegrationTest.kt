package com.example.qqaihelper.ai

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.DraftRepository
import com.example.qqaihelper.data.EventRepository
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ProfileRepository
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.ui.AnalysisState
import com.example.qqaihelper.ui.InputViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
