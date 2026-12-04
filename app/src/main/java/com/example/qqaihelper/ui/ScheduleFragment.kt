package com.example.qqaihelper.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.util.Pair
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.data.AiUndoRepository
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.reminder.ReminderFallbackStore
import com.example.qqaihelper.reminder.ReminderScheduler
import com.google.android.material.button.MaterialButton
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Event-grouped effective schedule, with today's AI audit summary. */
class ScheduleFragment : Fragment() {
    private lateinit var viewModel: ScheduleViewModel
    private lateinit var scheduleAdapter: ScheduleAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = HomeActivity.graphFor(requireContext().applicationContext)
        viewModel = ViewModelProvider(
            this,
            ScheduleViewModelFactory(graph)
        )[ScheduleViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_schedule, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val openItem: (Long, Boolean) -> Unit = { itemId, confirmInferred ->
            startActivity(ItemEditActivity.createIntent(requireContext(), itemId, confirmInferred))
        }
        scheduleAdapter = ScheduleAdapter(viewModel::setDone, openItem) { eventId ->
            startActivity(EventEditActivity.newIntent(requireContext(), eventId))
        }
        view.findViewById<MaterialButton>(R.id.scheduleCreateEvent).setOnClickListener {
            startActivity(EventEditActivity.newIntent(requireContext()))
        }
        val resultsAdapter = ScheduleItemAdapter(viewModel::setDone, openItem)
        val list = view.findViewById<RecyclerView>(R.id.scheduleList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = scheduleAdapter
        }
        val empty = view.findViewById<TextView>(R.id.scheduleEmpty)
        val audit = view.findViewById<TextView>(R.id.todayAudit)
        val clearDates = view.findViewById<MaterialButton>(R.id.scheduleSearchClearDates)
        clearDates.setOnClickListener { viewModel.filterDates(null, null) }
        @Suppress("UNCHECKED_CAST")
        val restoredPicker = childFragmentManager.findFragmentByTag(DATE_PICKER_TAG)
            as? MaterialDatePicker<Pair<Long, Long>>
        restoredPicker?.let(::bindDatePicker)
        view.findViewById<MaterialButton>(R.id.scheduleSearchDates).setOnClickListener {
            if (childFragmentManager.findFragmentByTag(DATE_PICKER_TAG) == null) {
                val picker = MaterialDatePicker.Builder.dateRangePicker()
                    .setTitleText(R.string.schedule_search_dates)
                    .build()
                bindDatePicker(picker)
                picker.showNow(childFragmentManager, DATE_PICKER_TAG)
            }
        }
        viewModel.uiState.observe(viewLifecycleOwner) { state ->
            val results = state.searchResults
            val activeAdapter = if (results == null) scheduleAdapter else resultsAdapter
            if (list.adapter !== activeAdapter) list.adapter = activeAdapter
            if (results == null) scheduleAdapter.submitList(state.events) else resultsAdapter.submitList(results)
            clearDates.visibility = if (state.hasDateFilter) View.VISIBLE else View.GONE
            empty.setText(if (results == null) R.string.schedule_empty else R.string.schedule_search_empty)
            empty.visibility = if (state.isEmpty) View.VISIBLE else View.GONE
            audit.text = getString(
                R.string.schedule_today_audit,
                state.todayAudit.createdCount,
                state.todayAudit.ignoredCount,
                state.todayAudit.updatedCount
            )
        }
        // C1 修复：撤销 AI create / update / downgrade，严格按分析事务归属。
        view.findViewById<MaterialButton>(R.id.scheduleUndoAi).setOnClickListener {
            viewModel.undoLatestAiBatch()
        }
        viewModel.undoEvent.observe(viewLifecycleOwner) { event ->
            if (event != null) {
                Snackbar.make(
                    view,
                    getString(
                        if (event.undoneCount > 0) {
                            R.string.schedule_undo_ai_done
                        } else {
                            R.string.schedule_undo_ai_none
                        },
                        event.undoneCount
                    ),
                    Snackbar.LENGTH_SHORT
                ).show()
                viewModel.consumeUndoEvent()
            }
        }
        view.findViewById<TextInputEditText>(R.id.scheduleSearch).addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    viewModel.search(s?.toString().orEmpty())
                }
            }
        )
    }

    private fun bindDatePicker(picker: MaterialDatePicker<Pair<Long, Long>>) {
        picker.clearOnPositiveButtonClickListeners()
        picker.addOnPositiveButtonClickListener { range ->
            val zone = ZoneId.systemDefault()
            val first = Instant.ofEpochMilli(range.first).atOffset(ZoneOffset.UTC).toLocalDate()
            val last = Instant.ofEpochMilli(range.second).atOffset(ZoneOffset.UTC).toLocalDate()
            viewModel.filterDates(
                first.atStartOfDay(zone).toInstant().toEpochMilli(),
                last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            )
        }
    }

    private companion object {
        const val DATE_PICKER_TAG = "scheduleDateRange"
    }

    override fun onResume() {
        super.onResume()
        viewModel.loadSchedule()
        view?.findViewById<android.widget.TextView>(R.id.reminderFallbackWarning)?.visibility =
            if (ReminderFallbackStore(requireContext()).hasInexactReminder()) View.VISIBLE else View.GONE
    }
}

private class ScheduleViewModelFactory(
    private val graph: AppGraph
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ScheduleViewModel::class.java))
        @Suppress("UNCHECKED_CAST")
        // C1 修复：撤销入口需要 AiUndoRepository；与组合根共用 helper 单连接。
        return ScheduleViewModel(
            graph,
            AiUndoRepository(graph.appContextValue, graph.helper, graph.clock),
            ReminderScheduler(graph.appContextValue)
        ) as T
    }
}
