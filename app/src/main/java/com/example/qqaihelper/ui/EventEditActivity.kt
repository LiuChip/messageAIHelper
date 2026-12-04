package com.example.qqaihelper.ui

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

class EventEditActivity : AppCompatActivity() {
    private val eventId by lazy {
        if (intent.hasExtra(EXTRA_EVENT_ID)) intent.getLongExtra(EXTRA_EVENT_ID, 0L) else null
    }
    private val viewModel: EventActionsViewModel by viewModels {
        viewModelFactory {
            initializer {
                EventActionsViewModel(HomeActivity.graphFor(this@EventEditActivity), eventId, createSavedStateHandle())
            }
        }
    }
    private var rendering = false
    private var displayedCandidates = emptyList<EventActionsViewModel.Candidate>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_event_edit)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.eventEditRoot)) { view, windowInsets ->
            val padding = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            windowInsets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })
        findViewById<View>(R.id.eventEditClose).setOnClickListener { close() }
        findViewById<View>(R.id.eventEditSave).setOnClickListener { viewModel.save() }
        findViewById<View>(R.id.eventEditStart).setOnClickListener { showDatePicker(isStart = true) }
        findViewById<View>(R.id.eventEditEnd).setOnClickListener { showDatePicker(isStart = false) }
        findViewById<View>(R.id.eventEditArchive).setOnClickListener { viewModel.toggleArchive() }
        findViewById<View>(R.id.eventEditMoveIn).setOnClickListener { viewModel.showMove(EventActionsViewModel.MoveDirection.IN) }
        findViewById<View>(R.id.eventEditMoveOut).setOnClickListener { viewModel.showMove(EventActionsViewModel.MoveDirection.OUT) }
        findViewById<View>(R.id.eventEditApplyMove).setOnClickListener { viewModel.applyMove() }
        findViewById<TextInputEditText>(R.id.eventEditTitle).doAfterTextChanged {
            if (!rendering) viewModel.setTitle(it?.toString().orEmpty())
        }
        val choices = findViewById<ListView>(R.id.eventEditItemChoices)
        choices.setOnItemClickListener { _, _, position, _ ->
            displayedCandidates.getOrNull(position)?.let {
                viewModel.checkCandidate(it.id, choices.isItemChecked(position))
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    if (state.changed) {
                        val changedId = state.savedEventId ?: eventId
                        setResult(RESULT_OK, Intent().apply { changedId?.let { putExtra(EXTRA_EVENT_ID, it) } })
                    }
                    if (state.savedEventId != null) finish() else render(state)
                }
            }
        }
    }

    private fun close() {
        val state = viewModel.state.value
        if (state.working) return
        if (state.moveDirection != null) viewModel.cancelMove() else finish()
    }

    private fun render(state: EventActionsViewModel.State) {
        val editForm = state.moveDirection == null
        val enabled = !state.working
        val draft = state.draft
        findViewById<TextView>(R.id.eventEditHeading).setText(when (state.moveDirection) {
            EventActionsViewModel.MoveDirection.IN -> R.string.event_edit_move_in
            EventActionsViewModel.MoveDirection.OUT -> R.string.event_edit_move_out
            null -> if (eventId == null) R.string.event_edit_new else R.string.event_edit_existing
        })
        findViewById<View>(R.id.eventEditProgress).isVisible = state.loading || state.working
        findViewById<View>(R.id.eventEditClose).isEnabled = enabled
        findViewById<View>(R.id.eventEditForm).isVisible = draft != null && editForm
        findViewById<View>(R.id.eventEditMovePanel).isVisible = !editForm
        findViewById<TextView>(R.id.eventEditError).apply {
            val message = when (state.error) {
                EventActionsViewModel.Error.UNAVAILABLE -> R.string.event_edit_error_unavailable
                EventActionsViewModel.Error.LOAD -> R.string.event_edit_error_load
                EventActionsViewModel.Error.DATE_RANGE -> R.string.event_edit_error_range
                EventActionsViewModel.Error.SAVE -> R.string.event_edit_error_save
                EventActionsViewModel.Error.MOVE -> R.string.event_edit_error_move
                EventActionsViewModel.Error.STATUS -> R.string.event_edit_error_status
                EventActionsViewModel.Error.REMINDER -> R.string.event_edit_reminder_warning
                EventActionsViewModel.Error.TITLE -> null // Rendered on the field.
                null -> null
            }
            isVisible = message != null
            message?.let(::setText)
        }
        if (!editForm) {
            renderCandidates(state)
            return
        }
        if (draft == null) return
        rendering = true
        try {
            findViewById<TextInputEditText>(R.id.eventEditTitle).apply {
                if (text.toString() != draft.title) setText(draft.title)
                isEnabled = enabled
            }
            findViewById<TextInputLayout>(R.id.eventEditTitleField).error =
                getString(R.string.event_edit_error_title).takeIf { state.error == EventActionsViewModel.Error.TITLE }
            findViewById<MaterialButton>(R.id.eventEditStart).apply {
                text = dateText(draft.start, R.string.event_edit_start_value, R.string.event_edit_start_none)
                isEnabled = enabled
            }
            findViewById<MaterialButton>(R.id.eventEditEnd).apply {
                text = dateText(draft.end, R.string.event_edit_end_value, R.string.event_edit_end_none)
                isEnabled = enabled
            }
            findViewById<View>(R.id.eventEditSave).isEnabled = enabled
            findViewById<View>(R.id.eventEditExistingActions).isVisible = eventId != null
            findViewById<TextView>(R.id.eventEditSummary).text = getString(
                R.string.event_edit_summary,
                getString(if (state.archived) R.string.event_edit_archived else R.string.event_edit_active),
                state.itemCount
            )
            findViewById<MaterialButton>(R.id.eventEditArchive).apply {
                isEnabled = enabled
                setText(if (state.archived) R.string.event_edit_unarchive else R.string.event_edit_archive)
            }
            findViewById<View>(R.id.eventEditMoveIn).isEnabled = enabled
            findViewById<View>(R.id.eventEditMoveOut).isEnabled = enabled && state.itemCount > 0
        } finally {
            rendering = false
        }
    }

    private fun renderCandidates(state: EventActionsViewModel.State) {
        val choices = findViewById<ListView>(R.id.eventEditItemChoices)
        if (displayedCandidates != state.candidates) {
            displayedCandidates = state.candidates
            val labels = displayedCandidates.map { item ->
                if (state.moveDirection == EventActionsViewModel.MoveDirection.OUT) item.title else getString(
                    R.string.event_edit_candidate,
                    item.title,
                    item.sourceTitle ?: getString(R.string.event_edit_uncategorized)
                )
            }
            choices.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, labels)
        }
        displayedCandidates.forEachIndexed { index, item ->
            choices.setItemChecked(index, item.id in state.selected)
        }
        choices.isEnabled = !state.working
        findViewById<View>(R.id.eventEditNoCandidates).isVisible = state.candidates.isEmpty()
        findViewById<View>(R.id.eventEditApplyMove).isEnabled = !state.working && state.selected.isNotEmpty()
    }

    private fun dateText(time: Long?, valueString: Int, emptyString: Int): String {
        if (time == null) return getString(emptyString)
        val formatted = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
        return getString(valueString, formatted)
    }

    private fun showDatePicker(isStart: Boolean) {
        val state = viewModel.state.value
        val draft = state.draft ?: return
        if (state.working || !canShowPicker()) return
        EventEditDateDialog.create(isStart, if (isStart) draft.start else draft.end)
            .showNow(supportFragmentManager, DATE_PICKER)
    }

    internal fun pickTime(isStart: Boolean, date: LocalDate, initial: Long) {
        if (supportFragmentManager.isStateSaved || supportFragmentManager.findFragmentByTag(TIME_PICKER) != null) return
        EventEditTimeDialog.create(isStart, date, initial).show(supportFragmentManager, TIME_PICKER)
    }

    internal fun setTime(isStart: Boolean, time: Long?) {
        if (isStart) viewModel.setStart(time) else viewModel.setEnd(time)
    }

    private fun canShowPicker(): Boolean = !supportFragmentManager.isStateSaved &&
        supportFragmentManager.findFragmentByTag(DATE_PICKER) == null &&
        supportFragmentManager.findFragmentByTag(TIME_PICKER) == null

    companion object {
        const val EXTRA_EVENT_ID = "event_id"
        private const val DATE_PICKER = "event_edit_date"
        private const val TIME_PICKER = "event_edit_time"

        /** Omit [eventId] to create a new, empty event. */
        fun newIntent(context: Context, eventId: Long? = null): Intent =
            Intent(context, EventEditActivity::class.java).apply { eventId?.let { putExtra(EXTRA_EVENT_ID, it) } }
    }
}

class EventEditDateDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val isStart = args.getBoolean("start")
        val initialMillis = args.getLong("initial")
        val initial = Instant.ofEpochMilli(initialMillis).atZone(ZoneId.systemDefault())
        return DatePickerDialog(requireContext(), { _, year, month, day ->
            (activity as? EventEditActivity)?.pickTime(isStart, LocalDate.of(year, month + 1, day), initialMillis)
        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).apply {
            if (args.getBoolean("has_value")) {
                setButton(DialogInterface.BUTTON_NEUTRAL, getString(R.string.event_edit_clear_date)) { _, _ ->
                    (activity as? EventEditActivity)?.setTime(isStart, null)
                }
            }
        }
    }

    companion object {
        internal fun create(isStart: Boolean, current: Long?) = EventEditDateDialog().apply {
            arguments = Bundle().apply {
                putBoolean("start", isStart)
                putLong("initial", current ?: System.currentTimeMillis())
                putBoolean("has_value", current != null)
            }
        }
    }
}

class EventEditTimeDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val isStart = args.getBoolean("start")
        val date = LocalDate.ofEpochDay(args.getLong("date"))
        val zone = ZoneId.systemDefault()
        val initial = Instant.ofEpochMilli(args.getLong("initial")).atZone(zone)
        return TimePickerDialog(requireContext(), { _, hour, minute ->
            val time = date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
            (activity as? EventEditActivity)?.setTime(isStart, time)
        }, initial.hour, initial.minute, DateFormat.is24HourFormat(requireContext()))
    }

    companion object {
        internal fun create(isStart: Boolean, date: LocalDate, initial: Long) = EventEditTimeDialog().apply {
            arguments = Bundle().apply {
                putBoolean("start", isStart)
                putLong("date", date.toEpochDay())
                putLong("initial", initial)
            }
        }
    }
}
