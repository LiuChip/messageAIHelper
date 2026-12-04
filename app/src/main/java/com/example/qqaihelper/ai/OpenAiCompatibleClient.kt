package com.example.qqaihelper.ai

import android.content.Context
import com.example.qqaihelper.AiOptionsActivity
import com.example.qqaihelper.localllm.LocalLlmManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI chat/completions 兼容客户端（任务 9）。
 *
 * 云端与本地模型走同一契约（REVIEW：云端/本地同一契约）：
 * - 云端：用户在 MainActivity 配置的完整端点 URL（SharedPreferences key
 *   "api_url"，现有行为即完整 chat/completions 地址）+ api_key + model_name；
 * - 本地：local_model_enabled=true 时取 LocalLlmManager 的
 *   http://127.0.0.1:port/v1/chat/completions + "sk-local" + 插件 id 作为 model，
 *   与 QQNotificationListener 现网行为一致（载荷复用 messages/temperature 形状，
 *   不再在各调用方复制网络代码）。
 *
 * 超时通过 callTimeout 作用于整个调用（连接+响应体），每次 complete 独立生效。
 * 任何失败统一抛 [LlmException]（含 HTTP 非 2xx、超时、IO、响应畸形、配置缺失），
 * 消息不包含密钥。
 */
class OpenAiCompatibleClient(
    private val endpoint: String,
    private val apiKey: String,
    private val model: String,
    private val baseClient: OkHttpClient = DEFAULT_CLIENT,
) : LlmClient {

    override suspend fun complete(system: String, user: String, timeoutMs: Long): String {
        if (endpoint.isBlank() || apiKey.isBlank() || model.isBlank()) {
            throw LlmException("LLM 配置不完整：端点/密钥/模型名任一为空")
        }
        if (timeoutMs <= 0) {
            throw LlmException("LLM 超时必须为正数毫秒，实际 ${timeoutMs}ms")
        }
        val payload = JSONObject()
            .put("model", model)
            .put("temperature", TEMPERATURE)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", ROLE_SYSTEM).put("content", system))
                    .put(JSONObject().put("role", ROLE_USER).put("content", user))
            )
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        // callTimeout 作用于整个调用；newBuilder 共享连接池与线程池，逐调用派生开销可忽略。
        val client = baseClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        // 服务端错误体可能回显已发送的 API key（401 常见），嵌入前必须脱敏。
                        val redacted = if (apiKey.length >= 8) {
                            bodyText.replace(apiKey, "«redacted»")
                        } else {
                            bodyText
                        }
                        throw LlmException("LLM HTTP ${response.code}：${redacted.take(SNIPPET_LIMIT)}")
                    }
                    parseContent(bodyText)
                }
            } catch (e: InterruptedIOException) {
                throw LlmException("LLM 调用超时（${timeoutMs}ms）", e)
            } catch (e: IOException) {
                throw LlmException("LLM 传输失败：${e.message}", e)
            }
        }
    }

    private fun parseContent(bodyText: String): String {
        val root = try {
            JSONObject(bodyText)
        } catch (e: JSONException) {
            throw LlmException("LLM 响应不是合法 JSON", e)
        }
        val choices = root.optJSONArray(KEY_CHOICES)
            ?: throw LlmException("LLM 响应缺少 $KEY_CHOICES")
        if (choices.length() == 0) {
            throw LlmException("LLM 响应 $KEY_CHOICES 为空")
        }
        val message = choices.optJSONObject(0)?.optJSONObject(KEY_MESSAGE)
            ?: throw LlmException("LLM 响应缺少 $KEY_CHOICES[0].$KEY_MESSAGE")
        val content = message.optString(KEY_CONTENT)
        if (content.isEmpty()) {
            throw LlmException("LLM 响应 $KEY_CONTENT 为空")
        }
        return content
    }

    companion object {
        /** 与 QQNotificationListener 现网载荷一致：低温度，求稳定结构输出。 */
        const val TEMPERATURE = 0.3

        private const val ROLE_SYSTEM = "system"
        private const val ROLE_USER = "user"
        private const val KEY_CHOICES = "choices"
        private const val KEY_MESSAGE = "message"
        private const val KEY_CONTENT = "content"
        private const val SNIPPET_LIMIT = 200
        private const val LOCAL_API_KEY = "sk-local"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 与现网行为一致：仅 HTTP/1.1（本地服务端兼容）。 */
        private val DEFAULT_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()

        /**
         * 从现有配置构建客户端（AiOptionsActivity 暴露的 "app_settings" 键）：
         * local_model_enabled=true → LocalLlmManager 本地端点（含启动本地服务）；
         * 否则读取 api_url / api_key / model_name。
         * 配置不完整（云端三键任一为空、本地未选插件或服务启动失败）抛 [LlmException]。
         */
        fun from(context: Context): OpenAiCompatibleClient {
            val prefs = context.getSharedPreferences(AiOptionsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(AiOptionsActivity.KEY_LOCAL_MODEL_ENABLED, false)) {
                val plugin = LocalLlmManager.currentPlugin(context)
                    ?: throw LlmException("本地模型已启用但未选择插件")
                val port = prefs.getString(AiOptionsActivity.KEY_LOCAL_MODEL_PORT, null)
                    ?.toIntOrNull() ?: LocalLlmManager.DEFAULT_PORT
                if (!LocalLlmManager.startServer(context, port)) {
                    throw LlmException("本地模型服务启动失败（端口 $port）")
                }
                return OpenAiCompatibleClient(LocalLlmManager.localEndpoint(port), LOCAL_API_KEY, plugin.id)
            }
            val endpoint = prefs.getString(AiOptionsActivity.KEY_API_URL, null)?.trim().orEmpty()
            val apiKey = prefs.getString(AiOptionsActivity.KEY_API_KEY, null)?.trim().orEmpty()
            val model = prefs.getString(AiOptionsActivity.KEY_MODEL_NAME, null)?.trim().orEmpty()
            if (endpoint.isEmpty() || apiKey.isEmpty() || model.isEmpty()) {
                throw LlmException("云端 API 配置不完整（api_url/api_key/model_name）")
            }
            return OpenAiCompatibleClient(endpoint, apiKey, model)
        }
    }
}
