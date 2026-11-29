package com.example.qqaihelper.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.data.AppGraph
import com.google.android.material.textfield.TextInputEditText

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
        scheduleAdapter = ScheduleAdapter(viewModel::setDone)
        view.findViewById<RecyclerView>(R.id.scheduleList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = scheduleAdapter
        }
        val empty = view.findViewById<TextView>(R.id.scheduleEmpty)
        val audit = view.findViewById<TextView>(R.id.todayAudit)
        viewModel.uiState.observe(viewLifecycleOwner) { state ->
            scheduleAdapter.submitList(state.events)
            empty.visibility = if (state.isEmpty) View.VISIBLE else View.GONE
            audit.text = getString(
                R.string.schedule_today_audit,
                state.todayAudit.createdCount,
                state.todayAudit.ignoredCount,
                state.todayAudit.updatedCount
            )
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

    override fun onResume() {
        super.onResume()
        viewModel.loadSchedule()
    }
}

private class ScheduleViewModelFactory(
    private val graph: AppGraph
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ScheduleViewModel::class.java))
        @Suppress("UNCHECKED_CAST")
        return ScheduleViewModel(graph) as T
    }
}
