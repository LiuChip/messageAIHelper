package com.example.qqaihelper.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.qqaihelper.data.AiUndoRepository
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.Event
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleTime
import com.example.qqaihelper.reminder.ReminderScheduler
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ScheduleUiState(
    val events: List<EventGroup> = emptyList(),
    val todayAudit: TodayAudit = TodayAudit(),
    val isEmpty: Boolean = true,
    val searchQuery: String = "",
    val searchResults: List<Item>? = null,
    val hasDateFilter: Boolean = false,
    internal val loaded: Boolean = false
)

data class EventGroup(
    val event: Event?,
    val items: List<Item>,
    val scheduleCount: Int,
    val taskCount: Int,
    val taskDoneCount: Int
)

data class TodayAudit(
    val createdCount: Int = 0,
    val ignoredCount: Int = 0,
    val updatedCount: Int = 0
)

/** 一次性撤销结果事件（null 用于清空消费后的事件）。 */
data class UndoEvent(val undoneCount: Int)

class ScheduleViewModel(
    private val graph: AppGraph,
    private val undoRepository: AiUndoRepository? = null,
    private val scheduler: ReminderScheduler? = null
) : ViewModel() {
    private val _uiState = MutableLiveData(ScheduleUiState())
    val uiState: LiveData<ScheduleUiState> = _uiState
    private val _undoEvent = MutableLiveData<UndoEvent?>()
    val undoEvent: LiveData<UndoEvent?> = _undoEvent

    private var readJob: Job? = null
    private var query = ""
    private var from: Long? = null
    private var until: Long? = null

    fun loadSchedule() = reload(debounce = false)

    fun search(text: String) {
        query = text
        reload(debounce = true)
    }

    fun filterDates(start: Long?, endExclusive: Long?) {
        from = start
        until = endExclusive
        reload(debounce = false)
    }

    private fun reload(debounce: Boolean) {
        readJob?.cancel()
        val text = query
        val start = from
        val end = until
        readJob = viewModelScope.launch {
            if (debounce) delay(300)
            _uiState.value = withContext(Dispatchers.IO) {
                val now = graph.clock.now()
                val searching = text.isNotBlank() || start != null || end != null
                val results = if (searching) graph.items.search(text, start, end) else null
                val groups = if (searching) emptyList() else loadGroups(now)
                ScheduleUiState(
                    events = groups,
                    todayAudit = loadTodayAudit(now),
                    isEmpty = results?.isEmpty() ?: groups.all { it.items.isEmpty() },
                    searchQuery = text,
                    searchResults = results,
                    hasDateFilter = start != null || end != null,
                    loaded = true
                )
            }
        }
    }

    private fun loadGroups(now: Long): List<EventGroup> {
        val itemsByEvent = graph.items.queryEffective(now).groupBy { it.eventId }
        return buildList {
            graph.events.listWithSummary().forEach { summary ->
                add(group(
                    event = graph.events.get(summary.id),
                    items = itemsByEvent[summary.id].orEmpty(),
                    scheduleCount = summary.scheduleCount,
                    taskCount = summary.taskCount,
                    taskDoneCount = summary.taskDone
                ))
            }
            itemsByEvent[null]?.let { add(group(event = null, items = it)) }
        }
    }

    fun setDone(id: Long, done: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            graph.items.setDone(id, done, graph.clock.now())
            graph.items.get(id)?.let { scheduler?.sync(it) }
        }
    }

    /** 一键撤销最近一批 AI 写入；结果作为一次性事件回传 UI。 */
    fun undoLatestAiBatch() {
        viewModelScope.launch(Dispatchers.IO) {
            val undone = undoRepository?.undoLatestBatch() ?: 0
            _undoEvent.postValue(UndoEvent(undone))
            withContext(Dispatchers.Main) { loadSchedule() }
        }
    }

    /** 消费后清空一次性事件，避免旋转重放 Snackbar。 */
    fun consumeUndoEvent() {
        _undoEvent.postValue(null)
    }

    private fun group(
        event: Event?,
        items: List<Item>,
        scheduleCount: Int? = null,
        taskCount: Int? = null,
        taskDoneCount: Int? = null
    ) = EventGroup(
        event = event,
        items = items,
        scheduleCount = scheduleCount ?: items.count { it.type == ItemType.SCHEDULE },
        taskCount = taskCount ?: items.count { it.type == ItemType.TASK },
        taskDoneCount = taskDoneCount ?: items.count { it.type == ItemType.TASK && it.done }
    )

    private fun loadTodayAudit(now: Long): TodayAudit {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val start = ScheduleTime.iso(today.atStartOfDay(zone).toInstant().toEpochMilli())
        val end = ScheduleTime.iso(today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        val counts = mutableMapOf("ai_create" to 0, "ai_ignore" to 0, "ai_update" to 0)
        graph.helper.readableDatabase.rawQuery(
            "SELECT action, COUNT(*) FROM audit_log " +
                "WHERE created_at >= ? AND created_at < ? " +
                "AND action IN ('ai_create','ai_ignore','ai_update') GROUP BY action",
            arrayOf(start, end)
        ).use { cursor ->
            while (cursor.moveToNext()) counts[cursor.getString(0)] = cursor.getInt(1)
        }
        return TodayAudit(
            createdCount = counts.getValue("ai_create"),
            ignoredCount = counts.getValue("ai_ignore"),
            updatedCount = counts.getValue("ai_update")
        )
    }
}
