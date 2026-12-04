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
import kotlinx.coroutines.launch

data class ScheduleUiState(
    val events: List<EventGroup> = emptyList(),
    val todayAudit: TodayAudit = TodayAudit(),
    val isEmpty: Boolean = true,
    val searchQuery: String = "",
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

    fun loadSchedule() {
        viewModelScope.launch(Dispatchers.IO) {
            val now = graph.clock.now()
            val items = graph.items.queryEffective(now)
            val query = _uiState.value?.searchQuery.orEmpty()
            val groups = graph.events.listWithSummary().map { summary ->
                val event = graph.events.get(summary.id)
                group(
                    event = event,
                    items = items.filter { it.eventId == summary.id },
                    scheduleCount = summary.scheduleCount,
                    taskCount = summary.taskCount,
                    taskDoneCount = summary.taskDone
                )
            }.toMutableList()
            val uncategorized = items.filter { it.eventId == null }
            if (uncategorized.isNotEmpty()) {
                groups += group(event = null, items = uncategorized)
            }
            publish(groups, loadTodayAudit(now), query)
        }
    }

    fun search(query: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val now = graph.clock.now()
            val items = graph.items.queryEffective(now)
            val groups = graph.events.listWithSummary().map { summary ->
                group(
                    event = graph.events.get(summary.id),
                    items = items.filter { it.eventId == summary.id },
                    scheduleCount = summary.scheduleCount,
                    taskCount = summary.taskCount,
                    taskDoneCount = summary.taskDone
                )
            }.toMutableList()
            val uncategorized = items.filter { it.eventId == null }
            if (uncategorized.isNotEmpty()) groups += group(event = null, items = uncategorized)
            publish(groups, loadTodayAudit(now), query)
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
            loadSchedule()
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

    private fun publish(groups: List<EventGroup>, audit: TodayAudit, query: String) {
        val visibleGroups = if (query.isBlank()) groups else groups.mapNotNull { group ->
            val items = group.items.filter { item ->
                item.title.contains(query, ignoreCase = true) ||
                    item.content?.contains(query, ignoreCase = true) == true
            }
            if (items.isEmpty()) null else group.copy(items = items)
        }
        _uiState.postValue(
            ScheduleUiState(
                events = visibleGroups,
                todayAudit = audit,
                isEmpty = visibleGroups.all { it.items.isEmpty() },
                searchQuery = query,
                loaded = true
            )
        )
    }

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
