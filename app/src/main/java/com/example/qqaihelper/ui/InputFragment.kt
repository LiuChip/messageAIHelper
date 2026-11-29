package com.example.qqaihelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.example.qqaihelper.R

/**
 * 录入栏（任务 8 占位壳）。
 *
 * 批 1 任务 12 将替换为文字录入 + 分析入口；
 * 当前仅保证占位布局可独立渲染。
 */
class InputFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_input, container, false)
}
