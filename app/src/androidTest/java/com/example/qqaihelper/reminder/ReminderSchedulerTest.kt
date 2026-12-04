package com.example.qqaihelper.reminder

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderSchedulerTest {
    private lateinit var context: Context
    private val itemIds = mutableListOf<Long>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        val graph = com.example.qqaihelper.HomeActivity.graphFor(context)
        itemIds.forEach { id ->
            graph.items.softDelete(id, System.currentTimeMillis())
            ReminderScheduler(context).reconcile(id)
        }
    }

    @Test
    fun futureTaskSchedulesPendingAlarm() {
        val scheduler = ReminderScheduler(context)

        scheduler.sync(item(type = ItemType.TASK, dueEpoch = System.currentTimeMillis() + DAY))

        assertNotNull("AlarmManager must retain a matching future reminder", pendingAlarm())
    }

    @Test
    fun pastDueDoesNotScheduleAlarm() {
        ReminderScheduler(context).sync(
            item(type = ItemType.TASK, dueEpoch = System.currentTimeMillis() - DAY)
        )

        assertNull("past due must not schedule", pendingAlarm())
    }

    @Test
    fun cancelRemovesScheduledAlarm() {
        val scheduler = ReminderScheduler(context)
        scheduler.sync(item(type = ItemType.TASK, dueEpoch = System.currentTimeMillis() + DAY))
        assertNotNull(pendingAlarm())

        scheduler.cancel(itemIds.last())

        assertNull("cancel must remove the AlarmManager PendingIntent", pendingAlarm())
    }

    @Test
    fun doneTaskDoesNotScheduleAlarm() {
        val scheduler = ReminderScheduler(context)
        val done = item(type = ItemType.TASK, dueEpoch = System.currentTimeMillis() + DAY, done = true)

        scheduler.sync(done)

        assertNull("done task must not schedule", pendingAlarm())
    }

    @Test
    fun memoDoesNotScheduleAlarm() {
        ReminderScheduler(context).sync(
            item(type = ItemType.MEMO, dueEpoch = System.currentTimeMillis() + DAY)
        )

        assertNull("only tasks have reminders", pendingAlarm())
    }

    private fun pendingAlarm(): PendingIntent? = PendingIntent.getBroadcast(
        context,
        itemIds.last().hashCode(),
        reminderIntent(itemIds.last()),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )

    private fun reminderIntent(itemId: Long): Intent =
        Intent(ReminderScheduler.ACTION_REMINDER)
            .setPackage(context.packageName)
            .setClass(context, ReminderReceiver::class.java)
            .setData(android.net.Uri.parse("qqaihelper://reminder/$itemId"))

    private fun item(type: ItemType, dueEpoch: Long, done: Boolean = false): Item {
        val item = Item(
        id = 0,
        eventId = null,
        type = type,
        title = "提交作业",
        due = com.example.qqaihelper.data.ScheduleTime.iso(dueEpoch),
        dueInferred = false,
        dueRaw = null,
        nextOccurrence = null,
        rrule = null,
        done = done,
        content = null,
        sourceItems = null,
        mergedInto = null,
        deletedAt = null,
        sourceApp = null,
        sourceSender = null,
        importance = null,
        aiCreated = false,
        createdAt = "2026-01-01T00:00:00.000Z",
        updatedAt = null
        )
        val id = com.example.qqaihelper.HomeActivity.graphFor(context).items.create(item, System.currentTimeMillis())
        itemIds += id
        return item.copy(id = id)
    }

    private companion object {
        val DAY: Long = TimeUnit.DAYS.toMillis(1)
    }
}
