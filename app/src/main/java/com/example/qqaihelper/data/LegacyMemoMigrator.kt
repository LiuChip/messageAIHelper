package com.example.qqaihelper.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.qqaihelper.MemoParser
import com.example.qqaihelper.StorageHelper
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Imports legacy text memos without deleting or overwriting any source or backup. */
class LegacyMemoMigrator(
    private val context: Context,
    private val helper: ScheduleDbHelper,
    private val clock: Clock,
    internal val candidatePaths: () -> List<File> = {
        StorageHelper.getLegacyMemoCandidates(context)
    },
    private val beforeInsert: (ContentValues) -> Unit = {},
    private val rename: (File, File) -> Unit = ::atomicRename
) {
    data class MigrationResult(val count: Int, val backupPaths: List<String>)

    fun migrateIfNeeded(): MigrationResult = PROCESS_LOCK.withLock {
        withFileLock {
            migrateLocked()
        }
    }

    /** Imports selected legacy text into an existing database and leaves the document intact. */
    fun importText(text: String): Int {
        val due = iso(Instant.ofEpochMilli(clock.now() + INFERRED_DUE_OFFSET_MS))
        val memos = MemoParser.splitMemos(text).distinct()
        val db = helper.writableDatabase
        var count = 0
        db.beginTransaction()
        try {
            for (memo in memos) {
                val exists = db.rawQuery(
                    "SELECT 1 FROM item WHERE ai_created = 0 AND due_raw = ? LIMIT 1",
                    arrayOf(memo)
                ).use { it.moveToFirst() }
                if (exists) continue
                val values = itemValues(memo, due)
                beforeInsert(values)
                db.insertOrThrow("item", null, values)
                count++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    private fun migrateLocked(): MigrationResult {
        if (context.getDatabasePath(ScheduleDbHelper.DATABASE_NAME).exists()) {
            return MigrationResult(0, emptyList())
        }

        val sources = candidatePaths()
            .filter { it.isFile && !it.name.endsWith(BACKUP_SUFFIX) }
            .distinctBy { it.absolutePath }
        if (sources.isEmpty()) return MigrationResult(0, emptyList())

        val due = iso(Instant.ofEpochMilli(clock.now() + INFERRED_DUE_OFFSET_MS))
        val seenContent = mutableSetOf<String>()
        val parsed = sources.mapNotNull { source ->
            val raw = source.readText()
            val backup = File("${source.absolutePath}$BACKUP_SUFFIX")
            if (backup.exists()) {
                if (backup.readText() == raw) return@mapNotNull null
                throw FileAlreadyExistsException(
                    backup.absolutePath,
                    null,
                    "Refusing to overwrite a different legacy memo backup"
                )
            }
            if (!seenContent.add(raw.sha256())) return@mapNotNull null
            source to MemoParser.splitMemos(raw).map { memo -> itemValues(memo, due) }
        }

        var db: SQLiteDatabase? = null
        try {
            db = helper.writableDatabase
            parsed.forEach { (_, items) ->
                db.beginTransaction()
                try {
                    items.forEach { values ->
                        beforeInsert(values)
                        db.insertOrThrow("item", null, values)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        } catch (error: Throwable) {
            db?.close()
            helper.close()
            context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
            throw error
        }

        val backups = mutableListOf<String>()
        sources.forEach { source ->
            val backup = File("${source.absolutePath}$BACKUP_SUFFIX")
            if (backup.exists()) {
                check(backup.isFile) { "Legacy memo backup is not a file: ${backup.absolutePath}" }
                check(source.readText() == backup.readText()) {
                    "Legacy memo backup changed during migration: ${backup.absolutePath}"
                }
            } else {
                rename(source, backup)
            }
            backups += backup.absolutePath
        }
        return MigrationResult(parsed.sumOf { it.second.size }, backups)
    }

    private inline fun <T> withFileLock(block: () -> T): T {
        val lockFile = File(context.applicationContext.filesDir, LOCK_FILE_NAME)
        lockFile.parentFile?.mkdirs()
        RandomAccessFile(lockFile, "rw").use { randomAccessFile ->
            val channel: FileChannel = randomAccessFile.channel
            channel.use {
                val fileLock: FileLock = channel.lock()
                fileLock.use {
                    return block()
                }
            }
        }
    }

    private fun String.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun itemValues(raw: String, due: String): ContentValues {
        val lines = raw.split('\n')
        val content = MemoParser.extractMultiline(lines, MemoParser.FIELD_CONTENT)
        val keyInfo = boundedMultiline(lines, MemoParser.FIELD_KEY_INFO)
        val suggestion = boundedMultiline(lines, MemoParser.FIELD_SUGGESTION)
        val legacyTime = MemoParser.extract(lines, MemoParser.FIELD_TIME)
        return ContentValues().apply {
            putNull("event_id")
            put(
                "type",
                if (MemoParser.extract(lines, MemoParser.FIELD_CATEGORY) == "日程") "schedule" else "memo"
            )
            put("title", MemoParser.extract(lines, MemoParser.FIELD_SUMMARY) ?: UNTITLED)
            put("due", due)
            put("due_inferred", 1)
            put("due_raw", raw)
            put("done", 0)
            put("content", combinedContent(raw, content, keyInfo, suggestion))
            put("source_app", MemoParser.extract(lines, MemoParser.FIELD_SOURCE))
            put("source_sender", MemoParser.extract(lines, MemoParser.FIELD_SENDER))
            put("importance", MemoParser.importance(lines))
            put("ai_created", 0)
            put("created_at", legacyCreatedAt(legacyTime))
        }
    }

    private fun boundedMultiline(lines: List<String>, field: String): String? {
        val start = lines.indexOfFirst { it.startsWith("$field:") }
        if (start < 0) return null
        val nextField = lines.subList(start + 1, lines.size).indexOfFirst { line ->
            FIELD_PREFIXES.any { prefix -> line.startsWith("$prefix:") }
        }.let { if (it < 0) lines.size else start + 1 + it }
        val first = lines[start].substringAfter(':').trim()
        return (listOf(first) + lines.subList(start + 1, nextField))
            .joinToString("\n")
            .trim()
    }

    private fun combinedContent(
        raw: String,
        content: String?,
        keyInfo: String?,
        suggestion: String?
    ): String = buildString {
        content?.let { append("内容:\n").append(it).append("\n\n") }
        keyInfo?.let { append("关键信息:\n").append(it).append("\n\n") }
        suggestion?.let { append("智能建议:\n").append(it).append("\n\n") }
        append("原始记录:\n").append(raw)
    }

    private fun legacyCreatedAt(value: String?): String {
        val instant = try {
            value?.let {
                LocalDateTime.parse(it, LEGACY_TIME_FORMAT).atZone(ZoneId.systemDefault()).toInstant()
            }
        } catch (_: DateTimeParseException) {
            null
        } ?: Instant.ofEpochMilli(clock.now())
        return iso(instant)
    }

    private fun iso(instant: Instant): String = ISO_FORMAT.format(instant)

    private companion object {
        // Serializes migration across every LegacyMemoMigrator instance in this process, so two
        // independently constructed migrators cannot both observe an absent DB and insert twice.
        val PROCESS_LOCK = ReentrantLock()
        // Cross-process advisory lock file (never deleted): guards separate processes from the
        // same DB-exists/insert/rename race that PROCESS_LOCK only covers within one process.
        const val LOCK_FILE_NAME = "legacy_memo_migration.lock"
        val INFERRED_DUE_OFFSET_MS: Long = TimeUnit.DAYS.toMillis(180)
        const val UNTITLED = "未命名备忘"
        const val BACKUP_SUFFIX = ".bak"
        fun atomicRename(from: File, to: File) {
            // Checked before creating the DB; a concurrent conflicting target is an explicit error.
            if (to.exists()) throw FileAlreadyExistsException(to.absolutePath)
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        val FIELD_PREFIXES = listOf(
            MemoParser.FIELD_SOURCE,
            MemoParser.FIELD_SENDER,
            MemoParser.FIELD_CATEGORY,
            MemoParser.FIELD_TIME,
            MemoParser.FIELD_IMPORTANCE,
            MemoParser.FIELD_SUMMARY,
            MemoParser.FIELD_KEY_INFO,
            MemoParser.FIELD_SUGGESTION,
            MemoParser.FIELD_CONTENT
        )
        val LEGACY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val ISO_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneId.of("UTC"))
    }
}
