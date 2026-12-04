package com.example.qqaihelper

import android.content.Context
import android.net.Uri
import com.example.qqaihelper.data.SqliteBackup
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DataExporter {
    fun export(context: Context, targetUri: Uri): Boolean = try {
        val graph = HomeActivity.graphFor(context)
        requireNotNull(context.contentResolver.openOutputStream(targetUri, "wt")).use { output ->
            SqliteBackup(context, graph.helper).export(output)
        }
        true
    } catch (error: Exception) {
        AppLogger.e("备份导出失败: ${error.javaClass.simpleName}")
        false
    }

    fun suggestFileName(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        return "messageAIHelper_backup_$timestamp.zip"
    }
}
