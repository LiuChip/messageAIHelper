package com.example.qqaihelper

import android.app.Notification
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.InputSource
import com.example.qqaihelper.localllm.LocalLlmManager
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 核心服务：监听系统通知 → 关键词过滤 → 调用 AI 解析 → 写入日历或备忘录。
 *
 * 三档日程结合模式（由 AiOptionsActivity 配置）：
 * 1. MODE_NONE         不结合日程：AI 只生成智能建议
 * 2. MODE_CODE_CHECK   代码侧冲突检测：AI 生成建议后，代码查 ±30min 冲突追加警告
 * 3. MODE_AI_ANALYSIS  交给 AI 分析：把用户未来 N 天日程塞进 prompt，AI 自行判断冲突（仅云端）
 */
class QQNotificationListener : NotificationListenerService() {

    companion object {
        private const val PREFS_NAME = "app_settings"
        private const val DEBOUNCE_WINDOW_MS = 10_000L
        private const val AI_MAX_RETRIES = 3
        private const val AI_RETRY_DELAY_MS = 5_000L
    }

    private val prefs: SharedPreferences by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private var lastMessage = ""
    private var lastMessageTime = 0L
    private var webhookServer: WebhookServer? = null
    // I3 修复：SupervisorJob 防单子异常毒化整个 scope；onDestroy 显式 cancel。
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "webhook_enabled" || key == "webhook_port" || key == "webhook_token") {
            AppLogger.d("检测到 Webhook 配置变更，正在重启服务...")
            restartWebhookServer()
        }
        if (key == AiOptionsActivity.KEY_LOCAL_MODEL_ENABLED || key == AiOptionsActivity.KEY_LOCAL_MODEL_PORT) {
            AppLogger.d("检测到本地模型配置变更，正在同步本地服务...")
            applyLocalModelServer()
        }
    }

    // ==================== 生命周期 ====================

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(applicationContext)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        restartWebhookServer()
        applyLocalModelServer()
    }

    override fun onDestroy() {
        super.onDestroy()
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        webhookServer?.stop()
        webhookServer = null
        LocalLlmManager.stopServer()
        // I3 修复：服务销毁取消在飞分析协程，杜绝孤儿协程迟到写库。
        serviceScope.cancel()
    }

    // ==================== 本地模型服务管理 ====================

    /** 本地模型服务端口（用户在「AI 与日程设置」里配置，默认 8090） */
    private fun localModelPort(): Int =
        prefs.getString(AiOptionsActivity.KEY_LOCAL_MODEL_PORT, null)?.toIntOrNull()
            ?: LocalLlmManager.DEFAULT_PORT

    /** 根据设置开/关本地模型插件服务（切换为云端时关掉，节省内存） */
    private fun applyLocalModelServer() {
        val enabled = prefs.getBoolean(AiOptionsActivity.KEY_LOCAL_MODEL_ENABLED, false)
        if (enabled) {
            val port = localModelPort()
            val ok = LocalLlmManager.startServer(applicationContext, port)
            AppLogger.d(
                if (ok) "✅ 本地模型服务已启动：${LocalLlmManager.localEndpoint(port)}"
                else "❌ 本地模型服务启动失败（端口 $port 可能被占用）"
            )
        } else {
            LocalLlmManager.stopServer()
        }
    }

    // ==================== Webhook 管理 ====================

    private fun restartWebhookServer() {
        webhookServer?.stop()
        webhookServer = null

        if (!prefs.getBoolean("webhook_enabled", false)) {
            AppLogger.d("⏸️ Webhook 服务未启用")
            return
        }

        val port = prefs.getString("webhook_port", "8080")?.toIntOrNull() ?: 8080
        val token = prefs.getString("webhook_token", "my_secret_123") ?: "my_secret_123"

        try {
            webhookServer = WebhookServer(port, token) { msg ->
                processIncomingMessage("外部插件", "外部消息", msg)
            }
            webhookServer?.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            AppLogger.d("✅ Webhook 服务器已启动，监听端口: $port")
        } catch (e: Exception) {
            AppLogger.e("❌ Webhook 启动失败: ${e.message}")
        }
    }

    // ==================== 通知监听入口 ====================

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val packageName = sbn?.packageName ?: return

        if (!prefs.getBoolean("service_enabled", true)) return
        if (!isWithinSchedule()) return

        val monitoredPackages = prefs.getString("monitored_packages", "")
            ?.split(",")?.filter { it.isNotEmpty() } ?: emptyList()
        if (!monitoredPackages.contains(packageName)) return

        val extras = sbn.notification.extras
        val title = extras.getString(Notification.EXTRA_TITLE) ?: "无标题"
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "无内容"
        val sourceApp = resolveSourceApp(packageName)

        AppLogger.d("========== 捕获到消息 ==========")
        AppLogger.d("来源: $sourceApp | 标题: $title | 正文: $text")

        processIncomingMessage(sourceApp, title, text)
    }

    // ==================== 消息处理主流程 ====================

    private fun processIncomingMessage(sourceApp: String, title: String, text: String) {
        val fullMessage = "$title\n$text"

        if (!shouldProcessMessage(sourceApp, fullMessage)) {
            AppLogger.d("消息未通过关键词过滤，跳过")
            return
        }

        val currentTime = System.currentTimeMillis()
        if (fullMessage == lastMessage && (currentTime - lastMessageTime) <= DEBOUNCE_WINDOW_MS) {
            AppLogger.d("重复通知，跳过 AI 请求")
            return
        }

        lastMessage = fullMessage
        lastMessageTime = currentTime

        val count = prefs.getInt("processed_message_count", 0) + 1
        prefs.edit().putInt("processed_message_count", count).apply()

        analyzeMessage(fullMessage, sourceApp, title)
    }

    // ==================== AI 调用 ====================

    private fun analyzeMessage(message: String, sourceApp: String, sourceSender: String) {
        serviceScope.launch {
            var attempt = 0
            var success = false
            while (attempt < AI_MAX_RETRIES && !success) {
                attempt++
                val useLocal = prefs.getBoolean(AiOptionsActivity.KEY_LOCAL_MODEL_ENABLED, false)
                if (!useLocal && !isNetworkAvailable()) {
                    AppLogger.e("当前没有网络，跳过本次请求")
                    return@launch
                }
                try {
                    val graph = HomeActivity.graphFor(this@QQNotificationListener)
                    val request = AnalysisRequest(
                        source = InputSource.NOTIFICATION,
                        rawContent = message,
                        sourceApp = sourceApp,
                        sourceSender = sourceSender,
                        documentUri = null
                    )
                    val analysis = graph.analysisCoordinator.analyze(request)
                    // analyze() 可能在服务销毁后才返回；同步 apply() 前必须再次检查，
                    // 防止取消后的网络/模型结果迟到写入 SQLite 或注册提醒。
                    coroutineContext.ensureActive()
                    val result = graph.decisionApplier.apply(
                        request, analysis.decision, graph.items.queryEffective(graph.clock.now())
                    )
                    AppLogger.d("统一分析完成：items=${result.itemIds.size}, draft=${result.draftId}")
                    success = true
                } catch (e: CancellationException) {
                    // 取消不是失败：服务销毁时静默退出，不占重试计数。
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("第 $attempt 次统一分析失败: ${e.javaClass.simpleName}: ${e.message}")
                    if (attempt < AI_MAX_RETRIES) delay(AI_RETRY_DELAY_MS)
                }
            }
            if (!success) AppLogger.e("❌ 达到最大重试次数 ($AI_MAX_RETRIES)，放弃处理该消息。")
        }
    }

    // ==================== 辅助函数 ====================

    /** 关键词过滤（支持 AND / OR）；规则解析委托给纯逻辑 MessageFilter */
    private fun shouldProcessMessage(sourceApp: String, messageText: String): Boolean {
        val rulesString = prefs.getString("filter_rules", "") ?: ""
        return MessageFilter.shouldProcess(sourceApp, messageText, rulesString)
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isWithinSchedule(): Boolean {
        if (!prefs.getBoolean("schedule_enabled", false)) return true

        val startTimeStr = prefs.getString("schedule_start", ScheduleWindow.DEFAULT_START) ?: ScheduleWindow.DEFAULT_START
        val endTimeStr = prefs.getString("schedule_end", ScheduleWindow.DEFAULT_END) ?: ScheduleWindow.DEFAULT_END

        return ScheduleWindow.isWithin(formatNow("HH:mm"), startTimeStr, endTimeStr)
    }

    private fun resolveSourceApp(packageName: String): String =
        MessageFilter.resolveSourceApp(packageName)

    private fun formatNow(pattern: String): String =
        SimpleDateFormat(pattern, Locale.getDefault()).format(Date())
}
