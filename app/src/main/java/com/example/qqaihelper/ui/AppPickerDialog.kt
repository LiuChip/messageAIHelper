package com.example.qqaihelper.ui

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.Switch
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.qqaihelper.R

/**
 * 应用选择对话框（任务 15）。
 *
 * 修复四个 P0 bug：
 * 1. 不可搜索 → EditText + TextWatcher 实时过滤。
 * 2. 不显示包名 → 每项 label + package 两行显示（item_app_choice.xml）。
 * 3. 过滤规则候选也显示包名 → Mode.FILTER_RULE_CANDIDATES 复用同一 adapter。
 * 4. FLAG_SYSTEM 硬过滤导致厂商预装漏掉 → 移除硬过滤，改为默认隐藏 + 开关显示。
 *
 * 仅排除本应用自身（com.example.qqaihelper）。
 * 保存 monitored_packages 为去重排序的逗号分隔包名。
 */
class AppPickerDialog(
    context: Context,
    private val mode: Mode = Mode.MONITOR_SELECTION,
    private val onSaved: ((selectedCount: Int) -> Unit)? = null
) : Dialog(context) {

    enum class Mode {
        /** 选择要监听的应用（写 monitored_packages） */
        MONITOR_SELECTION,
        /** 过滤规则候选（只读展示已监听应用，不写） */
        FILTER_RULE_CANDIDATES
    }

    private lateinit var adapter: AppPickerAdapter
    private lateinit var etSearch: EditText
    private lateinit var switchShowSystem: Switch
    private lateinit var rvAppList: RecyclerView
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_app_picker)
        setTitle(
            when (mode) {
                Mode.MONITOR_SELECTION -> R.string.dialog_select_apps_title
                Mode.FILTER_RULE_CANDIDATES -> R.string.dialog_filter_rules_title
            }
        )

        etSearch = findViewById(R.id.etSearch)!!
        switchShowSystem = findViewById(R.id.switchShowSystem)!!
        rvAppList = findViewById(R.id.rvAppList)!!

        adapter = AppPickerAdapter()
        rvAppList.layoutManager = LinearLayoutManager(context)
        rvAppList.adapter = adapter

        // 加载应用列表
        loadApps()

        // 搜索框
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                adapter.filter(s?.toString() ?: "", switchShowSystem.isChecked)
            }
        })

        // 显示系统应用开关
        switchShowSystem.setOnCheckedChangeListener { _, isChecked ->
            adapter.filter(etSearch.text.toString(), isChecked)
        }

        // 保存/取消按钮
        val btnSave = findViewById<android.widget.Button>(R.id.btnSave)
        val btnCancel = findViewById<android.widget.Button>(R.id.btnCancel)
        when (mode) {
            Mode.MONITOR_SELECTION -> {
                btnSave?.setOnClickListener {
                    save()
                    dismiss()
                }
                btnCancel?.setOnClickListener { dismiss() }
            }
            Mode.FILTER_RULE_CANDIDATES -> {
                // 过滤规则模式下隐藏保存按钮，把"保存"当"关闭"使用
                btnSave?.visibility = android.view.View.GONE
                btnCancel?.setOnClickListener { dismiss() }
            }
        }
    }

    private fun loadApps() {
        val pm = context.packageManager
        val selfPackage = context.packageName

        val allEntries: List<AppPickerAdapter.AppEntry> = when (mode) {
            Mode.MONITOR_SELECTION -> {
                // 不过滤系统应用；仅排除本应用自身
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { it.packageName != selfPackage }
                    .map { info ->
                        AppPickerAdapter.AppEntry(
                            packageName = info.packageName,
                            label = info.loadLabel(pm).toString(),
                            isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
            Mode.FILTER_RULE_CANDIDATES -> {
                // 只显示已监听的包；保留每个的 label + package
                val saved = prefs.getString(KEY_MONITORED_PACKAGES, "") ?: ""
                saved.split(",")
                    .filter { it.isNotEmpty() }
                    .mapNotNull { pkg ->
                        try {
                            val info = pm.getApplicationInfo(pkg, 0)
                            AppPickerAdapter.AppEntry(
                                packageName = info.packageName,
                                label = pm.getApplicationLabel(info).toString(),
                                isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                            )
                        } catch (e: Exception) {
                            null
                        }
                    }
                    .sortedBy { it.label.lowercase() }
            }
        }

        val initialChecked: Set<String> = when (mode) {
            Mode.MONITOR_SELECTION -> {
                val saved = prefs.getString(KEY_MONITORED_PACKAGES, "") ?: ""
                saved.split(",").filter { it.isNotEmpty() }.toSet()
            }
            Mode.FILTER_RULE_CANDIDATES -> emptySet()
        }

        adapter.submitList(allEntries, initialChecked)
        // 提交后再次应用当前过滤状态（默认隐藏系统应用）
        adapter.filter(etSearch.text?.toString() ?: "", switchShowSystem.isChecked)
    }

    /** 保存选择（仅在 MONITOR_SELECTION 模式下有意义） */
    fun save() {
        if (mode != Mode.MONITOR_SELECTION) return
        val selected = adapter.getSelectedPackages()
        val sorted = selected.toList().sorted()
        prefs.edit()
            .putString(KEY_MONITORED_PACKAGES, sorted.joinToString(","))
            .apply()
        onSaved?.invoke(selected.size)
    }

    /** 供测试访问 adapter */
    fun adapterForTest(): AppPickerAdapter = adapter

    companion object {
        const val PREFS_NAME = "app_settings"
        const val KEY_MONITORED_PACKAGES = "monitored_packages"
    }
}
