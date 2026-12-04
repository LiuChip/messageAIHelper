package com.example.qqaihelper

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.qqaihelper.data.AppGraph
import com.example.qqaihelper.reminder.ReminderNotifier
import com.example.qqaihelper.ui.InputFragment
import com.example.qqaihelper.ui.ScheduleFragment
import com.example.qqaihelper.ui.SettingsFragment
import com.example.qqaihelper.ui.ToolsFragment
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.launch

/**
 * 应用主入口：纯导航壳（任务 8，DESIGN.md:80-210 四栏结构）。
 *
 * 职责边界：
 * - 只负责四栏导航（schedule/input/tools/settings）与 fragment 容器切换，
 *   不承载业务 UI；各栏内容由对应 Fragment 自行实现（当前为占位壳）；
 * - 生命周期注意（继承自批 0 任务 7）：
 *   - AppLogger 在此初始化（用户打开 App 后最先到达的页面）；
 *   - 应用语言也在此恢复（AppCompatDelegate 中用户上次的选择）；
 *   - 冷启动数据初始化（旧备忘一次性迁移 + 每日维护调度）通过
 *     [AppGraph.ensureColdStart] 在 IO 线程幂等执行，绝不阻塞主线程。
 *
 * 导航行为：
 * - 默认选中 schedule；
 * - 点击以 tag 替换容器 fragment，重复点击不叠加、不回栈；
 * - 重建（旋转等）后按 savedInstanceState 恢复选中栏。
 */
class HomeActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        // 恢复用户上次选择的语言（如果有）
        LocaleHelper.applyLanguageOnStartup(this)

        // 初始化全局日志工具
        AppLogger.init(applicationContext)

        // 冷启动：旧 memo 一次性迁移 + 每日维护调度（幂等，IO 线程）。
        // 后续批次的 UI 将从 appGraph 读取日程数据。
        lifecycleScope.launch {
            try {
                appGraph.ensureColdStart()
            } catch (e: Exception) {
                // 迁移失败不崩溃：LegacyMemoMigrator 已清理半成品 DB，下次启动重试。
                AppLogger.e("冷启动初始化失败: ${e.message}")
            }
        }

        // I2 修复：targetSdk 33+ 必须运行时请求通知权限，否则任务提醒通知
        // 在 Android 13+ 上静默丢弃。仅在尚未授权时交给系统权限流程处理。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS
            )
        }

        // 提醒通知渠道随主入口创建（I2：渠道与权限是通知可见的两个前置）。
        ReminderNotifier.createChannel(this)

        val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)
        val selectedTab = savedInstanceState?.getInt(KEY_SELECTED_TAB, R.id.schedule) ?: R.id.schedule
        bottomNav.selectedItemId = selectedTab
        val initialFragment = fragmentFor(selectedTab)
        // Only install the initial fragment when there is no state to restore. Replacing a
        // restored fragment here would discard its child dialogs and in-flight view state.
        if (savedInstanceState == null) showFragment(initialFragment)
        bottomNav.setOnItemSelectedListener { item ->
            showFragment(fragmentFor(item.itemId))
            true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(
            KEY_SELECTED_TAB,
            findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId
        )
    }

    /**
     * 以 tag 替换容器内 fragment：同一栏重复选择不叠加、不重建视图；
     * 不加入回栈——底部四栏是平级导航，返回键应直接退出应用。
     */
    private fun showFragment(fragment: Fragment) {
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.fragmentContainer, fragment, fragment::class.java.name)
            .commit()
    }

    private fun fragmentFor(itemId: Int): Fragment = when (itemId) {
        R.id.schedule -> ScheduleFragment()
        R.id.input -> InputFragment()
        R.id.tools -> ToolsFragment()
        R.id.settings -> SettingsFragment()
        else -> ScheduleFragment()
    }

    companion object {
        private const val KEY_SELECTED_TAB = "home_selected_tab"
        private const val REQUEST_POST_NOTIFICATIONS = 1001

        /**
         * 进程级组合根。UI 各处共用同一 helper/仓库实例。
         * 首次访问时构造（不在类加载期触碰数据库）。
         */
        @Volatile
        private var graph: AppGraph? = null

        fun graphFor(context: android.content.Context): AppGraph {
            val existing = graph
            if (existing != null) return existing
            synchronized(this) {
                return graph ?: AppGraph(context.applicationContext).also { graph = it }
            }
        }
        /** 测试必须在删除数据库前释放进程级连接，避免后续 UI 读到旧 helper。 */
        @androidx.annotation.VisibleForTesting
        fun resetGraphForTests() {
            synchronized(this) {
                graph?.close()
                graph = null
            }
        }
    }

    private val appGraph: AppGraph get() = graphFor(this)
}
