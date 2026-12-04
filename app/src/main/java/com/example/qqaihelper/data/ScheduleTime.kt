package com.example.qqaihelper.data

import android.database.sqlite.SQLiteDatabase
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Single source of truth for the normalized fixed-width UTC ISO-8601 timestamp
 * used by every schedule.db time column (`yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`).
 *
 * Fixed width means lexical comparison equals chronological comparison, so the
 * effective-set SQL can compare text directly. Epoch milliseconds are only used
 * for computation and cross the boundary here — never stored in the DB.
 */
internal object ScheduleTime {
    private val ISO: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneId.of("UTC"))

    val PATTERN: Regex = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")

    fun iso(millis: Long): String = ISO.format(Instant.ofEpochMilli(millis))

    fun epoch(isoText: String): Long = Instant.from(ISO.parse(isoText)).toEpochMilli()
}

/** Runs [block] in a single SQLite transaction, committing only on success. */
internal inline fun <T> SQLiteDatabase.inTransaction(block: () -> T): T {
    beginTransaction()
    try {
        val result = block()
        setTransactionSuccessful()
        return result
    } finally {
        endTransaction()
    }
}
