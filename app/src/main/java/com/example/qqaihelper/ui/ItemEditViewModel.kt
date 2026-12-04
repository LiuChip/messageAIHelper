package com.example.qqaihelper.ui

import android.database.sqlite.SQLiteConstraintException
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.data.EventSummary
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.RecurrenceCalculator
import com.example.qqaihelper.data.ScheduleTime
import com.example.qqaihelper.reminder.ReminderScheduler
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ItemEditViewModel(
    private val graph: AppGraph,
    private val itemId: Long,
    private val savedState: SavedStateHandle,
    private val zone: ZoneId = ZoneId.systemDefault()
) : ViewModel() {
    data class Draft(
        val title: String,
        val type: ItemType,
        val due: Long?,
        val dueInferred: Boolean,
        val eventId: Long?,
        val content: String
    )

    data class State(
        val draft: Draft? = null,
        val events: List<EventSummary> = emptyList(),
        val dueRaw: String? = null,
        val error: Error? = null,
        val saving: Boolean = false,
        val saved: Boolean = false,
        val reminderFailed: Boolean = false
    )

    enum class Error { UNAVAILABLE, LOAD, TITLE, DUE, EVENT, CONFLICT, RECURRENCE, SAVE }
    enum class Shortcut { TODAY, TOMORROW, WEEK, MONTH, SIX_MONTHS }

    private val scheduler = ReminderScheduler(graph.appContextValue)
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    val item = graph.items.get(itemId)
                    if (item == null || item.deletedAt != null || item.mergedInto != null) {
                        State(error = Error.UNAVAILABLE)
                    } else {
                        State(item.toDraft(), graph.events.listWithSummary(), item.dueRaw)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                State(error = Error.LOAD)
            }
            val restoredDraft = savedState.get<Bundle>(DRAFT_KEY)?.toDraft()
            loaded.draft?.let { baseline ->
                if (restoredDraft == null || !savedState.contains(BASELINE_KEY)) {
                    savedState[BASELINE_KEY] = baseline.toBundle()
                }
            }
            mutableState.value = loaded.copy(draft = loaded.draft?.let { restoredDraft ?: it })
        }
    }

    fun setTitle(title: String) = change { copy(title = title) }
    fun setType(type: ItemType) = change { copy(type = type) }
    fun setEvent(eventId: Long?) = change { copy(eventId = eventId) }
    fun setContent(content: String) = change { copy(content = content) }
    fun setDue(due: Long?) = change { copy(due = due, dueInferred = false) }

    fun applyShortcut(shortcut: Shortcut) {
        val today = Instant.ofEpochMilli(graph.clock.now()).atZone(zone).toLocalDate()
        val date = when (shortcut) {
            Shortcut.TODAY -> today
            Shortcut.TOMORROW -> today.plusDays(1)
            Shortcut.WEEK -> today.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
            Shortcut.MONTH -> today.plusMonths(1)
            Shortcut.SIX_MONTHS -> today.plusDays(180)
        }
        setDue(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1)
    }

    fun save() {
        val current = mutableState.value
        val draft = current.draft ?: return
        if (current.saving || current.saved) return
        val baseline = requireNotNull(savedState.get<Bundle>(BASELINE_KEY)).toDraft()
        if (draft.title.isBlank() || draft.due == null) {
            mutableState.value = current.copy(error = if (draft.title.isBlank()) Error.TITLE else Error.DUE)
            return
        }
        mutableState.value = current.copy(saving = true, error = null)
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val now = graph.clock.now()
                    // Read the latest row and write in the same transaction so hidden fields
                    // changed while the editor was open are not overwritten from a stale copy.
                    val affectedEventIds = graph.items.editAvailable(itemId, now) { item ->
                        val latest = item.toDraft()
                        val mergedTitle = merge(baseline.title, if (draft.title == baseline.title) draft.title else draft.title.trim(), latest.title)
                        val mergedType = merge(baseline.type, draft.type, latest.type)
                        val mergedEvent = merge(baseline.eventId, draft.eventId, latest.eventId)
                        val mergedContent = merge(baseline.content, draft.content, latest.content)
                        val (due, inferred) = merge(
                            baseline.due to baseline.dueInferred, draft.due to draft.dueInferred,
                            latest.due to latest.dueInferred
                        )
                        val newDue = ScheduleTime.iso(requireNotNull(due))
                        val next = if (newDue != item.due) {
                            item.rrule?.let { rule ->
                                val occurrence = try {
                                    RecurrenceCalculator.next(now - 1, due, rule, zone)
                                } catch (_: IllegalArgumentException) {
                                    null
                                } ?: throw EditRejected(Error.RECURRENCE)
                                ScheduleTime.iso(occurrence)
                            }
                        } else item.nextOccurrence
                        item.copy(
                            title = mergedTitle, type = mergedType, eventId = mergedEvent,
                            content = if (item.content.orEmpty() == mergedContent) item.content else mergedContent.ifEmpty { null },
                            due = newDue, dueInferred = inferred, nextOccurrence = next
                        )
                    } ?: return@withContext current.copy(error = Error.UNAVAILABLE)
                    // There is no suspension between commit and this IPC. A lifecycle change
                    // cannot leave an already committed edit waiting for the UI to sync it.
                    val reminderFailed = try {
                        scheduler.reconcile(itemId)
                        affectedEventIds.forEach(scheduler::reconcileEvent)
                        false
                    } catch (_: RuntimeException) {
                        true
                    }
                    current.copy(saved = true, reminderFailed = reminderFailed, error = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EditRejected) {
                current.copy(error = e.error)
            } catch (_: SQLiteConstraintException) {
                current.copy(error = Error.EVENT)
            } catch (_: Exception) {
                current.copy(error = Error.SAVE)
            }
            mutableState.value = result
        }
    }

    private fun change(transform: Draft.() -> Draft) {
        val current = mutableState.value
        if (current.saving || current.saved) return
        val updated = current.draft?.transform() ?: return
        if (updated == current.draft) return
        savedState[DRAFT_KEY] = updated.toBundle()
        mutableState.value = current.copy(draft = updated, error = null)
    }

    private fun <T> merge(baseline: T, draft: T, latest: T): T = when {
        draft == baseline -> latest
        latest == baseline || latest == draft -> draft
        else -> throw EditRejected(Error.CONFLICT)
    }

    private fun Item.toDraft() = Draft(title, type, ScheduleTime.epoch(due), dueInferred, eventId, content.orEmpty())

    private fun Draft.toBundle() = Bundle().apply {
        putString("title", title)
        putString("type", type.name)
        due?.let { putLong("due", it) }
        putBoolean("inferred", dueInferred)
        eventId?.let { putLong("event", it) }
        putString("content", content)
    }

    private class EditRejected(val error: Error) : Exception()

    private fun Bundle.toDraft() = Draft(
        title = getString("title").orEmpty(),
        type = ItemType.valueOf(requireNotNull(getString("type"))),
        due = getLong("due").takeIf { containsKey("due") },
        dueInferred = getBoolean("inferred"),
        eventId = getLong("event").takeIf { containsKey("event") },
        content = getString("content").orEmpty()
    )

    private companion object {
        const val DRAFT_KEY = "item_edit_draft"
        const val BASELINE_KEY = "item_edit_baseline"
    }
}
