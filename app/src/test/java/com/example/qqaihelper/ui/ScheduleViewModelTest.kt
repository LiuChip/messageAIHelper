package com.example.qqaihelper.ui

import android.content.ContentValues
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.qqaihelper.data.AiUndoRepository
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.Event
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import kotlinx.coroutines.Job

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleViewModelTest {

    private lateinit var context: Context
    private lateinit var graph: AppGraph
    private lateinit var viewModel: ScheduleViewModel

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        graph = AppGraph(context, FixedClock(NOW))
        viewModel = ScheduleViewModel(graph)
    }

    @After
    fun tearDown() {
        graph.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun groupsEffectiveItemsUnderTwoEventsAndUncategorizedContainer() {
        val firstEvent = graph.events.create(event("Trip"), NOW)
        val secondEvent = graph.events.create(event("Work"), NOW)
        val firstItem = graph.items.create(item("Train", firstEvent), NOW)
        val secondItem = graph.items.create(item("Report", secondEvent), NOW)
        val looseItem = graph.items.create(item("Remember milk", null), NOW)

        viewModel.loadSchedule()
        val state = awaitState()

        assertEquals(3, state.events.size)
        assertEquals(listOf(firstEvent, secondEvent), state.events.take(2).map { it.event?.id })
        assertEquals(listOf(firstItem), state.events[0].items.map { it.id })
        assertEquals(listOf(secondItem), state.events[1].items.map { it.id })
        assertNull(state.events[2].event)
        assertEquals(listOf(looseItem), state.events[2].items.map { it.id })
    }

    @Test
    fun eventSummariesExposeScheduleTaskAndCompletedTaskCounts() {
        val eventId = graph.events.create(event("Release"), NOW)
        graph.items.create(item("Demo", eventId), NOW)
        graph.items.create(item("Checklist", eventId).copy(type = ItemType.TASK), NOW)
        graph.items.create(
            item("Completed", eventId).copy(type = ItemType.TASK, done = true), NOW
        )
        graph.items.create(item("Note", eventId).copy(type = ItemType.MEMO), NOW)

        viewModel.loadSchedule()
        val group = awaitState().events.single()

        assertEquals(1, group.scheduleCount)
        assertEquals(2, group.taskCount)
        assertEquals(1, group.taskDoneCount)
        assertEquals(listOf("Demo", "Checklist", "Note"), group.items.map { it.title })
    }

    @Test
    fun countsOnlyTodayCreateIgnoreAndUpdateAudits() {
        graph.helper.writableDatabase.apply {
            insertAudit(this, "ai_create", NOW)
            insertAudit(this, "ai_create", NOW + 1)
            insertAudit(this, "ai_ignore", NOW + 2)
            insertAudit(this, "ai_update", NOW + 3)
            insertAudit(this, "ai_undo", NOW + 4)
            insertAudit(this, "ai_create", NOW - TimeUnit.DAYS.toMillis(1))
        }

        viewModel.loadSchedule()
        val audit = awaitState().todayAudit

        assertEquals(2, audit.createdCount)
        assertEquals(1, audit.ignoredCount)
        assertEquals(1, audit.updatedCount)
    }

    @Test
    fun emptyDatabasePublishesEmptyState() {
        viewModel.loadSchedule()
        val state = awaitState()

        assertEquals(emptyList<EventGroup>(), state.events)
        assertEquals(true, state.isEmpty)
        assertEquals(TodayAudit(), state.todayAudit)
    }

    @Test
    fun uncategorizedItemsHaveOneNullEventGroup() {
        val eventId = graph.events.create(event("Project"), NOW)
        graph.items.create(item("Attached", eventId), NOW)
        val first = graph.items.create(item("Loose one", null), NOW)
        val second = graph.items.create(item("Loose two", null), NOW)

        viewModel.loadSchedule()
        val state = awaitState()

        assertEquals(2, state.events.size)
        val uncategorized = state.events.last()
        assertNull(uncategorized.event)
        assertEquals(listOf(first, second), uncategorized.items.map { it.id })
        assertEquals(2, uncategorized.scheduleCount)
        assertEquals(0, uncategorized.taskCount)
        assertEquals(0, uncategorized.taskDoneCount)
    }

    private fun insertAudit(db: android.database.sqlite.SQLiteDatabase, action: String, at: Long) {
        db.insertOrThrow(
            "audit_log",
            null,
            ContentValues().apply {
                put("action", action)
                put("created_at", ScheduleTime.iso(at))
            }
        )
    }

    @Test
    fun searchQueryReturnsFlatMatches() {
        val eventId = graph.events.create(event("Trip"), NOW)
        graph.items.create(item("Train ticket", eventId), NOW)
        graph.items.create(item("Hotel", eventId), NOW)
        graph.items.create(item("Grocery", null), NOW)

        viewModel.search("hotel")
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)

        val state = awaitState()
        assertEquals("hotel", state.searchQuery)
        assertEquals(listOf("Hotel"), state.searchResults?.map { it.title })
        assertEquals(false, state.isEmpty)
    }

    @Test
    fun searchFindsHistoricalItemsBySourceAndTreatsWildcardsLiterally() {
        val match = graph.items.create(item("旧备忘", null).copy(
            due = ScheduleTime.iso(NOW - 1), sourceSender = "项目组_甲%"
        ), NOW)
        graph.items.create(item("其他记录", null).copy(sourceSender = "项目组X甲Y"), NOW)
        val deleted = graph.items.create(item("已删", null).copy(sourceApp = "项目组_甲%"), NOW)
        graph.items.softDelete(deleted, NOW)

        viewModel.search("项目组_甲%")
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)

        assertEquals(listOf(match), awaitState().searchResults?.map { it.id })
    }

    @Test
    fun searchUsesUnicodeCasefoldAndTreatsSearchTextAsLiteralAcrossAllFields() {
        val title = graph.items.create(item("Straße \\_%' title", null), NOW)
        val content = graph.items.create(item("Other", null).copy(content = "STRASSE \\_%' content"), NOW)
        val app = graph.items.create(item("Other app", null).copy(sourceApp = "STRASSE \\_%' app"), NOW)
        val sender = graph.items.create(item("Other sender", null).copy(sourceSender = "STRASSE \\_%' sender"), NOW)
        graph.items.create(item("Strasse XY' distractor", null), NOW)

        viewModel.search("STRASSE \\_%'")
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)

        assertEquals(listOf(title, content, app, sender), awaitState().searchResults?.map { it.id })
    }

    @Test
    fun dateFilterUsesInclusiveStartAndExclusiveEnd() {
        val end = FUTURE + TimeUnit.DAYS.toMillis(1)
        graph.items.create(item("Before", null).copy(due = ScheduleTime.iso(FUTURE - 1)), NOW)
        graph.items.create(item("End", null).copy(due = ScheduleTime.iso(end)), NOW)
        graph.items.create(item("Last instant", null).copy(due = ScheduleTime.iso(end - 1)), NOW)
        graph.items.create(item("Start", null), NOW)

        viewModel.filterDates(FUTURE, end)
        val results = awaitState()
        assertEquals(true, results.hasDateFilter)
        assertEquals(listOf("Start", "Last instant"), results.searchResults?.map { it.title })

        viewModel.filterDates(null, null)
        awaitCondition { viewModel.uiState.value?.let { it.loaded && it.searchResults == null } == true }
    }

    @Test
    fun latestSearchReplacesPendingQuery() {
        graph.items.create(item("First", null), NOW)
        graph.items.create(item("Second", null), NOW)

        viewModel.search("first")
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        viewModel.search("second")
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(false, viewModel.uiState.value?.loaded)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)

        assertEquals(listOf("Second"), awaitState().searchResults?.map { it.title })
    }

    @Test
    fun newerSearchCancelsInFlightReadWithoutOverwritingNewResults() {
        graph.items.create(item("first result", null), NOW)
        val second = graph.items.create(item("second result", null), NOW)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        graph.close()
        graph = AppGraph(context, object : Clock {
            override fun now(): Long {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return NOW
            }
        })
        viewModel = ScheduleViewModel(graph)
        try {
            viewModel.search("first")
            shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
            assertTrue("first read never started", entered.await(2, TimeUnit.SECONDS))
            val firstRead = viewModel.viewModelScope.coroutineContext[Job]!!.children.single()

            viewModel.search("second")
            shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
            assertEquals(listOf(second), awaitState().searchResults?.map { it.id })
            release.countDown()
            awaitCondition { firstRead.isCompleted }
            assertTrue("first read was not cancelled", firstRead.isCancelled)
            assertEquals(listOf(second), viewModel.uiState.value?.searchResults?.map { it.id })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun explicitReloadPreservesTextAndDatesAndRefreshesMatchesFromStorage() {
        graph.items.create(item("matching outside date range", null).copy(due = ScheduleTime.iso(FUTURE - 1)), NOW)
        graph.items.create(item("unrelated inside date range", null), NOW)
        viewModel.search("matching")
        viewModel.filterDates(FUTURE, FUTURE + TimeUnit.DAYS.toMillis(1))
        assertEquals(emptyList<Item>(), awaitState().searchResults)

        val added = graph.items.create(item("matching inside date range", null), NOW)
        viewModel.loadSchedule()
        awaitCondition { viewModel.uiState.value?.searchResults?.isNotEmpty() == true }
        assertEquals("matching", viewModel.uiState.value?.searchQuery)
        assertEquals(true, viewModel.uiState.value?.hasDateFilter)
        assertEquals(listOf(added), viewModel.uiState.value?.searchResults?.map { it.id })
    }

    @Test
    fun setDonePersistsCompletionOffTheUiDataPath() {
        val id = graph.items.create(item("Finish", null).copy(type = ItemType.TASK), NOW)

        viewModel.setDone(id, true)

        awaitCondition { graph.items.get(id)?.done == true }
    }

    private fun awaitState(): ScheduleUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var state = viewModel.uiState.value
        while ((state == null || !state.loaded) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
            state = viewModel.uiState.value
        }
        return requireNotNull(state) { "Schedule state was not published" }.also {
            assertEquals("Schedule load did not finish", true, it.loaded)
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Condition was not met before timeout", true, condition())
    }

    @Test
    fun undoLatestAiBatchDeletesCreatedItemAndPublishesEvent() {
        val applier = com.example.qqaihelper.ai.DecisionApplier(
            graph.items, graph.events, com.example.qqaihelper.data.DraftRepository(graph.helper), graph.helper, FixedClock(NOW)
        )
        val itemId = applier.apply(
            com.example.qqaihelper.data.AnalysisRequest(
                com.example.qqaihelper.data.InputSource.TEXT, "测试", null, null, null
            ),
            com.example.qqaihelper.data.Decision(
                com.example.qqaihelper.data.Action.CREATE, null, 0.95, "测试", "撤销",
                ScheduleTime.iso(FUTURE), ItemType.TASK, null, null
            ),
            emptyList()
        ).itemIds.single()
        val repository = AiUndoRepository(context, graph.helper, FixedClock(NOW))
        val model = ScheduleViewModel(graph, repository)
        var event: UndoEvent? = null
        model.undoEvent.observeForever { event = it }

        model.undoLatestAiBatch()

        awaitCondition { event?.undoneCount == 1 }
        assertEquals(1, event?.undoneCount)
        assertNotNull(graph.items.get(itemId)?.deletedAt)
        model.consumeUndoEvent()
        awaitCondition { model.undoEvent.value == null }
        assertNull(model.undoEvent.value)
    }

    private fun event(title: String) = Event(
        id = 0L,
        title = title,
        category = null,
        status = "active",
        startAt = null,
        endAt = null,
        mergedFrom = null,
        createdAt = ScheduleTime.iso(NOW),
        updatedAt = null
    )

    private fun item(title: String, eventId: Long?) = Item(
        id = 0L,
        eventId = eventId,
        type = ItemType.SCHEDULE,
        title = title,
        due = ScheduleTime.iso(FUTURE),
        dueInferred = false,
        dueRaw = null,
        nextOccurrence = null,
        rrule = null,
        done = false,
        content = null,
        sourceItems = null,
        mergedInto = null,
        deletedAt = null,
        sourceApp = null,
        sourceSender = null,
        importance = null,
        aiCreated = false,
        createdAt = ScheduleTime.iso(NOW),
        updatedAt = null
    )

    private class FixedClock(private val time: Long) : Clock {
        override fun now(): Long = time
    }

    private companion object {
        val NOW: Long = Instant.parse("2026-11-29T04:00:00Z").toEpochMilli()
        val FUTURE: Long = NOW + TimeUnit.DAYS.toMillis(1)
    }
}
