package com.example.qqaihelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.data.AppGraph
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText

/** 文字录入页；生命周期之外的协调器与 SQLite 访问由 AppGraph 统一持有。 */
class InputFragment : Fragment() {
    private val viewModel: InputViewModel by lazy {
        val graph = HomeActivity.graphFor(requireContext())
        @Suppress("UNCHECKED_CAST")
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                InputViewModel(graph.analysisCoordinator, graph.decisionApplier) {
                    graph.items.queryEffective(graph.clock.now())
                } as T
        })[InputViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_input, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val input = view.findViewById<TextInputEditText>(R.id.inputEditText)
        val button = view.findViewById<MaterialButton>(R.id.analyzeButton)
        val progress = view.findViewById<ProgressBar>(R.id.analysisProgress)
        val result = view.findViewById<TextView>(R.id.analysisResult)

        input.doAfterTextChanged { button.isEnabled = !it.isNullOrBlank() }
        button.setOnClickListener { viewModel.analyzeText(input.text?.toString().orEmpty()) }
        viewModel.state.observe(viewLifecycleOwner) { state ->
            progress.visibility = if (state is AnalysisState.Loading) View.VISIBLE else View.GONE
            button.isEnabled = state !is AnalysisState.Loading && !input.text.isNullOrBlank()
            result.text = when (state) {
                is AnalysisState.Success -> "已创建 ${state.itemIds.size} 条"
                is AnalysisState.Draft -> "已转入草稿"
                is AnalysisState.Ignored -> "已忽略（仅记录审计）"
                is AnalysisState.Error -> state.message
                else -> ""
            }
        }
    }
}
