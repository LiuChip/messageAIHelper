package com.example.qqaihelper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.example.qqaihelper.R

/**
 * 工具栏（任务 8 占位壳）。
 *
 * 批 5 任务 35 将替换为 Python 工具目录页；
 * 当前仅保证占位布局可独立渲染。
 */
class ToolsFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_tools, container, false)
}
