package com.example.qqaihelper

import android.content.Context
import android.net.Uri
import com.example.qqaihelper.data.SqliteBackup
import com.example.qqaihelper.reminder.ReminderRecoveryWorker
import java.util.zip.ZipInputStream

/** SAF adapters for validated SQLite backup and explicit legacy memo import. */
object DataImporter {
    fun restoreSqliteBackup(context: Context, sourceUri: Uri): Boolean = try {
        val graph = HomeActivity.graphFor(context)
        requireNotNull(context.contentResolver.openInputStream(sourceUri)).use { input ->
            SqliteBackup(context, graph.helper) {
                try {
                    ReminderRecoveryWorker.enqueueIfPending(context, graph.helper)
                } catch (error: Exception) {
                    AppLogger.e("还原后提醒恢复调度失败: ${error.javaClass.simpleName}")
                }
                ReminderRecoveryWorker.drain(context, graph.helper)
            }.restore(input)
        }
        true
    } catch (error: Exception) {
        AppLogger.e("备份还原失败: ${error.javaClass.simpleName}")
        false
    }

    fun importLegacyMemos(context: Context, sourceUri: Uri): Boolean = try {
        val text = requireNotNull(context.contentResolver.openInputStream(sourceUri)).buffered().use { input ->
            input.mark(4)
            val isZip = input.read() == 'P'.code && input.read() == 'K'.code
            input.reset()
            if (isZip) readLegacyZip(input) else readLegacyText(input)
        }
        require(MemoParser.splitMemos(text).any { memo ->
            val lines = memo.lines()
            MemoParser.extract(lines, MemoParser.FIELD_SUMMARY) != null ||
                MemoParser.extract(lines, MemoParser.FIELD_CONTENT) != null
        })
        val graph = HomeActivity.graphFor(context)
        com.example.qqaihelper.data.LegacyMemoMigrator(context, graph.helper, graph.clock).importText(text)
        true
    } catch (error: Exception) {
        AppLogger.e("旧备忘导入失败: ${error.javaClass.simpleName}")
        false
    }

    private fun readLegacyZip(input: java.io.InputStream): String {
        ZipInputStream(input).use { zip ->
            var memo: String? = null
            var entries = 0
            val seenEntries = mutableSetOf<String>()
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= MAX_LEGACY_ENTRIES) { "Too many legacy backup entries" }
                require(!entry.isDirectory)
                require(seenEntries.add(entry.name)) { "Duplicate legacy backup entry" }
                when (entry.name) {
                    "memo_list.txt" -> {
                        require(memo == null) { "Duplicate legacy memo entry" }
                        memo = readLegacyText(zip)
                    }
                    "prefs.json" -> drainBounded(zip)
                    else -> error("Unrecognized legacy backup entry")
                }
                zip.closeEntry()
            }
            return memo ?: error("Missing legacy memo entry")
        }
    }

    private fun readLegacyText(input: java.io.InputStream): String =
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(readBounded(input))).toString()

    private fun drainBounded(input: java.io.InputStream) {
        readBounded(input)
    }

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val buffer = ByteArray(8192)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            require(output.size() + size <= MAX_LEGACY_ENTRY_BYTES) { "Legacy memo input is too large" }
            output.write(buffer, 0, size)
        }
        return output.toByteArray()
    }

    private const val MAX_LEGACY_ENTRIES = 8
    private const val MAX_LEGACY_ENTRY_BYTES = 16 * 1024 * 1024

}
