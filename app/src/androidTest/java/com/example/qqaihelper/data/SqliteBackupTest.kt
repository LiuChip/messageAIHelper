package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SqliteBackupTest {
    private lateinit var context: Context
    private lateinit var helper: ScheduleDbHelper
    private lateinit var db: SQLiteDatabase
    private val prefsKeys = listOf("schedule_enabled", "schedule_start", "schedule_end", "api_key", "webhook_token")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        helper = ScheduleDbHelper(context)
        db = helper.writableDatabase
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        helper.close()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun roundTripPreservesRowsRelationshipsAndAuditButNotSecretsOrExecutableThirdPartyStatus() {
        val eventId = insertEvent("Conference")
        val itemId = insertItem(eventId, "Prepare deck")
        db.execSQL("INSERT INTO change_transaction(id,status,created_at,applied_at) VALUES('tx-1','applied','2027-01-01T00:00:00Z','2027-01-01T00:01:00Z')")
        db.execSQL("INSERT INTO audit_log(action,item_id,transaction_id,reason,created_at) VALUES('create',${itemId},'tx-1','backup test','2027-01-01T00:00:00Z')")
        db.execSQL("INSERT INTO change_operation(transaction_id,seq,forward_sql,inverse_sql) VALUES('tx-1',1,'SELECT 1','SELECT 0')")
        db.execSQL("INSERT INTO capture_rule(package_name,keywords_json) VALUES('example.package','[\"important\"]')")
        db.execSQL("INSERT INTO rule_stat(package_name,day,captured) VALUES('example.package','2027-01-01',3)")
        db.execSQL("INSERT INTO profile(fact,created_at) VALUES('likes hiking','2027-01-01T00:00:00Z')")
        db.execSQL("INSERT INTO draft(source,raw_content,proposed_json,reason,created_at) VALUES('text','hello','{}','test','2027-01-01T00:00:00Z')")
        db.execSQL("INSERT INTO tool(name,description,script_path,status,builtin) VALUES('external','test tool','tools/external.py','active',0)")
        db.execSQL("INSERT INTO reminder(item_id,trigger_at,request_code,status) VALUES($itemId,'2099-01-01T00:00:00.000Z',${itemId.toInt()},'scheduled')")
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("schedule_enabled", true).putString("schedule_start", "09:30")
            .putString("schedule_end", "18:00").putString("api_key", "do-not-backup")
            .putString("webhook_token", "also-secret").commit()

        val bytes = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        db.delete("item", null, null)
        db.delete("event", null, null)
        db.delete("audit_log", null, null)
        prefs.edit().clear().commit()

        val result = SqliteBackup(context, helper).restore(ByteArrayInputStream(bytes))

        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM event", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item WHERE event_id=$eventId", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM audit_log WHERE item_id=$itemId AND transaction_id='tx-1'", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM change_operation WHERE transaction_id='tx-1'", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM rule_stat WHERE package_name='example.package'", null))
        assertEquals("pending", DatabaseUtils.stringForQuery(db, "SELECT status FROM tool WHERE name='external'", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM reminder WHERE item_id=$itemId", null))
        assertTrue(prefs.getBoolean("schedule_enabled", false))
        assertEquals("09:30", prefs.getString("schedule_start", null))
        assertNull("API credentials must never be restored", prefs.getString("api_key", null))
        assertNull("Webhook credentials must never be restored", prefs.getString("webhook_token", null))
        assertEquals(setOf(itemId), result.restoredReminderItemIds)
    }

    @Test
    fun restoresRepeatedlyWithoutDuplicatingRowsOrChangingIds() {
        val eventId = insertEvent("One")
        insertItem(eventId, "One item")
        val first = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        SqliteBackup(context, helper).restore(ByteArrayInputStream(first))
        SqliteBackup(context, helper).restore(ByteArrayInputStream(first))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM event", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item", null))
        assertEquals(eventId, DatabaseUtils.longForQuery(db, "SELECT event_id FROM item", null))
    }

    @Test
    fun malformedDatabaseIsRejectedWithoutChangingLiveRows() {
        insertEvent("Keep this")
        val existing = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        val malformed = zipOf(
            "manifest.json" to manifest(),
            "schedule.db" to "not a SQLite database".toByteArray(),
            "prefs.json" to "{}".toByteArray()
        )
        expectFailure { SqliteBackup(context, helper).restore(ByteArrayInputStream(malformed)) }
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM event WHERE title='Keep this'", null))
        assertNotNull(existing)
    }

    @Test
    fun rejectsLegacyMemoZipInsteadOfImportingItAsDatabase() {
        val legacy = zipOf("memo_list.txt" to "标题：旧数据".toByteArray())
        try {
            SqliteBackup(context, helper).restore(ByteArrayInputStream(legacy))
            throw AssertionError("Legacy backup must be directed to the explicit memo importer")
        } catch (expected: SqliteBackup.LegacyBackupException) {
            assertTrue(expected.message.orEmpty().contains("旧备忘"))
        }
        assertEquals(0L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM item", null))
    }

    @Test
    fun rejectsZipTraversalDuplicateAndUnknownEntries() {
        val validDb = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        listOf(
            zipOf("manifest.json" to manifest(), "../outside" to byteArrayOf(1), "prefs.json" to "{}".toByteArray(), "schedule.db" to validDb),
            zipOf("manifest.json" to manifest(), "duplicat.json" to manifest(), "prefs.json" to "{}".toByteArray(), "schedule.db" to validDb)
                .renameZipEntry("duplicat.json", "manifest.json"),
            zipOf("manifest.json" to manifest(), "prefs.json" to "{}".toByteArray(), "schedule.db" to validDb, "extra" to byteArrayOf(1))
        ).forEach { archive -> expectFailure { SqliteBackup(context, helper).restore(ByteArrayInputStream(archive)) } }
    }

    @Test
    fun duplicatePreferenceEntriesAreRejectedBeforeLiveRowsChange() {
        insertEvent("Keep this")
        val databaseZip = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        val database = ZipInputStream(ByteArrayInputStream(databaseZip)).use { zip ->
            var found: ByteArray? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "schedule.db") found = zip.readBytes()
            }
            requireNotNull(found)
        }
        val prefs = JSONObject().toString().toByteArray()
        val duplicate = zipOf(
            "manifest.json" to manifest(),
            "prefs.json" to prefs,
            "prefx.json" to prefs,
            "schedule.db" to database
        ).renameZipEntry("prefx.json", "prefs.json")

        expectFailure { SqliteBackup(context, helper).restore(ByteArrayInputStream(duplicate)) }
        assertEquals("Keep this", DatabaseUtils.stringForQuery(db, "SELECT title FROM event", null))
    }

    @Test
    fun invalidPreferenceValuesDoNotPartiallyRestoreDatabaseOrPreferences() {
        insertEvent("Keep this")
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        prefs.edit().putString("schedule_start", "already").commit()
        val validDb = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        val invalidPrefs = JSONObject().put("schedule_enabled", true).put("schedule_start", "99:99").toString().toByteArray()
        val archive = zipOf("manifest.json" to manifest(), "prefs.json" to invalidPrefs, "schedule.db" to validDb)
        expectFailure { SqliteBackup(context, helper).restore(ByteArrayInputStream(archive)) }
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM event WHERE title='Keep this'", null))
        assertEquals("already", prefs.getString("schedule_start", null))
    }

    @Test
    fun failedPreferenceCommitKeepsLiveDatabaseAndPreviousPreferences() {
        val eventId = insertEvent("From backup")
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        prefs.edit().putString("schedule_start", "09:30").commit()
        val archive = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        db.execSQL("UPDATE event SET title = 'Keep this'")
        prefs.edit().putString("schedule_start", "10:30").commit()
        var attempts = 0
        val failingPrefs = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        val saved = editor.commit()
                        return ++attempts > 1 && saved
                    }
                }
            }
        }
        val failingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = failingPrefs
        }
        var notified = false
        expectFailure {
            SqliteBackup(failingContext, helper) { notified = true }.restore(ByteArrayInputStream(archive))
        }
        assertEquals(2, attempts)
        assertEquals("Keep this", DatabaseUtils.stringForQuery(db, "SELECT title FROM event WHERE id = $eventId", null))
        assertEquals("10:30", prefs.getString("schedule_start", null))
        assertFalse(notified)
    }

    @Test
    fun restorePreservesHigherLiveAutoincrementSequenceThanImportedBackup() {
        val exportedEventId = insertEvent("Exported")
        val archive = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        val highId = 10_000L
        db.execSQL("INSERT INTO event(id,title,created_at) VALUES(?, 'Temporary high id', '2027-01-01T00:00:00Z')", arrayOf(highId))
        db.delete("event", "id = ?", arrayOf(highId.toString()))
        assertEquals(highId, DatabaseUtils.longForQuery(db, "SELECT seq FROM sqlite_sequence WHERE name='event'", null))

        SqliteBackup(context, helper).restore(ByteArrayInputStream(archive))

        assertEquals(exportedEventId, DatabaseUtils.longForQuery(db, "SELECT id FROM event", null))
        val nextId = insertEvent("Allocated after restore")
        assertTrue("Restore must not reuse the higher pre-restore id", nextId > highId)
    }

    @Test
    fun restoresMissingReminderRowsButDoesNotRecreateArchivedEventAlarms() {
        val eventId = insertEvent("Active")
        val archivedId = insertEvent("Archived")
        db.execSQL("UPDATE event SET status = 'archived' WHERE id = ?", arrayOf(archivedId))
        val activeItem = insertItem(eventId, "Future task without reminder")
        val archivedItem = insertItem(archivedId, "Archived task")
        val canceledItem = insertItem(eventId, "Canceled")
        db.execSQL("INSERT INTO reminder(item_id,trigger_at,request_code,status) VALUES(?, '2099-01-01T00:00:00.000Z', ?, 'canceled')",
            arrayOf(canceledItem, canceledItem.hashCode().toLong()))
        db.execSQL("INSERT INTO reminder(item_id,trigger_at,request_code) VALUES(?, '2099-01-01T00:00:00.000Z', ?)",
            arrayOf(archivedItem, archivedItem.hashCode().toLong()))
        val bytes = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        val result = SqliteBackup(context, helper).restore(ByteArrayInputStream(bytes))
        assertEquals(setOf(archivedItem, canceledItem), result.previousReminderItemIds)
        assertEquals(setOf(activeItem, canceledItem), result.restoredReminderItemIds)
        val persistedIds = db.rawQuery("SELECT item_id FROM reminder", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        assertEquals(setOf(activeItem, canceledItem), persistedIds)
        assertEquals(2L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM reminder", null))
        assertEquals(1L, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM reminder WHERE item_id = $canceledItem AND status = 'scheduled'", null))
    }

    @Test
    fun archiveMissingItsCentralDirectoryIsRejected() {
        insertEvent("From backup")
        val archive = ByteArrayOutputStream().also { SqliteBackup(context, helper).export(it) }.toByteArray()
        db.execSQL("UPDATE event SET title = 'Keep this'")
        expectFailure {
            SqliteBackup(context, helper).restore(ByteArrayInputStream(archive.copyOf(archive.size - 22)))
        }
        assertEquals("Keep this", DatabaseUtils.stringForQuery(db, "SELECT title FROM event", null))
    }

    private fun insertEvent(title: String): Long = db.insertOrThrow("event", null, ContentValues().apply {
        put("title", title)
        put("created_at", "2027-01-01T00:00:00Z")
    })

    private fun insertItem(eventId: Long, title: String): Long = db.insertOrThrow("item", null, ContentValues().apply {
        put("event_id", eventId)
        put("type", "task")
        put("title", title)
        put("due", "2099-01-01T00:00:00.000Z")
        put("created_at", "2027-01-01T00:00:00Z")
    })

    private fun manifest(): ByteArray = JSONObject()
        .put("format", "messageaihelper-sqlite-backup")
        .put("formatVersion", 1)
        .put("databaseVersion", ScheduleDbHelper.DATABASE_VERSION)
        .toString().toByteArray()

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip -> entries.forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        } }
    }.toByteArray()

    // ZipOutputStream refuses duplicates, so rename an equal-length entry in its ZIP records.
    private fun ByteArray.renameZipEntry(original: String, replacement: String): ByteArray = apply {
        val from = original.toByteArray()
        val to = replacement.toByteArray()
        require(from.size == to.size)
        for (start in 0..size - from.size) {
            if (from.indices.all { this[start + it] == from[it] }) to.copyInto(this, start)
        }
    }

    private fun expectFailure(action: () -> Unit) {
        try {
            action()
            throw AssertionError("Invalid backup should be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure.
        } catch (_: java.io.IOException) {
            // Expected archive/database validation failure.
        }
    }
}
