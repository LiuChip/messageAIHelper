package com.example.qqaihelper.data

interface Clock {
    fun now(): Long
}

enum class ItemType { SCHEDULE, TASK, MEMO }
enum class InputSource { NOTIFICATION, TEXT, DOCUMENT }
enum class Action { CREATE, UPDATE, IGNORE }

data class Decision(
    val action: Action,
    val targetEventId: Long?,
    val confidence: Double,
    val reason: String,
    val title: String?,
    val dueText: String?,
    val type: ItemType?,
    val content: String?,
    val dueRaw: String?
)

data class AnalysisRequest(
    val source: InputSource,
    val rawContent: String,
    val sourceApp: String?,
    val sourceSender: String?,
    val documentUri: String?
)

data class AnalysisResult(
    val decision: Decision,
    val itemIds: List<Long>,
    val draftId: Long?
)

data class Event(
    val id: Long,
    val title: String,
    val category: String?,
    val status: String,
    val startAt: String?,
    val endAt: String?,
    val mergedFrom: String?,
    val createdAt: String,
    val updatedAt: String?
)

data class Item(
    val id: Long,
    val eventId: Long?,
    val type: ItemType,
    val title: String,
    val due: String,
    val dueInferred: Boolean,
    val dueRaw: String?,
    val nextOccurrence: String?,
    val rrule: String?,
    val done: Boolean,
    val content: String?,
    val sourceItems: String?,
    val mergedInto: Long?,
    val deletedAt: String?,
    val sourceApp: String?,
    val sourceSender: String?,
    val importance: String?,
    val aiCreated: Boolean,
    val createdAt: String,
    val updatedAt: String?,
    val calendarEventId: Long?
)
