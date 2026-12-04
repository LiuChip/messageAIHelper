package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.example.qqaihelper.reminder.ReminderRecoveryStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.withLock
import org.json.JSONException
import org.json.JSONObject

/**
 * SQLite backup format reader/writer. Restores rows into the existing live database
 * in a single transaction; it never swaps the database file while app connections exist.
 */
class SqliteBackup(
    context: Context,
    private val helper: ScheduleDbHelper,
    private val afterRestore: (RestoreResult) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    data class RestoreResult(
        val previousReminderItemIds: Set<Long>,
        val restoredReminderItemIds: Set<Long>,
        val preferenceKeysApplied: Set<String>
    )

    class LegacyBackupException(message: String = "这是旧版备忘录备份，请使用‘导入旧备忘’功能。") :
        IllegalArgumentException(message)

    /** Writes one ZIP archive with manifest.json, prefs.json, and a consistent schedule.db. */
    fun export(output: OutputStream) = PROCESS_LOCK.withLock {
        val databaseName = "sqlite-backup-${UUID.randomUUID()}.db"
        val databaseFile = appContext.getDatabasePath(databaseName)
        try {
            val snapshotHelper = ScheduleDbHelper(appContext, databaseName)
            try {
                val snapshot = snapshotHelper.writableDatabase
                val source = helper.readableDatabase
                source.beginTransactionNonExclusive()
                try {
                    copyRows(source, snapshot)
                    copySequences(source, snapshot)
                    assertNoForeignKeyViolations(snapshot)
                    source.setTransactionSuccessful()
                } finally {
                    source.endTransaction()
                }
            } finally {
                snapshotHelper.close()
            }

            ZipOutputStream(NonClosingOutputStream(output)).use { archive ->
                writeEntry(archive, MANIFEST_ENTRY, createManifest().toByteArray(Charsets.UTF_8))
                writeEntry(archive, PREFERENCES_ENTRY, exportPreferences().toByteArray(Charsets.UTF_8))
                archive.putNextEntry(ZipEntry(DATABASE_ENTRY))
                databaseFile.inputStream().use { input -> copyBounded(input, archive, MAX_DATABASE_BYTES) }
                archive.closeEntry()
            }
        } finally {
            appContext.deleteDatabase(databaseName)
        }
    }

    /** Validates all input before changing live state, then applies the database transaction. */
    fun restore(input: InputStream): RestoreResult = PROCESS_LOCK.withLock {
        val databaseFile = File.createTempFile("sqlite-import-", ".db", appContext.cacheDir)
        try {
            val preferencesJson = readArchive(input, databaseFile)
            val importedPreferences = parsePreferences(preferencesJson)
            val source = openAndValidateDatabase(databaseFile)
            val previousReminderIds: Set<Long>
            val restoredReminderIds: Set<Long>
            try {
                val target = helper.writableDatabase
                val previousPreferences = preferences.all.filterKeys { it in importedPreferences }
                var preferencesAttempted = false
                try {
                    target.beginTransaction()
                    try {
                        previousReminderIds = readReminderIds(target)
                        deleteExistingRows(target)
                        copyRows(source, target, restoring = true)
                        assertNoForeignKeyViolations(target)
                        restoredReminderIds = rebuildReminders(target)
                        ReminderRecoveryStore.recordRestore(target, previousReminderIds + restoredReminderIds)
                        copySequences(source, target, preserveCurrent = true)
                        if (importedPreferences.isNotEmpty()) {
                            preferencesAttempted = true
                            applyPreferences(importedPreferences)
                        }
                        target.setTransactionSuccessful()
                    } finally {
                        target.endTransaction()
                    }
                } catch (error: Exception) {
                    if (preferencesAttempted) {
                        try {
                            applyPreferences(importedPreferences.keys.associateWith { previousPreferences[it] })
                        } catch (compensationError: Exception) {
                            error.addSuppressed(compensationError)
                        }
                    }
                    throw error
                }
            } finally {
                source.close()
            }
            val result = RestoreResult(
                previousReminderItemIds = previousReminderIds,
                restoredReminderItemIds = restoredReminderIds,
                preferenceKeysApplied = importedPreferences.keys
            )
            // Platform reminder IPC is post-commit and must not undo/report a failed database restore.
            try {
                afterRestore(result)
            } catch (_: Exception) {
                // The caller may log/reconcile independently; persisted data is already committed.
            }
            result
        } catch (error: LegacyBackupException) {
            throw error
        } catch (error: IOException) {
            throw error
        } catch (error: SQLiteException) {
            throw IOException("备份数据库无效或无法访问。", error)
        } catch (error: JSONException) {
            throw IOException("备份清单或设置文件格式无效。", error)
        } finally {
            databaseFile.delete()
        }
    }

    private fun readArchive(input: InputStream, databaseFile: File): JSONObject {
        val archive = File.createTempFile("sqlite-import-", ".zip", appContext.cacheDir)
        try {
            archive.outputStream().use { copyBounded(input, it, MAX_ARCHIVE_BYTES) }
            ZipFile(archive).use { zip ->
                val entries = zip.entries().asSequence().take(4).toList()
                val names = entries.map { it.name }.toSet()
                if (names in LEGACY_ENTRY_SETS && entries.size == names.size && entries.none { it.isDirectory }) {
                    throw LegacyBackupException()
                }
                if (entries.size != EXPECTED_ENTRIES.size || names != EXPECTED_ENTRIES || entries.any { it.isDirectory }) {
                    throw IOException("备份包含重复、缺失、未知或不安全的文件条目。")
                }
                fun metadata(name: String): JSONObject {
                    val output = ByteArrayOutputStream()
                    readZipEntry(zip, zip.getEntry(name), output, MAX_METADATA_BYTES)
                    return parseJson(output.toByteArray(), name)
                }
                validateManifest(metadata(MANIFEST_ENTRY))
                val prefs = metadata(PREFERENCES_ENTRY)
                databaseFile.outputStream().use {
                    readZipEntry(zip, zip.getEntry(DATABASE_ENTRY), it, MAX_DATABASE_BYTES)
                }
                return prefs
            }
        } finally {
            archive.delete()
        }
    }

    private fun readZipEntry(zip: ZipFile, entry: ZipEntry, output: OutputStream, limit: Long) {
        if (entry.size !in 0..limit) throw IOException("备份文件超过允许大小。")
        CheckedInputStream(zip.getInputStream(entry), CRC32()).use { input ->
            val size = copyBounded(input, output, limit)
            if (size != entry.size || input.checksum.value != entry.crc) {
                throw IOException("备份文件校验失败。")
            }
        }
    }

    private fun openAndValidateDatabase(file: File): SQLiteDatabase {
        val database = try {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        } catch (error: SQLiteException) {
            throw IOException("备份数据库无效或已损坏。", error)
        }
        try {
            val version = database.version
            if (version != ScheduleDbHelper.DATABASE_VERSION) {
                throw IOException("备份数据库版本不受支持：$version。")
            }
            validateSchema(database)
            val integrity = database.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else "missing"
            }
            if (integrity != "ok") throw IOException("备份数据库完整性检查失败。")
            assertNoForeignKeyViolations(database)
            return database
        } catch (error: Exception) {
            database.close()
            if (error is IOException) throw error
            if (error is SQLiteException) throw IOException("备份数据库无法验证。", error)
            throw error
        }
    }

    private fun validateSchema(database: SQLiteDatabase) {
        SQLiteDatabase.create(null).use { canonical ->
            helper.onCreate(canonical)
            if (readSchema(canonical) != readSchema(database)) {
                throw IOException("备份数据库表结构不受支持。")
            }
        }
    }

    private fun readSchema(database: SQLiteDatabase): List<List<String?>> = database.rawQuery(
        """SELECT type, name, tbl_name, sql FROM sqlite_master
           WHERE NOT (type = 'table' AND name = 'android_metadata'
                      AND sql = 'CREATE TABLE android_metadata (locale TEXT)')
           ORDER BY type, name""", null
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(List(4) { cursor.getString(it) }) }
    }

    private fun parsePreferences(json: JSONObject): Map<String, Any> {
        val parsed = linkedMapOf<String, Any>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in SAFE_PREFERENCE_KEYS) throw IOException("备份包含不允许恢复的设置项。")
            when (key) {
                "schedule_enabled" -> {
                    val value = json.opt(key)
                    if (value !is Boolean) throw IOException("备份中的定时设置类型无效。")
                    parsed[key] = value
                }
                "schedule_start", "schedule_end" -> {
                    val value = json.opt(key)
                    if (value !is String || !isValidScheduleTime(value)) {
                        throw IOException("备份中的定时时间无效。")
                    }
                    parsed[key] = value
                }
            }
        }
        return parsed
    }

    private fun isValidScheduleTime(value: String): Boolean {
        if (value.isEmpty()) return true
        if (!value.matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d"))) return false
        return true
    }

    private fun applyPreferences(values: Map<String, Any?>) {
        val editor = preferences.edit()
        values.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("Unsupported preference value")
            }
        }
        if (!editor.commit()) throw IOException("无法保存备份中的设置。")
    }

    private fun exportPreferences(): String {
        val json = JSONObject()
        SAFE_PREFERENCE_KEYS.forEach { key ->
            if (!preferences.contains(key)) return@forEach
            when (key) {
                "schedule_enabled" -> json.put(key, preferences.getBoolean(key, false))
                "schedule_start", "schedule_end" -> json.put(key, preferences.getString(key, ""))
            }
        }
        return json.toString()
    }

    private fun createManifest(): String = JSONObject()
        .put("format", FORMAT_NAME)
        .put("formatVersion", FORMAT_VERSION)
        .put("databaseVersion", ScheduleDbHelper.DATABASE_VERSION)
        .toString()

    private fun validateManifest(manifest: JSONObject) {
        if (manifest.optString("format") != FORMAT_NAME ||
            manifest.optInt("formatVersion", -1) != FORMAT_VERSION ||
            manifest.optInt("databaseVersion", -1) != ScheduleDbHelper.DATABASE_VERSION
        ) {
            throw IOException("备份格式或数据库版本不受支持。")
        }
        val keys = manifest.keys().asSequence().toSet()
        if (keys != MANIFEST_KEYS) throw IOException("备份清单字段无效。")
    }

    private fun parseJson(bytes: ByteArray, label: String): JSONObject = try {
        JSONObject(bytes.toString(Charsets.UTF_8))
    } catch (error: JSONException) {
        throw IOException("备份文件 $label 格式无效。", error)
    }

    private fun copyRows(source: SQLiteDatabase, target: SQLiteDatabase, restoring: Boolean = false) {
        TABLES_IN_INSERT_ORDER.forEach { table ->
            source.rawQuery("SELECT * FROM $table", null).use { cursor ->
                val columns = cursor.columnNames
                while (cursor.moveToNext()) {
                    val values = ContentValues(columns.size)
                    columns.forEachIndexed { index, name -> putCursorValue(values, name, cursor, index) }
                    if (table == "tool" && restoring) {
                        // Imported metadata is not evidence that a tool is built in or approved.
                        values.put("builtin", 0)
                        values.put("status", "pending")
                    }
                    target.insertOrThrow(table, null, values)
                }
            }
        }
    }

    private fun putCursorValue(values: ContentValues, name: String, cursor: Cursor, index: Int) {
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> values.putNull(name)
            Cursor.FIELD_TYPE_INTEGER -> values.put(name, cursor.getLong(index))
            Cursor.FIELD_TYPE_FLOAT -> values.put(name, cursor.getDouble(index))
            Cursor.FIELD_TYPE_BLOB -> values.put(name, cursor.getBlob(index))
            else -> values.put(name, cursor.getString(index))
        }
    }

    private fun copySequences(
        source: SQLiteDatabase,
        target: SQLiteDatabase,
        preserveCurrent: Boolean = false
    ) {
        val sequences = mutableMapOf<String, Long>()
        if (preserveCurrent) {
            target.rawQuery("SELECT name, seq FROM sqlite_sequence", null).use { cursor ->
                while (cursor.moveToNext()) sequences[cursor.getString(0)] = cursor.getLong(1)
            }
        }
        source.rawQuery("SELECT name, seq FROM sqlite_sequence", null).use { cursor ->
            while (cursor.moveToNext()) {
                val table = cursor.getString(0)
                if (table in AUTOINCREMENT_TABLES) {
                    sequences[table] = maxOf(sequences[table] ?: 0L, cursor.getLong(1))
                }
            }
        }
        target.execSQL("DELETE FROM sqlite_sequence")
        sequences.forEach { (table, sequence) ->
            target.execSQL(
                "INSERT INTO sqlite_sequence(name, seq) VALUES(?, ?)",
                arrayOf<Any>(table, sequence)
            )
        }
    }

    private fun readReminderIds(database: SQLiteDatabase): Set<Long> = database.rawQuery(
        "SELECT item_id FROM reminder", null
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    private fun rebuildReminders(database: SQLiteDatabase): Set<Long> {
        val now = ScheduleTime.iso(System.currentTimeMillis())
        database.delete("reminder", null, null)
        val eligible = linkedMapOf<Long, String>()
        database.rawQuery(
            """SELECT id, COALESCE(next_occurrence, due) FROM v_joined_item
               WHERE type = 'task' AND ${ItemRepository.ValidityWhere}
                 AND (event_status IS NULL OR event_status != 'archived')
               ORDER BY id""",
            arrayOf(now)
        ).use { cursor ->
            while (cursor.moveToNext()) eligible[cursor.getLong(0)] = cursor.getString(1)
        }
        eligible.forEach { (id, trigger) ->
            database.execSQL(
                "INSERT INTO reminder(item_id, trigger_at, request_code) VALUES (?, ?, ?)",
                arrayOf<Any>(id, trigger, id.hashCode())
            )
        }
        return eligible.keys
    }

    private fun deleteExistingRows(database: SQLiteDatabase) {
        // Keep live AUTOINCREMENT high-water marks until they are merged with the backup.
        DELETE_ORDER.forEach { table -> database.delete(table, null, null) }
    }

    private fun assertNoForeignKeyViolations(database: SQLiteDatabase) {
        database.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
            if (cursor.moveToFirst()) throw IOException("备份数据库包含无效的数据关联。")
        }
    }

    private fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            copied += count
            if (copied > maxBytes) throw IOException("备份文件超过允许大小。")
            output.write(buffer, 0, count)
        }
        return copied
    }

    private fun writeEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private class NonClosingOutputStream(output: OutputStream) : java.io.FilterOutputStream(output) {
        override fun close() = flush()
    }

    companion object {
        private val PROCESS_LOCK = ReentrantLock()
        private const val PREFERENCES_NAME = "app_settings"
        private const val FORMAT_NAME = "messageaihelper-sqlite-backup"
        private const val FORMAT_VERSION = 1
        private const val MANIFEST_ENTRY = "manifest.json"
        private const val PREFERENCES_ENTRY = "prefs.json"
        private const val DATABASE_ENTRY = "schedule.db"
        private const val LEGACY_MEMO_ENTRY = "memo_list.txt"
        private const val MAX_METADATA_BYTES = 64L * 1024
        private const val MAX_DATABASE_BYTES = 128L * 1024 * 1024
        private const val MAX_ARCHIVE_BYTES = MAX_DATABASE_BYTES + 1024 * 1024
        private val LEGACY_ENTRY_SETS = setOf(setOf(LEGACY_MEMO_ENTRY), setOf(LEGACY_MEMO_ENTRY, PREFERENCES_ENTRY))
        private val EXPECTED_ENTRIES = setOf(MANIFEST_ENTRY, PREFERENCES_ENTRY, DATABASE_ENTRY)
        private val MANIFEST_KEYS = setOf("format", "formatVersion", "databaseVersion")
        private val SAFE_PREFERENCE_KEYS = setOf("schedule_enabled", "schedule_start", "schedule_end")
        private val AUTOINCREMENT_TABLES = setOf(
            "event", "item", "draft", "profile", "tool", "change_transaction", "audit_log", "change_operation"
        )
        private val TABLES_IN_INSERT_ORDER = listOf(
            "event", "change_transaction", "capture_rule", "item", "draft", "profile", "tool",
            "change_operation", "rule_stat", "audit_log", "reminder"
        )
        private val DELETE_ORDER = listOf(
            "audit_log", "change_operation", "reminder", "rule_stat", "item", "event",
            "change_transaction", "capture_rule", "draft", "profile", "tool"
        )
    }
}
