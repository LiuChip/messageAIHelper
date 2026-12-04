package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduleDbHelperTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun schemaCreatesConstraintsViewsAndIndexes() {
        val expected = mapOf(
            "event" to "table",
            "item" to "table",
            "audit_log" to "table",
            "draft" to "table",
            "profile" to "table",
            "capture_rule" to "table",
            "tool" to "table",
            "change_transaction" to "table",
            "change_operation" to "table",
            "rule_stat" to "table",
            "reminder" to "table",
            "v_joined_item" to "view",
            "v_event_summary" to "view",
            "idx_item_event" to "index",
            "idx_item_type_next" to "index",
            "idx_item_due" to "index",
            "idx_item_done" to "index",
            "idx_item_alive" to "index",
            "idx_item_ai_created" to "index",
            "idx_event_status" to "index",
            "idx_audit_transaction" to "index"
        )
        val actual = mutableMapOf<String, String>()
        db.rawQuery(
            "SELECT name, type FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                actual[cursor.getString(0)] = cursor.getString(1)
            }
        }

        expected.forEach { (name, type) ->
            assertEquals("Missing or wrong sqlite_master entry for $name", type, actual[name])
        }
    }

    @Test
    fun itemColumnsExactlyMatchAuthoritativeDesign() {
        val expected = listOf(
            "id",
            "event_id",
            "type",
            "title",
            "due",
            "due_inferred",
            "due_raw",
            "next_occurrence",
            "rrule",
            "done",
            "content",
            "source_items",
            "merged_into",
            "deleted_at",
            "source_app",
            "source_sender",
            "importance",
            "ai_created",
            "created_at",
            "updated_at"
        )
        val actual = mutableListOf<String>()
        db.rawQuery("PRAGMA table_info(item)", null).use { cursor ->
            while (cursor.moveToNext()) {
                actual += cursor.getString(cursor.getColumnIndexOrThrow("name"))
            }
        }
        assertEquals(expected, actual)
    }

    @Test
    fun invalidItemTypeAndNullDueViolateConstraints() {
        expectConstraintViolation {
            db.insertOrThrow(
                "item",
                null,
                itemValues(type = "invalid", due = "2027-01-15T06:08:00.000Z")
            )
        }
        expectConstraintViolation {
            db.insertOrThrow(
                "item",
                null,
                itemValues(type = "task", due = null)
            )
        }
    }

    @Test
    fun foreignKeysAreEnabledAndDeletingEventClearsItemEventId() {
        assertEquals("1", DatabaseUtils.stringForQuery(db, "PRAGMA foreign_keys", null))

        val eventId = insertEvent("Conference")
        val itemId = db.insertOrThrow(
            "item",
            null,
            itemValues(type = "schedule", due = "2027-01-15T06:08:00.000Z").apply {
                put("event_id", eventId)
            }
        )
        db.delete("event", "id=?", arrayOf(eventId.toString()))

        db.rawQuery("SELECT event_id FROM item WHERE id=?", arrayOf(itemId.toString())).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.isNull(0))
            assertNull(cursor.getString(0))
        }
    }

    @Test
    fun eventSummaryCountsItemTypesAndDoneAndOpenTasks() {
        val eventId = insertEvent("Applications")
        insertItem(eventId, "schedule", done = 0, title = "Interview")
        insertItem(eventId, "task", done = 0, title = "Prepare")
        insertItem(eventId, "task", done = 1, title = "Apply")
        insertItem(eventId, "memo", done = 0, title = "Notes")
        insertItem(
            eventId,
            "task",
            done = 1,
            title = "Deleted",
            deletedAt = "2027-01-15T06:08:00.000Z"
        )

        db.rawQuery(
            """SELECT item_count, schedule_count, task_count, task_done, task_open
               FROM v_event_summary WHERE id=?""",
            arrayOf(eventId.toString())
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(4L, cursor.getLong(0))
            assertEquals(1L, cursor.getLong(1))
            assertEquals(2L, cursor.getLong(2))
            assertEquals(1L, cursor.getLong(3))
            assertEquals(1L, cursor.getLong(4))
        }
    }

    @Test
    fun version1UpgradeAddsUndoIndexWithoutDeletingRows() {
        val previous = context.openOrCreateDatabase("upgrade-test.db", 0, null)
        previous.execSQL("CREATE TABLE audit_log(id INTEGER PRIMARY KEY AUTOINCREMENT, transaction_id TEXT)")
        previous.execSQL("CREATE TABLE item(id INTEGER PRIMARY KEY AUTOINCREMENT, created_at TEXT NOT NULL)")
        previous.execSQL("CREATE TABLE change_transaction(id TEXT PRIMARY KEY, status TEXT NOT NULL, created_at TEXT NOT NULL, applied_at TEXT)")
        previous.execSQL("INSERT INTO change_transaction(id,status,created_at) VALUES ('old-tx','applied','2027-01-15T06:08:00.000Z')")
        previous.execSQL("CREATE TABLE capture_rule(package_name TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, keywords_json TEXT NOT NULL DEFAULT '[]', keyword_mode TEXT NOT NULL DEFAULT 'any', generic_enabled INTEGER NOT NULL DEFAULT 0, generic_prompt TEXT)")
        previous.execSQL("INSERT INTO audit_log(transaction_id) VALUES ('keep-me')")
        previous.version = 1
        previous.close()
        val upgraded = object : SQLiteOpenHelper(context, "upgrade-test.db", null, 2) {
            private val delegate = ScheduleDbHelper(context)
            override fun onCreate(db: SQLiteDatabase) = Unit
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onUpgrade(db, oldVersion, newVersion)
        }.writableDatabase
        assertEquals(2, upgraded.version)
        assertEquals(1L, DatabaseUtils.longForQuery(upgraded, "SELECT COUNT(*) FROM audit_log WHERE transaction_id='keep-me'", null))
        val names = upgraded.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
        assertTrue("idx_audit_transaction" in names)
        assertTrue("升级库也必须与新库使用同一 item 时间索引", "idx_item_created" in names)
        val tables = upgraded.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
        assertTrue("change_operation" in tables)
        assertTrue("rule_stat" in tables)
        assertTrue("reminder" in tables)
        assertTrue("真实旧库必须补 rolled_back_at 且保留原事务", upgraded.rawQuery("PRAGMA table_info(change_transaction)", null).use {
            buildList { while (it.moveToNext()) add(it.getString(it.getColumnIndexOrThrow("name"))) }
        }.contains("rolled_back_at"))
        assertEquals("old-tx", upgraded.rawQuery("SELECT id FROM change_transaction WHERE rolled_back_at IS NULL", null).use {
            it.moveToFirst(); it.getString(0)
        })
        upgraded.close()
        context.deleteDatabase("upgrade-test.db")
    }

    @Test
    fun unknownUpgradeFailsWithoutDroppingSchema() {
        try {
            helper.onUpgrade(db, 2, 99)
            fail("Unknown database upgrade must fail")
        } catch (_: IllegalArgumentException) {
            // Expected: destructive fallback is never permitted.
        }
        assertEquals(
            1L,
            DatabaseUtils.longForQuery(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='item'",
                null
            )
        )
    }

    private fun insertEvent(title: String): Long = db.insertOrThrow(
        "event",
        null,
        ContentValues().apply {
            put("title", title)
            put("created_at", "2027-01-15T06:08:00.000Z")
        }
    )

    private fun insertItem(
        eventId: Long,
        type: String,
        done: Int,
        title: String,
        deletedAt: String? = null
    ): Long = db.insertOrThrow(
        "item",
        null,
        itemValues(type, "2027-01-15T06:08:00.000Z").apply {
            put("event_id", eventId)
            put("title", title)
            put("done", done)
            if (deletedAt != null) put("deleted_at", deletedAt)
        }
    )

    private fun itemValues(type: String, due: String?): ContentValues = ContentValues().apply {
        put("type", type)
        put("title", "Test item")
        if (due == null) putNull("due") else put("due", due)
        put("created_at", "2027-01-15T06:08:00.000Z")
    }

    private fun expectConstraintViolation(block: () -> Unit) {
        try {
            block()
            fail("Expected SQLiteConstraintException")
        } catch (_: SQLiteConstraintException) {
            // Expected constraint violation.
        }
    }
}
