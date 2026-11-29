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

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearAlarm(TEST_ITEM_ID)
    }

    @After
    fun tearDown() {
        clearAlarm(TEST_ITEM_ID)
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

        scheduler.cancel(TEST_ITEM_ID)

        assertNull("cancel must remove the AlarmManager PendingIntent", pendingAlarm())
    }

    @Test
    fun doneTaskDoesNotScheduleAlarm() {
        val scheduler = ReminderScheduler(context)
        val done = item(type = ItemType.TASK, dueEpoch = System.currentTimeMillis() + DAY)
            .copy(done = true)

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
        TEST_ITEM_ID.hashCode(),
        reminderIntent(),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )

    private fun clearAlarm(itemId: Long) {
        val pending = PendingIntent.getBroadcast(
            context,
            itemId.hashCode(),
            reminderIntent(itemId),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        context.getSystemService(android.app.AlarmManager::class.java).cancel(pending)
        pending.cancel()
    }

    private fun reminderIntent(itemId: Long = TEST_ITEM_ID): Intent =
        Intent(ReminderScheduler.ACTION_REMINDER)
            .setPackage(context.packageName)
            .setData(android.net.Uri.parse("qqaihelper://reminder/$itemId"))

    private fun item(type: ItemType, dueEpoch: Long): Item = Item(
        id = TEST_ITEM_ID,
        eventId = null,
        type = type,
        title = "提交作业",
        due = java.time.Instant.ofEpochMilli(dueEpoch).toString(),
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
        createdAt = "2026-01-01T00:00:00.000Z",
        updatedAt = null
    )

    private companion object {
        const val TEST_ITEM_ID = 41001L
        val DAY: Long = TimeUnit.DAYS.toMillis(1)
    }
}
