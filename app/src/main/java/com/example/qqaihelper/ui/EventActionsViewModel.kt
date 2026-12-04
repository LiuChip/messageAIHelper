package com.example.qqaihelper.ui

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.qqaihelper.AppLogger
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.ScheduleTime
import com.example.qqaihelper.reminder.ReminderScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object MoveRestore {
    fun readDirection(value: String?): EventActionsViewModel.MoveDirection? =
        value?.let { runCatching { EventActionsViewModel.MoveDirection.valueOf(it) }.getOrNull() }

    fun write(
        savedState: SavedStateHandle,
        direction: EventActionsViewModel.MoveDirection?,
        selected: Set<Long>
    ) {
        savedState["event_move_direction"] = direction?.name
        savedState["event_move_selection"] = selected.toLongArray()
    }
}

class EventActionsViewModel(
    private val graph: AppGraph,
    private val eventId: Long?,
    private val savedState: SavedStateHandle
) : ViewModel() {
    data class Draft(val title: String = "", val start: Long? = null, val end: Long? = null)
    data class Candidate(val id: Long, val title: String, val sourceTitle: String?, val sourceEventId: Long?)
    enum class MoveDirection { IN, OUT }
    enum class Error { UNAVAILABLE, LOAD, TITLE, DATE_RANGE, SAVE, MOVE, STATUS, REMINDER }

    data class State(
        val draft: Draft? = null,
        val archived: Boolean = false,
        val itemCount: Int = 0,
        val moveDirection: MoveDirection? = null,
        val candidates: List<Candidate> = emptyList(),
        val selected: Set<Long> = emptySet(),
        val loading: Boolean = true,
        val working: Boolean = false,
        val error: Error? = null,
        val changed: Boolean = false,
        val savedEventId: Long? = null,
        val reminderFailed: Boolean = false
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    init {
        val draft = savedState.get<Bundle>(DRAFT)?.let {
            Draft(it.getString("title").orEmpty(), it.nullableLong("start"), it.nullableLong("end"))
        }
        val direction = MoveRestore.readDirection(savedState.get<String>(DIRECTION))
        val selection = savedState.get<LongArray>(SELECTION)?.toSet().orEmpty()
        val changed = savedState.get<Boolean>(CHANGED) == true
        viewModelScope.launch {
            mutableState.value = try {
                withContext(Dispatchers.IO) {
                    val currentId = eventId
                    if (currentId == null) {
                        State(draft = draft ?: Draft(), loading = false)
                    } else {
                        val event = graph.events.get(currentId)
                        val summary = graph.events.getSummary(currentId)
                        if (event == null || summary == null) {
                            State(loading = false, error = Error.UNAVAILABLE, changed = changed)
                        } else {
                            val available = direction?.let { candidates(it, currentId) }.orEmpty()
                            State(
                                draft = draft ?: Draft(event.title, event.startAt?.let(ScheduleTime::epoch),
                                    event.endAt?.let(ScheduleTime::epoch)),
                                archived = summary.status == "archived", itemCount = summary.itemCount,
                                moveDirection = direction, candidates = available,
                                selected = available.map { it.id }.toSet().intersect(selection),
                                loading = false, changed = changed
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                State(loading = false, error = Error.LOAD, changed = changed)
            }
        }
    }

    fun setTitle(title: String) = edit { copy(title = title) }
    fun setStart(time: Long?) = edit { copy(start = time) }
    fun setEnd(time: Long?) = edit { copy(end = time) }

    fun save() {
        val current = mutableState.value
        val draft = current.draft ?: return
        if (current.working || current.savedEventId != null || current.moveDirection != null) return
        val error = when {
            draft.title.isBlank() -> Error.TITLE
            draft.start != null && draft.end != null && draft.end < draft.start -> Error.DATE_RANGE
            else -> null
        }
        if (error != null) {
            mutableState.value = current.copy(error = error)
            return
        }
        runAction(current, Error.SAVE) {
            val now = graph.clock.now()
            val id = if (eventId == null) {
                graph.events.createManual(draft.title, draft.start, draft.end, now)
            } else {
                graph.events.updateDetails(eventId, draft.title, draft.start, draft.end, now)
                eventId
            }
            current.copy(savedEventId = id, changed = true, error = null)
        }
    }

    fun toggleArchive() {
        val current = mutableState.value
        val id = eventId ?: return
        if (current.working || current.draft == null || current.moveDirection != null) return
        runAction(current, Error.STATUS) {
            val now = graph.clock.now()
            val taskIds = graph.events.setArchived(id, archived = !current.archived, now = now)
            val reminderScheduler = ReminderScheduler(graph.appContextValue)
            var reminderFailed = false
            for (itemId in taskIds) {
                try {
                    reminderScheduler.reconcile(itemId)
                } catch (error: Exception) {
                    reminderFailed = true
                    AppLogger.e("事件状态已提交，提醒 $itemId 同步失败: ${error.javaClass.simpleName}")
                }
            }
            if (reminderFailed) AppLogger.e("事件状态已提交，部分提醒同步失败: $id")
            current.copy(
                archived = !current.archived, changed = true,
                error = if (reminderFailed) Error.REMINDER else null, reminderFailed = reminderFailed
            )
        }
    }

    fun showMove(direction: MoveDirection) {
        val current = mutableState.value
        val id = eventId ?: return
        if (current.working || current.draft == null || current.moveDirection != null) return
        runAction(current, Error.LOAD) {
            current.copy(moveDirection = direction, candidates = candidates(direction, id), error = null)
        }
    }

    fun checkCandidate(itemId: Long, checked: Boolean) {
        val current = mutableState.value
        if (current.working || current.moveDirection == null || current.candidates.none { it.id == itemId }) return
        publish(current.copy(selected = if (checked) current.selected + itemId else current.selected - itemId))
    }

    fun cancelMove() {
        val current = mutableState.value
        if (current.working) return
        publish(current.closeMove().copy(error = null))
    }

    fun applyMove() {
        val current = mutableState.value
        val id = eventId ?: return
        val direction = current.moveDirection ?: return
        if (current.working || current.selected.isEmpty()) return
        runAction(current, Error.MOVE) {
            val destination = if (direction == MoveDirection.IN) id else null
            val moved = try {
                val sources = current.candidates.filter { it.id in current.selected }.associate { it.id to it.sourceEventId }
                graph.events.moveSelectedItems(sources, destination, graph.clock.now())
            } catch (_: IllegalStateException) {
                // A selected row may have been removed elsewhere; reload the choices and
                // leave it to the user to confirm a new batch instead of silently skipping it.
                val available = candidates(direction, id)
                return@runAction current.copy(
                    candidates = available,
                    selected = available.map { it.id }.toSet().intersect(current.selected),
                    error = Error.MOVE
                )
            }
            val scheduler = ReminderScheduler(graph.appContextValue)
            var reminderFailed = false
            for (itemId in moved.reminderItemIds) {
                try {
                    scheduler.reconcile(itemId)
                } catch (error: Exception) {
                    reminderFailed = true
                    AppLogger.e("事件移动已提交，提醒 $itemId 同步失败: ${error.javaClass.simpleName}")
                }
            }
            val summary = graph.events.getSummary(id)
            current.closeMove().copy(
                archived = summary?.status == "archived", itemCount = summary?.itemCount ?: 0,
                changed = true, error = if (reminderFailed) Error.REMINDER else null,
                reminderFailed = reminderFailed
            )
        }
    }

    private fun edit(update: Draft.() -> Draft) {
        val current = mutableState.value
        if (current.working || current.savedEventId != null) return
        val updated = current.draft?.update() ?: return
        if (current.draft == updated) return
        savedState[DRAFT] = Bundle().apply {
            putString("title", updated.title)
            updated.start?.let { putLong("start", it) }
            updated.end?.let { putLong("end", it) }
        }
        mutableState.value = current.copy(draft = updated, error = null)
    }

    private fun candidates(direction: MoveDirection, id: Long): List<Candidate> {
        return graph.events.moveCandidates(id, movingIn = direction == MoveDirection.IN).map {
            Candidate(it.id, it.title, it.sourceTitle, it.sourceEventId)
        }
    }

    private fun runAction(current: State, fallback: Error, action: () -> State) {
        mutableState.value = current.copy(working = true, error = null)
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current.copy(error = fallback)
            }
            publish(result.copy(working = false))
        }
    }

    private fun publish(state: State) {
        MoveRestore.write(savedState, state.moveDirection, state.selected)
        savedState[CHANGED] = state.changed
        mutableState.value = state
    }

    private fun State.closeMove() = copy(moveDirection = null, candidates = emptyList(), selected = emptySet())
    private fun Bundle.nullableLong(key: String) = if (containsKey(key)) getLong(key) else null

    companion object {
        private const val DRAFT = "event_draft"
        private const val DIRECTION = "event_move_direction"
        private const val SELECTION = "event_move_selection"
        private const val CHANGED = "event_changed"
    }
}
