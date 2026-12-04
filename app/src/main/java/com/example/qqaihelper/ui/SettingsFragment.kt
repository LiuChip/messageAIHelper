package com.example.qqaihelper.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.example.qqaihelper.AiOptionsActivity
import com.example.qqaihelper.LogViewerActivity
import com.example.qqaihelper.MainActivity
import com.example.qqaihelper.R
import com.example.qqaihelper.SettingsActivity

/**
 * 设置栏（任务 8 占位壳）。
 *
 * 批 4 任务 26/30 将替换为真实设置页；
 * 当前提供旧入口（MainActivity 配置中心 / SettingsActivity 更多设置 /
 * AiOptionsActivity / LogViewerActivity），保证旧页面仍可达，
 * 待各栏能力迁移完成后才移除。
 */
class SettingsFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<View>(R.id.legacyMainActivityButton).setOnClickListener {
            startActivity(Intent(requireContext(), MainActivity::class.java))
        }
        view.findViewById<View>(R.id.legacySettingsButton).setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }
        view.findViewById<View>(R.id.legacyAiOptionsButton).setOnClickListener {
            startActivity(Intent(requireContext(), AiOptionsActivity::class.java))
        }
        view.findViewById<View>(R.id.legacyLogViewerButton).setOnClickListener {
            startActivity(Intent(requireContext(), LogViewerActivity::class.java))
        }
    }
}
