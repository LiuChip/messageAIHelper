package com.example.qqaihelper.data

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.example.qqaihelper.ui.ItemEditViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ItemEditIntegrationTest {
    private lateinit var graph: AppGraph
    private lateinit var context: Context
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        graph = AppGraph(context, object : Clock { override fun now() = this@ItemEditIntegrationTest.now })
    }

    @After
    fun tearDown() {
        com.example.qqaihelper.HomeActivity.resetGraphForTests()
        graph.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun reopensSavedFieldsAndKeepsOriginalSourceMetadata() {
        val original = createItem()
        val eventId = graph.events.create(Event(0, "Trip", null, "active", null, null, null, original.createdAt, null), now)
        val editor = open(original.id)
        val due = now + 2 * day
        editor.setTitle("  Train tickets  ")
        editor.setType(ItemType.TASK)
        editor.setDue(due)
        editor.setEvent(eventId)
        editor.setContent("Book two seats\nKeep this line")
        editor.save()
        await { editor.state.value.saved }

        val reopened = open(original.id).state.value.draft
        assertEquals("Train tickets", reopened?.title)
        assertEquals(ItemType.TASK, reopened?.type)
        assertEquals(due, reopened?.due)
        assertEquals(eventId, reopened?.eventId)
        assertEquals("Book two seats\nKeep this line", reopened?.content)
        assertEquals(false, reopened?.dueInferred)
        assertEquals(
            original.copy(title = "Train tickets", type = ItemType.TASK, eventId = eventId,
                due = ScheduleTime.iso(due), dueInferred = false, content = "Book two seats\nKeep this line",
                aiCreated = false, updatedAt = ScheduleTime.iso(now)),
            graph.items.get(original.id)
        )
    }

    @Test
    fun invalidFieldsAndMissingEventDoNotPartiallySave() {
        val original = createItem()
        val editor = open(original.id)
        editor.setTitle("  ")
        editor.save()
        assertEquals(ItemEditViewModel.Error.TITLE, editor.state.value.error)
        editor.setTitle("Changed")
        editor.setDue(null)
        editor.save()
        assertEquals(ItemEditViewModel.Error.DUE, editor.state.value.error)
        editor.setDue(now + 2 * day)
        editor.setEvent(Long.MAX_VALUE)
        editor.setType(ItemType.TASK)
        editor.save()
        await { editor.state.value.error == ItemEditViewModel.Error.EVENT }
        assertEquals(original, graph.items.get(original.id))
        assertEquals(null, pendingAlarm(original.id))
    }

    @Test
    fun switchingToTaskSchedulesAndSwitchingToMemoCancelsTheReminder() {
        val original = createItem()
        val editor = open(original.id)
        editor.setType(ItemType.TASK)
        editor.save()
        await { editor.state.value.saved }
        org.junit.Assert.assertNotNull(pendingAlarm(original.id))
        assertEquals(true, hasReminderRow(original.id))
        val reopened = open(original.id)
        reopened.setType(ItemType.MEMO)
        reopened.save()
        await { reopened.state.value.saved }
        assertEquals(null, pendingAlarm(original.id))
        assertEquals(false, hasReminderRow(original.id))
    }

    @Test
    fun cleanProcessRestorationUsesLatestDatabaseRowAsMergeBaseline() {
        val original = createItem()
        val handle = SavedStateHandle()
        open(original.id, handle)
        graph.items.update(original.copy(title = "Concurrent title"), now)

        val restored = open(original.id, SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }))
        assertEquals("Concurrent title", restored.state.value.draft?.title)
        graph.items.update(original, now + 1)
        restored.setContent("My independent content edit")
        restored.save()
        await { restored.state.value.saved || restored.state.value.error != null }

        val saved = requireNotNull(graph.items.get(original.id))
        assertEquals("Clean restoration must use the displayed row as its merge baseline", original.title, saved.title)
        assertEquals("My independent content edit", saved.content)
    }

    @Test
    fun unchangedDelayedTaskReminderSurvivesAnUnrelatedEdit() {
        val trigger = System.currentTimeMillis() + day
        val task = createItem().copy(type = ItemType.TASK, due = ScheduleTime.iso(trigger))
        graph.items.update(task, trigger - 1)
        assertEquals(true, hasReminderRow(task.id))

        graph.items.update(task.copy(title = "Cosmetic edit"), trigger + 1)

        assertEquals("A delayed alarm for an unchanged eligible task must remain persisted", true, hasReminderRow(task.id))
        assertEquals("scheduled", graph.helper.readableDatabase.rawQuery(
            "SELECT status FROM reminder WHERE item_id = ?", arrayOf(task.id.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null })
    }

    @Test
    fun restoringDraftKeepsShortcutConfirmationUntilSaved() {
        val original = createItem()
        val handle = SavedStateHandle()
        val editor = open(original.id, handle)
        editor.setTitle("Unsaved")
        editor.applyShortcut(ItemEditViewModel.Shortcut.SIX_MONTHS)
        val expected = editor.state.value.draft
        assertEquals(original, graph.items.get(original.id))
        val restored = open(original.id, SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }))
        assertEquals(expected, restored.state.value.draft)
        restored.save()
        await { restored.state.value.saved }
        assertEquals(false, graph.items.get(original.id)?.dueInferred)
        assertEquals("soon", graph.items.get(original.id)?.dueRaw)
    }

    @Test
    fun scheduleRowAndInferredBadgeOpenTheSameEditorInDifferentModes() {
        val original = createItem()
        org.robolectric.Robolectric.buildActivity(com.example.qqaihelper.HomeActivity::class.java).setup().use { controller ->
            val home = controller.get()
            home.supportFragmentManager.executePendingTransactions()
            val outer = home.findViewById<androidx.recyclerview.widget.RecyclerView>(com.example.qqaihelper.R.id.scheduleList)
            val events = outer.adapter as com.example.qqaihelper.ui.ScheduleAdapter
            await { events.itemCount == 1 }
            // Bind a real group and its row through the ScheduleFragment's adapter and callbacks.
            val eventHolder = events.onCreateViewHolder(outer, 0).also { events.onBindViewHolder(it, 0) }
            val inner = eventHolder.itemView.findViewById<androidx.recyclerview.widget.RecyclerView>(com.example.qqaihelper.R.id.eventItems)
            val items = inner.adapter as com.example.qqaihelper.ui.ScheduleItemAdapter
            await { items.itemCount == 1 }
            val row = items.onCreateViewHolder(inner, 0).also { items.onBindViewHolder(it, 0) }.itemView
            val badge = row.findViewById<android.view.View>(com.example.qqaihelper.R.id.scheduleItemInferred)
            fun assertEditorIntent(confirm: Boolean) {
                val opened = requireNotNull(shadowOf(home).nextStartedActivity)
                assertEquals(com.example.qqaihelper.ui.ItemEditActivity::class.java.name, opened.component?.className)
                assertEquals(original.id, opened.getLongExtra(com.example.qqaihelper.ui.ItemEditActivity.EXTRA_ITEM_ID, -1))
                assertEquals(confirm, opened.getBooleanExtra("confirm_inferred", false))
            }
            assertEquals(true, row.performClick())
            assertEditorIntent(false)
            assertEquals(android.view.View.VISIBLE, badge.visibility)
            assertEquals(true, badge.performClick())
            assertEditorIntent(true)
        }
    }

    @Test
    fun badgeEntryRestoresDialogAndDraftAcrossActivityRecreation() {
        val original = createItem()
        val intent = com.example.qqaihelper.ui.ItemEditActivity.createIntent(context, original.id, confirmInferred = true)
        org.robolectric.Robolectric.buildActivity(com.example.qqaihelper.ui.ItemEditActivity::class.java, intent)
            .setup().use { controller ->
                fun editorTitle() = controller.get().findViewById<android.widget.EditText>(com.example.qqaihelper.R.id.itemEditTitle)
                fun picker() = controller.get().supportFragmentManager.fragments
                    .filterIsInstance<com.example.qqaihelper.ui.ItemEditPickerDialog>().singleOrNull()
                await { picker()?.dialog?.isShowing == true }
                controller.recreate()
                await { picker()?.dialog?.isShowing == true }
                val dialog = picker()?.dialog as androidx.appcompat.app.AlertDialog
                dialog.listView.performItemClick(null, 1, dialog.listView.adapter.getItemId(1))
                editorTitle().setText("Still unsaved")
                controller.recreate()
                await { editorTitle().text.toString() == "Still unsaved" }
                assertEquals(original, graph.items.get(original.id))
                controller.get().findViewById<android.view.View>(com.example.qqaihelper.R.id.itemEditSave).performClick()
                await { controller.get().isFinishing }
                assertEquals(android.app.Activity.RESULT_OK, shadowOf(controller.get()).resultCode)
                assertEquals("Still unsaved", graph.items.get(original.id)?.title)
                assertEquals(false, graph.items.get(original.id)?.dueInferred)
            }
    }

    @Test
    fun restoredEditorMergesOnlyDirtyFields() {
        val original = createItem()
        val handle = SavedStateHandle()
        open(original.id, handle).setTitle("Manual title")
        graph.items.update(original.copy(content = "Concurrent content", dueInferred = false), now)

        val restored = open(original.id, SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }))
        restored.save()
        await { restored.state.value.saved }
        assertEquals("Manual title", graph.items.get(original.id)?.title)
        assertEquals("Concurrent content", graph.items.get(original.id)?.content)
        assertEquals(false, graph.items.get(original.id)?.dueInferred)
    }

    @Test
    fun rejectsConflictingFieldAfterDraftRestoration() {
        val original = createItem()
        val handle = SavedStateHandle()
        open(original.id, handle).setTitle("My title")
        graph.items.update(original.copy(title = "Other title"), now)
        val restored = open(original.id, SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }))

        restored.save()
        await { restored.state.value.saved || restored.state.value.error != null }
        assertEquals("CONFLICT", restored.state.value.error?.name)
        assertEquals("Other title", graph.items.get(original.id)?.title)
        assertEquals("My title", restored.state.value.draft?.title)
    }

    @Test
    fun manuallyEditedAiItemIsNotUndone() {
        val original = createItem()
        val db = graph.helper.writableDatabase
        db.execSQL("INSERT INTO change_transaction (id, status, created_at, applied_at) VALUES ('batch', 'applied', ?, ?)",
            arrayOf(original.createdAt, original.createdAt))
        db.execSQL("INSERT INTO audit_log (action, item_id, transaction_id, created_at) VALUES ('ai_create', ?, 'batch', ?)",
            arrayOf(original.id, original.createdAt))
        val editor = open(original.id)
        editor.setContent("Manual content")
        editor.save()
        await { editor.state.value.saved }

        assertEquals(0, AiUndoRepository(context, graph.helper, graph.clock).undoLatestBatch())
        assertEquals(null, graph.items.get(original.id)?.deletedAt)
    }

    @Test
    fun rejectsDueOutsideRecurrenceEndWithoutChangingReminder() {
        val original = createItem().copy(type = ItemType.TASK, rrule = "FREQ=DAILY;UNTIL=${ScheduleTime.iso(now + 2 * day)}",
            nextOccurrence = ScheduleTime.iso(now + day))
        graph.items.update(original, now)
        val editor = open(original.id)
        editor.setDue(now + 3 * day)
        editor.save()
        await { editor.state.value.saved || editor.state.value.error != null }

        assertEquals("RECURRENCE", editor.state.value.error?.name)
        assertEquals(original, graph.items.get(original.id))
        assertEquals(true, hasReminderRow(original.id))
    }

    @Test
    fun thisWeekShortcutSelectsSundayOfCurrentLocalWeek() {
        val original = createItem()
        val zone = java.time.ZoneId.of("UTC")
        val editor = ItemEditViewModel(graph, original.id, SavedStateHandle(), zone)
        await { editor.state.value.draft != null }
        editor.applyShortcut(ItemEditViewModel.Shortcut.WEEK)
        val localDay = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val nextSunday = localDay.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
        assertEquals(nextSunday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1, editor.state.value.draft?.due)
    }

    @Test
    fun inferredRowShowsOriginalWordingAndClearsItWhenRecycled() {
        val activity = org.robolectric.Robolectric.buildActivity(com.example.qqaihelper.HomeActivity::class.java).get()
        val themed = androidx.appcompat.view.ContextThemeWrapper(activity, com.example.qqaihelper.R.style.Theme_QQAIHelper)
        val parent = android.widget.FrameLayout(themed)
        val holder = com.example.qqaihelper.ui.ScheduleItemAdapter({ _, _ -> }).onCreateViewHolder(parent, 0)
        val item = createItem()
        fun originalVisible() = (holder.itemView as android.view.ViewGroup).let { group ->
            fun contains(view: android.view.View): Boolean = view.visibility == android.view.View.VISIBLE &&
                ((view is android.widget.TextView && view.text.contains("soon")) ||
                    (view is android.view.ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it)) }))
            contains(group)
        }
        holder.bind(item, { _, _ -> }, null)
        assertEquals(true, originalVisible())
        holder.bind(item.copy(dueInferred = false), { _, _ -> }, null)
        assertEquals(false, originalVisible())
    }

    @Test
    fun archivedEventMakesTaskReminderIneligible() {
        val item = createItem()
        val event = graph.events.create(Event(0, "Trip", null, "active", null, null, null, item.createdAt, null), now)
        val task = item.copy(type = ItemType.TASK, eventId = event)
        graph.items.update(task, now)
        val scheduler = com.example.qqaihelper.reminder.ReminderScheduler(context)
        scheduler.sync(task)
        assertEquals(true, hasReminderRow(item.id))
        org.junit.Assert.assertNotNull(pendingAlarm(item.id))
        graph.events.archive(event, now)
        scheduler.sync(task)
        assertEquals(false, hasReminderRow(item.id))
        assertEquals(null, pendingAlarm(item.id))
        graph.events.unarchive(event, now)
        scheduler.reconcileEvent(event)
        assertEquals(true, hasReminderRow(item.id))
        org.junit.Assert.assertNotNull(pendingAlarm(item.id))
    }

    @Test
    fun stalePostCommitSnapshotCannotRestoreAlarmAfterTaskBecomesMemo() {
        val item = createItem()
        val scheduler = com.example.qqaihelper.reminder.ReminderScheduler(context)
        val staleTask = item.copy(type = ItemType.TASK)
        graph.items.update(staleTask, now)
        graph.items.update(item, now)
        scheduler.sync(staleTask)
        assertEquals(null, pendingAlarm(item.id))
    }

    @Test
    fun reminderAlarmExplicitlyTargetsReceiverAndCarriesItsScheduledTrigger() {
        val item = createItem().copy(type = ItemType.TASK)
        graph.items.update(item, now)
        com.example.qqaihelper.reminder.ReminderScheduler(context).sync(item)
        val pending = requireNotNull(pendingAlarm(item.id))
        val intent = shadowOf(pending).savedIntent
        assertEquals(com.example.qqaihelper.reminder.ReminderReceiver::class.java.name, intent.component?.className)
        assertEquals(ScheduleTime.epoch(item.due), intent.getLongExtra("triggerAt", -1L))
    }

    @Test
    fun receiverRejectsPreviousTriggerEvenWhenCurrentTaskIsStillUpcoming() {
        val nowMillis = System.currentTimeMillis()
        val due = nowMillis - 2_000
        val task = createItem().copy(type = ItemType.TASK, due = ScheduleTime.iso(due))
        graph.items.update(task, due - 1)
        org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifier = shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
        fun deliver(trigger: Long) {
            val receiver = com.example.qqaihelper.reminder.ReminderReceiver()
            val action = com.example.qqaihelper.reminder.ReminderScheduler.ACTION_REMINDER
            val completed = java.util.concurrent.atomic.AtomicBoolean(false)
            context.registerReceiver(receiver, android.content.IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            try {
                context.sendOrderedBroadcast(android.content.Intent(action).setPackage(context.packageName)
                    .putExtra(com.example.qqaihelper.reminder.ReminderScheduler.EXTRA_ITEM_ID, task.id)
                    .putExtra(com.example.qqaihelper.reminder.ReminderScheduler.EXTRA_TRIGGER_AT, trigger),
                    null, object : android.content.BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: android.content.Intent) { completed.set(true) }
                    }, null, 0, null, null)
                await { completed.get() }
            } finally {
                context.unregisterReceiver(receiver)
            }
        }
        deliver(due - 1_000)
        assertEquals(null, notifier.getNotification(task.id.hashCode()))
        deliver(due)
        org.junit.Assert.assertNotNull(notifier.getNotification(task.id.hashCode()))
    }

    private fun pendingAlarm(id: Long): android.app.PendingIntent? = android.app.PendingIntent.getBroadcast(
        context, id.hashCode(),
        android.content.Intent(com.example.qqaihelper.reminder.ReminderScheduler.ACTION_REMINDER)
            .setPackage(context.packageName)
            .setClass(context, com.example.qqaihelper.reminder.ReminderReceiver::class.java)
            .setData(android.net.Uri.parse("qqaihelper://reminder/$id")),
        android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE
    )

    private fun hasReminderRow(id: Long): Boolean = graph.helper.readableDatabase.rawQuery(
        "SELECT 1 FROM reminder WHERE item_id = ?", arrayOf(id.toString())
    ).use { it.moveToFirst() }

    private fun open(id: Long, state: SavedStateHandle = SavedStateHandle()): ItemEditViewModel =
        ItemEditViewModel(graph, id, state).also { editor -> await { editor.state.value.draft != null } }

    private fun createItem(): Item {
        val item = Item(
            id = 0, eventId = null, type = ItemType.MEMO, title = "Travel",
            due = ScheduleTime.iso(now + day), dueInferred = true, dueRaw = "soon",
            nextOccurrence = null, rrule = null, done = false, content = "Original content",
            sourceItems = "[42]", mergedInto = null, deletedAt = null,
            sourceApp = "chat", sourceSender = "sender", importance = "high",
            aiCreated = true, createdAt = ScheduleTime.iso(now - day), updatedAt = null
        )
        return item.copy(id = graph.items.create(item, now))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        error("Editor state did not settle")
    }
}
