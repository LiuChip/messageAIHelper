package com.example.qqaihelper.ui

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.qqaihelper.ai.AnalysisCoordinator
import com.example.qqaihelper.ai.DecisionApplier
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.InputSource
import com.example.qqaihelper.data.Item
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class AnalysisState {
    object Idle : AnalysisState()
    object Loading : AnalysisState()
    data class Success(val itemIds: List<Long>) : AnalysisState()
    data class Draft(val draftId: Long) : AnalysisState()
    /** 终态可观察的「忽略/拒绝」：无 item、无草稿，仅审计（今日忽略可见的前提）。 */
    object Ignored : AnalysisState()
    data class Error(val message: String) : AnalysisState()
}

/** 文字录入：所有输入路径共用协调器与代码侧决策应用器。 */
class InputViewModel(
    private val coordinator: AnalysisCoordinator,
    private val applier: DecisionApplier,
    private val effectiveItems: () -> List<Item>
) : ViewModel() {
    private val _state = MutableLiveData<AnalysisState>(AnalysisState.Idle)
    val state: LiveData<AnalysisState> = _state

    fun analyzeText(text: String) {
        if (text.isBlank() || _state.value is AnalysisState.Loading) return
        _state.value = AnalysisState.Loading
        viewModelScope.launch {
            try {
                val request = AnalysisRequest(
                    source = InputSource.TEXT,
                    rawContent = text,
                    sourceApp = null,
                    sourceSender = null,
                    documentUri = null
                )
                val analysis = coordinator.analyze(request)
                val result = withContext(Dispatchers.IO) {
                    applier.apply(request, analysis.decision, effectiveItems())
                }
                _state.value = when {
                    result.itemIds.isNotEmpty() -> AnalysisState.Success(result.itemIds)
                    result.draftId != null -> AnalysisState.Draft(result.draftId)
                    // ignore/过去时间拒绝：无落库无草稿，但必须是可观察终态
                    //（DESIGN 批1③「今日忽略可见」的数据入口）。
                    else -> AnalysisState.Ignored
                }
            } catch (error: Exception) {
                _state.value = AnalysisState.Error(error.message ?: "分析失败，请重试")
            }
        }
    }
}
