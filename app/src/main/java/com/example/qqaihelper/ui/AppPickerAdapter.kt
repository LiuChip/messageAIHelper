package com.example.qqaihelper.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.qqaihelper.R

/**
 * 应用选择列表适配器（任务 15）。
 *
 * 职责：
 * - 每项两行显示：label（应用名）+ package（包名），解决同名应用不可区分。
 * - 支持搜索过滤：按 label 或 package 子串匹配（不区分大小写）。
 * - 勾选状态独立保存，过滤不会丢勾选。
 * - 默认隐藏系统应用，由 showSystemApps 标志控制。
 */
class AppPickerAdapter(
    /** 完整数据（含勾选状态）；不受过滤影响 */
    private var allItems: List<AppEntry> = emptyList(),
    /** 是否显示系统应用 */
    var showSystemApps: Boolean = false,
    /** 当前过滤关键字（不区分大小写；空串 = 不过滤） */
    var query: String = "",
    /** 勾选变化回调（可选） */
    var onCheckedChange: ((packageName: String, isChecked: Boolean) -> Unit)? = null
) : RecyclerView.Adapter<AppPickerAdapter.VH>() {

    /** 数据条目（不可变） */
    data class AppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean
    )

    /** 已勾选的包名集合（跨过滤保留） */
    private val checkedPackages = mutableSetOf<String>()

    /** 当前显示的过滤后条目 */
    private var displayed: List<AppEntry> = emptyList()

    init {
        recompute()
    }

    /** 替换完整数据；勾选状态保留（按 packageName 匹配） */
    fun submitList(items: List<AppEntry>, initialChecked: Set<String> = emptySet()) {
        allItems = items
        if (initialChecked.isNotEmpty()) {
            checkedPackages.clear()
            checkedPackages.addAll(initialChecked)
        }
        recompute()
    }

    /** 设置初始勾选状态（不重置数据） */
    fun setInitialChecked(packages: Set<String>) {
        checkedPackages.clear()
        checkedPackages.addAll(packages)
        recompute()
    }

    /** 当前显示的过滤后条目 */
    fun currentItems(): List<AppEntry> = displayed

    /** 当前已勾选的包名（跨过滤） */
    fun getSelectedPackages(): Set<String> = checkedPackages.toSet()

    /** 判断指定包名是否已勾选 */
    fun isChecked(packageName: String): Boolean = checkedPackages.contains(packageName)

    /** 设置指定包名的勾选状态 */
    fun setChecked(packageName: String, checked: Boolean) {
        if (checked) checkedPackages.add(packageName) else checkedPackages.remove(packageName)
        // 刷新该位置（如果可见）
        val idx = displayed.indexOfFirst { it.packageName == packageName }
        if (idx >= 0) notifyItemChanged(idx)
    }

    /** 更新过滤条件并刷新 */
    fun filter(query: String, showSystemApps: Boolean) {
        this.query = query
        this.showSystemApps = showSystemApps
        recompute()
    }

    private fun recompute() {
        val q = query.trim().lowercase()
        displayed = allItems.filter { entry ->
            val systemOk = showSystemApps || !entry.isSystem
            val queryOk = q.isEmpty() ||
                    entry.label.lowercase().contains(q) ||
                    entry.packageName.lowercase().contains(q)
            systemOk && queryOk
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app_choice, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = displayed.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = displayed[position]
        holder.tvLabel.text = entry.label
        holder.tvPackage.text = entry.packageName
        holder.checkbox.setOnCheckedChangeListener(null)
        holder.checkbox.isChecked = checkedPackages.contains(entry.packageName)
        holder.checkbox.setOnCheckedChangeListener { _, isChecked ->
            setChecked(entry.packageName, isChecked)
            onCheckedChange?.invoke(entry.packageName, isChecked)
        }
        // 整行点击切换勾选
        holder.itemView.setOnClickListener {
            holder.checkbox.isChecked = !holder.checkbox.isChecked
        }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val checkbox: CheckBox = view.findViewById(R.id.cbApp)
        val tvLabel: TextView = view.findViewById(R.id.tvAppLabel)
        val tvPackage: TextView = view.findViewById(R.id.tvAppPackage)
    }
}
