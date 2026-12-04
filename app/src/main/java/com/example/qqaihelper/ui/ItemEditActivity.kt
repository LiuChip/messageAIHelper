package com.example.qqaihelper.ui

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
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
import com.example.qqaihelper.data.ItemType
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date
import kotlinx.coroutines.launch

class ItemEditActivity : AppCompatActivity() {
    private val zone = ZoneId.systemDefault()
    private val itemId by lazy { intent.getLongExtra(EXTRA_ITEM_ID, 0) }
    private val viewModel: ItemEditViewModel by viewModels {
        viewModelFactory {
            initializer { ItemEditViewModel(HomeActivity.graphFor(this@ItemEditActivity), itemId, createSavedStateHandle(), zone) }
        }
    }

    private var rendering = false
    private var openConfirmationOnLoad = false
    private var eventChoices = emptyList<Pair<Long?, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openConfirmationOnLoad = savedInstanceState?.getBoolean(OPEN_CONFIRMATION)
            ?: intent.getBooleanExtra(EXTRA_CONFIRM_INFERRED, false)
        enableEdgeToEdge()
        setContentView(R.layout.activity_item_edit)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.itemEditScroll)) { view, windowInsets ->
            val padding = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            windowInsets
        }

        val back = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = Unit
        }
        onBackPressedDispatcher.addCallback(this, back)
        findViewById<View>(R.id.itemEditClose).setOnClickListener { if (!viewModel.state.value.saving) finish() }
        findViewById<View>(R.id.itemEditSave).setOnClickListener { viewModel.save() }
        findViewById<View>(R.id.itemEditDate).setOnClickListener { showPicker(ItemEditPickerDialog.DATE) }
        findViewById<View>(R.id.itemEditTime).setOnClickListener { showPicker(ItemEditPickerDialog.TIME) }
        findViewById<View>(R.id.itemEditConfirmDue).setOnClickListener { showPicker(ItemEditPickerDialog.SHORTCUT) }
        findViewById<TextInputEditText>(R.id.itemEditTitle).doAfterTextChanged {
            if (!rendering) viewModel.setTitle(it?.toString().orEmpty())
        }
        findViewById<TextInputEditText>(R.id.itemEditContent).doAfterTextChanged {
            if (!rendering) viewModel.setContent(it?.toString().orEmpty())
        }
        findViewById<RadioGroup>(R.id.itemEditType).setOnCheckedChangeListener { _, checkedId ->
            if (!rendering) when (checkedId) {
                R.id.itemEditSchedule -> viewModel.setType(ItemType.SCHEDULE)
                R.id.itemEditTask -> viewModel.setType(ItemType.TASK)
                R.id.itemEditMemo -> viewModel.setType(ItemType.MEMO)
            }
        }
        findViewById<Spinner>(R.id.itemEditEvent).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (!rendering) eventChoices.getOrNull(position)?.let { viewModel.setEvent(it.first) }
            }
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    back.isEnabled = state.saving
                    if (state.saved) {
                        if (state.reminderFailed) {
                            Toast.makeText(this@ItemEditActivity, R.string.item_edit_reminder_failed, Toast.LENGTH_LONG).show()
                        }
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_ITEM_ID, itemId))
                        finish()
                    } else {
                        render(state)
                        if (openConfirmationOnLoad && state.draft != null) {
                            openConfirmationOnLoad = false
                            if (state.draft.dueInferred) showPicker(ItemEditPickerDialog.SHORTCUT)
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(OPEN_CONFIRMATION, openConfirmationOnLoad)
        super.onSaveInstanceState(outState)
    }

    private fun render(state: ItemEditViewModel.State) {
        val draft = state.draft
        findViewById<View>(R.id.itemEditForm).isVisible = draft != null
        findViewById<View>(R.id.itemEditClose).isEnabled = !state.saving
        val message = when (state.error) {
            ItemEditViewModel.Error.UNAVAILABLE -> R.string.item_edit_unavailable
            ItemEditViewModel.Error.LOAD -> R.string.item_edit_load_failed
            ItemEditViewModel.Error.DUE -> R.string.item_edit_due_required
            ItemEditViewModel.Error.EVENT -> R.string.item_edit_event_invalid
            ItemEditViewModel.Error.CONFLICT -> R.string.item_edit_conflict
            ItemEditViewModel.Error.RECURRENCE -> R.string.item_edit_recurrence_invalid
            ItemEditViewModel.Error.SAVE -> R.string.item_edit_save_failed
            else -> R.string.item_edit_loading.takeIf { draft == null }
        }
        findViewById<TextView>(R.id.itemEditStatus).apply {
            isVisible = message != null
            message?.let(::setText)
        }
        if (draft == null) return

        rendering = true
        try {
            val enabled = !state.saving
            findViewById<TextInputLayout>(R.id.itemEditTitleLayout).error =
                getString(R.string.item_edit_title_required).takeIf { state.error == ItemEditViewModel.Error.TITLE }
            findViewById<TextInputEditText>(R.id.itemEditTitle).renderText(draft.title, enabled)
            findViewById<TextInputEditText>(R.id.itemEditContent).renderText(draft.content, enabled)
            val radio = findViewById<RadioGroup>(R.id.itemEditType)
            radio.check(when (draft.type) {
                ItemType.SCHEDULE -> R.id.itemEditSchedule
                ItemType.TASK -> R.id.itemEditTask
                ItemType.MEMO -> R.id.itemEditMemo
            })
            for (i in 0 until radio.childCount) radio.getChildAt(i).isEnabled = enabled
            val due = draft.due?.let(::Date)
            findViewById<MaterialButton>(R.id.itemEditDate).apply {
                isEnabled = enabled
                text = due?.let { DateFormat.getDateFormat(context).format(it) } ?: getString(R.string.item_edit_date)
            }
            findViewById<MaterialButton>(R.id.itemEditTime).apply {
                isEnabled = enabled
                text = due?.let { DateFormat.getTimeFormat(context).format(it) } ?: getString(R.string.item_edit_time)
            }
            findViewById<View>(R.id.itemEditConfirmDue).apply {
                isVisible = draft.dueInferred
                isEnabled = enabled
            }
            findViewById<TextView>(R.id.itemEditDueRaw).apply {
                val raw = state.dueRaw?.takeUnless { it.isBlank() }
                isVisible = raw != null
                raw?.let { text = getString(R.string.item_edit_due_source, it) }
            }
            findViewById<Spinner>(R.id.itemEditEvent).apply {
                isEnabled = enabled
                val choices = listOf(null to getString(R.string.item_edit_uncategorized)) +
                    state.events.map { it.id to it.title }
                if (eventChoices != choices) {
                    eventChoices = choices
                    adapter = ArrayAdapter(this@ItemEditActivity, android.R.layout.simple_spinner_item, choices.map { it.second })
                        .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                }
                val selection = choices.indexOfFirst { it.first == draft.eventId }.coerceAtLeast(0)
                if (selectedItemPosition != selection) setSelection(selection, false)
            }
            findViewById<MaterialButton>(R.id.itemEditSave).apply {
                isEnabled = enabled
                setText(if (enabled) R.string.item_edit_save else R.string.item_edit_saving)
            }
        } finally {
            rendering = false
        }
    }

    private fun TextInputEditText.renderText(value: String, enabled: Boolean) {
        if (text.toString() != value) setText(value)
        isEnabled = enabled
    }

    private fun showPicker(kind: Int) {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(PICKER_TAG) == null) {
            ItemEditPickerDialog.create(kind, viewModel.state.value.draft?.due).showNow(manager, PICKER_TAG)
        }
    }

    internal fun pickDate(date: LocalDate) {
        val time = pickerStart().toLocalTime()
        viewModel.setDue(date.atTime(time).atZone(zone).toInstant().toEpochMilli())
    }

    internal fun pickTime(time: LocalTime) {
        val date = pickerStart().toLocalDate()
        viewModel.setDue(date.atTime(time).atZone(zone).toInstant().toEpochMilli())
    }

    internal fun pickShortcut(shortcut: ItemEditViewModel.Shortcut) = viewModel.applyShortcut(shortcut)

    private fun pickerStart() = Instant.ofEpochMilli(viewModel.state.value.draft?.due ?: System.currentTimeMillis()).atZone(zone)

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        private const val EXTRA_CONFIRM_INFERRED = "confirm_inferred"
        private const val OPEN_CONFIRMATION = "open_confirmation"
        private const val PICKER_TAG = "item_edit_picker"

        fun createIntent(context: Context, itemId: Long, confirmInferred: Boolean = false): Intent =
            Intent(context, ItemEditActivity::class.java)
                .putExtra(EXTRA_ITEM_ID, itemId)
                .putExtra(EXTRA_CONFIRM_INFERRED, confirmInferred)
    }
}

/** DialogFragment restores an open picker when the editor Activity is recreated. */
class ItemEditPickerDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val initial = Instant.ofEpochMilli(requireArguments().getLong("due")).atZone(ZoneId.systemDefault())
        return when (requireArguments().getInt("kind")) {
            DATE -> DatePickerDialog(requireContext(), { _, year, month, day ->
                (activity as? ItemEditActivity)?.pickDate(LocalDate.of(year, month + 1, day))
            }, initial.year, initial.monthValue - 1, initial.dayOfMonth)
            TIME -> TimePickerDialog(requireContext(), { _, hour, minute ->
                (activity as? ItemEditActivity)?.pickTime(LocalTime.of(hour, minute))
            }, initial.hour, initial.minute, DateFormat.is24HourFormat(requireContext()))
            else -> MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.item_edit_confirm_heading)
                .setItems(arrayOf(
                    getString(R.string.item_edit_today), getString(R.string.item_edit_tomorrow),
                    getString(R.string.item_edit_week), getString(R.string.item_edit_month),
                    getString(R.string.item_edit_six_months)
                )) { _, position ->
                    (activity as? ItemEditActivity)?.pickShortcut(ItemEditViewModel.Shortcut.entries[position])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        }
    }

    companion object {
        internal const val DATE = 0
        internal const val TIME = 1
        internal const val SHORTCUT = 2
        internal fun create(kind: Int, due: Long?) = ItemEditPickerDialog().apply {
            arguments = Bundle().apply {
                putInt("kind", kind)
                putLong("due", due ?: System.currentTimeMillis())
            }
        }
    }
}
