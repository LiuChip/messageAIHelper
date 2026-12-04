package com.example.qqaihelper.ui

import android.app.Activity
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.data.Event
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.ScheduleTime
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EventEditActivityTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HomeActivity.resetGraphForTests()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @After
    fun tearDown() {
        HomeActivity.resetGraphForTests()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun newEventPreservesUnsavedTitleAcrossRecreationAndReportsSave() {
        val controller = Robolectric.buildActivity(EventEditActivity::class.java, EventEditActivity.newIntent(context)).setup()
        try {
            await { controller.get().button(R.id.eventEditSave).isEnabled }
            controller.get().findViewById<TextInputEditText>(R.id.eventEditTitle).setText("New container")
            controller.recreate()
            await { controller.get().button(R.id.eventEditSave).isEnabled }
            val activity = controller.get()
            assertEquals("New container", activity.findViewById<TextInputEditText>(R.id.eventEditTitle).text.toString())
            activity.button(R.id.eventEditSave).performClick()
            await { activity.isFinishing }
            assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            val event = HomeActivity.graphFor(context).events.listWithSummary().single()
            assertEquals("New container", event.title)
            assertEquals(null, event.startAt)
            assertEquals(null, event.endAt)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun moveSelectionSurvivesViewModelRecreation() {
        val graph = HomeActivity.graphFor(context)
        val now = graph.clock.now()
        val eventId = graph.events.create(Event(0, "Project", null, "active", null, null, null, ScheduleTime.iso(now), null), now)
        val first = graph.items.create(item("First", now), now)
        val second = graph.items.create(item("Second", now), now)
        val controller = Robolectric.buildActivity(EventEditActivity::class.java, EventEditActivity.newIntent(context, eventId)).setup()
        try {
            await { controller.get().button(R.id.eventEditMoveIn).isEnabled }
            val savedState = androidx.lifecycle.SavedStateHandle()
            MoveRestore.write(savedState, EventActionsViewModel.MoveDirection.IN, setOf(first, second))
            controller.recreate()
            val restored = EventActionsViewModel(graph, eventId, savedState)
            await { restored.state.value.candidates.size == 2 && restored.state.value.selected.size == 2 }
            assertEquals(setOf(first, second), restored.state.value.selected)
            restored.applyMove()
            await { restored.state.value.moveDirection == null && !restored.state.value.working }
            assertEquals(eventId, graph.items.get(first)?.eventId)
            assertEquals(eventId, graph.items.get(second)?.eventId)
            assertEquals(2, graph.events.getSummary(eventId)?.itemCount)
        } finally {
            controller.destroy()
        }
    }

    private fun Activity.button(id: Int): MaterialButton = findViewById(id)

    private fun item(title: String, now: Long): Item = Item(
        id = 0, eventId = null, type = ItemType.SCHEDULE, title = title, due = ScheduleTime.iso(now + 60_000),
        dueInferred = false, dueRaw = null, nextOccurrence = null, rrule = null, done = false,
        content = null, sourceItems = null, mergedInto = null, deletedAt = null, sourceApp = null,
        sourceSender = null, importance = null, aiCreated = false, createdAt = ScheduleTime.iso(now), updatedAt = null
    )

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.yield()
        } while (System.nanoTime() < deadline)
        throw AssertionError("Editor state did not arrive")
    }
}
