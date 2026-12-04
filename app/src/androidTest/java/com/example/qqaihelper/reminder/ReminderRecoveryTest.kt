package com.example.qqaihelper.reminder

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.qqaihelper.data.ScheduleDbHelper
import com.example.qqaihelper.data.SqliteBackup
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "reminder-recovery-test-${UUID.randomUUID()}.db"
    private lateinit var helper: ScheduleDbHelper

    @Before
    fun setUp() {
        helper = ScheduleDbHelper(context, name)
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(name)
    }

    @Test
    fun interruptedRestoreCallbackLeavesRestoredAndRemovedAlarmIdsDurable() {
        val restoredId = insertTask("Restored")
        val backup = export()
        val removedId = insertTask("Removed")
        helper.writableDatabase.execSQL(
            "INSERT INTO reminder(item_id, trigger_at, request_code) VALUES (?, ?, ?)",
            arrayOf<Any>(removedId, FUTURE, removedId.hashCode())
        )

        val result = SqliteBackup(context, helper) { error("Alarm service interrupted") }
            .restore(ByteArrayInputStream(backup))

        helper.close()
        helper = ScheduleDbHelper(context, name)
        assertEquals(setOf(removedId), result.previousReminderItemIds)
        assertEquals(setOf(restoredId), result.restoredReminderItemIds)
        assertEquals(setOf(restoredId, removedId), pendingIds(helper.readableDatabase))

        val reexported = export()
        val targetName = "$name-reexport"
        try {
            ScheduleDbHelper(context, targetName).use { target ->
                SqliteBackup(context, target).restore(ByteArrayInputStream(reexported))
                assertEquals(setOf(restoredId), pendingIds(target.readableDatabase))
            }
        } finally {
            context.deleteDatabase(targetName)
        }
    }

    @Test
    fun failedReconciliationRetriesOnlyUnacknowledgedIds() {
        val first = insertTask("First")
        insertTask("Second")
        SqliteBackup(context, helper).restore(ByteArrayInputStream(export()))
        val db = helper.writableDatabase

        val complete = ReminderRecoveryStore.drain(db) { id ->
            if (id == first) error("Alarm service interrupted for $id")
        }
        assertEquals(false, complete)
        assertEquals(setOf(first), pendingIds(db))

        val retried = mutableListOf<Long>()
        assertEquals(true, ReminderRecoveryStore.drain(db) { retried += it })
        assertEquals(listOf(first), retried)
        assertEquals(emptySet<Long>(), pendingIds(db))
    }

    @Test
    fun acknowledgingAnOldSnapshotDoesNotClearAnotherRestoreOfTheSameItem() {
        val id = insertTask("Restored twice")
        val backup = export()
        SqliteBackup(context, helper).restore(ByteArrayInputStream(backup))
        val db = helper.writableDatabase

        assertEquals(false, ReminderRecoveryStore.drain(db) {
            SqliteBackup(context, helper).restore(ByteArrayInputStream(backup))
        })
        assertEquals(setOf(id), pendingIds(db))
        assertEquals(true, ReminderRecoveryStore.drain(db) {})
    }

    @Test
    fun retryInstallsLatestEligibleAlarmEvenAfterItsDeadline() {
        val id = insertTask("Trigger crosses during retry")
        val db = helper.writableDatabase
        SqliteBackup(context, helper).restore(ByteArrayInputStream(export()))
        assertEquals(false, ReminderRecoveryStore.drain(db) { error("First install failed") })
        val elapsed = com.example.qqaihelper.data.ScheduleTime.iso(System.currentTimeMillis() - 1000)
        db.execSQL("UPDATE item SET due = ? WHERE id = ?", arrayOf<Any>(elapsed, id))
        db.execSQL("UPDATE reminder SET trigger_at = ? WHERE item_id = ?", arrayOf<Any>(elapsed, id))

        val alarmContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                // AlarmManager is unavailable on this attempt; skipping installation would
                // incorrectly acknowledge the overdue job as successful.
                if (name == ALARM_SERVICE) return null
                return super.getSystemService(name)
            }
        }
        try {
            assertEquals(false, ReminderRecoveryWorker.drain(alarmContext, helper))
            assertEquals(setOf(id), pendingIds(db))
            assertEquals(true, ReminderRecoveryWorker.drain(context, helper))
            assertEquals(emptySet<Long>(), pendingIds(db))
        } finally {
            ReminderScheduler(context).cancel(id)
        }
    }

    private fun export(): ByteArray = ByteArrayOutputStream().also {
        SqliteBackup(context, helper).export(it)
    }.toByteArray()

    private fun insertTask(title: String): Long = helper.writableDatabase.insertOrThrow(
        "item", null, ContentValues().apply {
            put("title", title)
            put("type", "task")
            put("due", FUTURE)
            put("created_at", FUTURE)
        }
    )

    private fun pendingIds(db: SQLiteDatabase): Set<Long> {
        val exists = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'reminder_recovery'", null
        ).use { it.moveToFirst() }
        if (!exists) return emptySet()
        return db.rawQuery("SELECT item_id FROM reminder_recovery", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
    }

    private companion object {
        const val FUTURE = "2099-01-01T00:00:00.000Z"
    }
}
