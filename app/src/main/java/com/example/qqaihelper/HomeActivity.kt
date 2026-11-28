package com.example.qqaihelper

import android.content.Intent
import android.os.Bundle
import android.widget.ImageView
import androidx.cardview.widget.CardView
import androidx.lifecycle.lifecycleScope
import com.example.qqaihelper.data.AppGraph
import kotlinx.coroutines.launch

/**
 * 应用主入口页（Dashboard）。
 *
 * 生命周期注意：
 * - AppLogger 在此初始化（用户打开 App 后最先到达的页面）
 * - 应用语言也在此恢复（从 AppCompatDelegate 中读取用户上次的选择）
 * - 冷启动数据初始化（旧备忘一次性迁移 + 每日维护调度）在此触发，
 *   通过 [AppGraph.ensureColdStart] 在 IO 线程幂等执行，绝不阻塞主线程。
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

        findViewById<ImageView>(R.id.btnSettingsGear).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        findViewById<CardView>(R.id.cardMemo).setOnClickListener {
            startActivity(Intent(this, MemoListActivity::class.java))
        }

        findViewById<CardView>(R.id.cardLog).setOnClickListener {
            startActivity(Intent(this, LogViewerActivity::class.java))
        }
    }

    private companion object {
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
    }

    private val appGraph: AppGraph get() = graphFor(this)
}
