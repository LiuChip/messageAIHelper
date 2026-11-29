package com.example.qqaihelper.ai

import com.example.qqaihelper.data.Action
import com.example.qqaihelper.data.Decision
import com.example.qqaihelper.data.ItemType
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 严格决策解析失败：非法 JSON、非单一 object、JSON 后有额外正文、未知字段、
 * 缺必填字段、字段类型错误、未知 action/type 取值、confidence 越界。
 * 区别于传输层失败 [LlmException]（解析只处理 LLM 输出的 content 文本本身）。
 */
class DecisionParseException(message: String) : Exception(message)

/**
 * 严格 JSON → [Decision] 解析器（任务 9；DESIGN.md 决策输出契约 2500-2518 的解析侧，
 * 替代 AiReplyParser 的宽松路径——后者保留作旧数据兼容，不再用于新链路）。
 *
 * 只做「JSON→Decision 的映射 + 结构校验」，不做仓库侧判定（那些属于后续任务）：
 * confidence<0.7 人工确认、target_event_id 不存在降级 create、过去时间拒绝、
 * 重叠标冲突，见 DESIGN.md:2511-2518。
 *
 * JSON 键约定（DESIGN 只钉死了四个核心键；update 载荷最小集取自设计笔记 §6.3
 * 的 Kotlin 字段名 title/dueText/type/content/dueRaw，JSON 侧按 DESIGN 已有的
 * snake_case 惯例命名）：
 * - 必填：action（精确小写 create/update/ignore）、confidence（数值 0..1 闭区间）、
 *   reason（字符串）；
 * - 可选：target_event_id（整数或 null）、title / due_text / type / content /
 *   due_raw（字符串或 null；type 只允许 schedule/task/memo）。
 * 未知字段、额外正文、Markdown 围栏、数组根、任何类型不符一律 [DecisionParseException]。
 */
object DecisionParser {

    private const val KEY_ACTION = "action"
    private const val KEY_TARGET_EVENT_ID = "target_event_id"
    private const val KEY_CONFIDENCE = "confidence"
    private const val KEY_REASON = "reason"
    private const val KEY_TITLE = "title"
    private const val KEY_DUE_TEXT = "due_text"
    private const val KEY_TYPE = "type"
    private const val KEY_CONTENT = "content"
    private const val KEY_DUE_RAW = "due_raw"

    private val ALLOWED_KEYS = setOf(
        KEY_ACTION, KEY_TARGET_EVENT_ID, KEY_CONFIDENCE, KEY_REASON,
        KEY_TITLE, KEY_DUE_TEXT, KEY_TYPE, KEY_CONTENT, KEY_DUE_RAW
    )

    private val ACTION_VALUES = mapOf(
        "create" to Action.CREATE,
        "update" to Action.UPDATE,
        "ignore" to Action.IGNORE
    )

    private val TYPE_VALUES = mapOf(
        "schedule" to ItemType.SCHEDULE,
        "task" to ItemType.TASK,
        "memo" to ItemType.MEMO
    )

    fun parse(raw: String): Decision {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw DecisionParseException("决策 JSON 为空")
        }
        val tokener = JSONTokener(trimmed)
        val root = try {
            tokener.nextValue()
        } catch (e: JSONException) {
            throw DecisionParseException("决策不是合法 JSON：${e.message}")
        }
        if (root !is JSONObject) {
            throw DecisionParseException("决策必须是单个 JSON object，实际是 ${root.javaClass.simpleName}")
        }
        // nextClean 会跳过 JS 注释（// 与 /* */），不能用它做「无额外正文」检查；
        // 逐字符检查，JSON 之后出现任何非空白字符（含注释）都拒绝。
        while (true) {
            val c = tokener.next()
            if (c == END_OF_INPUT) break
            if (c <= ' ') continue
            throw DecisionParseException("JSON 后有额外正文，拒绝")
        }

        val unknownKey = root.keys().asSequence().firstOrNull { it !in ALLOWED_KEYS }
        if (unknownKey != null) {
            throw DecisionParseException("未知字段 $unknownKey（不在决策契约内）")
        }

        val actionRaw = requireString(root, KEY_ACTION)
        val action = ACTION_VALUES[actionRaw]
            ?: throw DecisionParseException(
                "未知 $KEY_ACTION 值 '$actionRaw'（只允许 create/update/ignore）"
            )

        val confidence = requireFiniteDouble(root, KEY_CONFIDENCE)
        if (confidence < 0.0 || confidence > 1.0) {
            throw DecisionParseException("$KEY_CONFIDENCE 必须在 0..1 之间，实际 $confidence")
        }

        val typeRaw = optionalString(root, KEY_TYPE)
        val type = typeRaw?.let { t ->
            TYPE_VALUES[t] ?: throw DecisionParseException(
                "未知 $KEY_TYPE 值 '$t'（只允许 schedule/task/memo）"
            )
        }

        return Decision(
            action = action,
            targetEventId = optionalLong(root, KEY_TARGET_EVENT_ID),
            confidence = confidence,
            reason = requireString(root, KEY_REASON),
            title = optionalString(root, KEY_TITLE),
            dueText = optionalString(root, KEY_DUE_TEXT),
            type = type,
            content = optionalString(root, KEY_CONTENT),
            dueRaw = optionalString(root, KEY_DUE_RAW)
        )
    }

    /** 必填字符串：缺失、null、非字符串类型都算失败。 */
    private fun requireString(root: JSONObject, key: String): String {
        if (!root.has(key)) {
            throw DecisionParseException("缺少必填字段 $key")
        }
        if (root.isNull(key)) {
            throw DecisionParseException("必填字段 $key 不得为 null")
        }
        val value = root.get(key)
        if (value !is String) {
            throw DecisionParseException("$key 必须是字符串，实际是 ${value.javaClass.simpleName}")
        }
        return value
    }

    /** 可选字符串：缺键或 null 视为缺省；存在但非字符串算失败。 */
    private fun optionalString(root: JSONObject, key: String): String? {
        if (!root.has(key) || root.isNull(key)) {
            return null
        }
        val value = root.get(key)
        if (value !is String) {
            throw DecisionParseException("$key 必须是字符串或 null，实际是 ${value.javaClass.simpleName}")
        }
        return value
    }

    /** 必填有限数值（Int/Long/Double 统一转 Double；字符串/布尔等非数值算失败）。 */
    private fun requireFiniteDouble(root: JSONObject, key: String): Double {
        if (!root.has(key)) {
            throw DecisionParseException("缺少必填字段 $key")
        }
        if (root.isNull(key)) {
            throw DecisionParseException("必填字段 $key 不得为 null")
        }
        val value = root.get(key)
        val number = when (value) {
            is Int -> value.toDouble()
            is Long -> value.toDouble()
            is Double -> value
            is Float -> value.toDouble()
            else -> throw DecisionParseException(
                "$key 必须是数值，实际是 ${value.javaClass.simpleName}"
            )
        }
        if (number.isNaN() || number.isInfinite()) {
            throw DecisionParseException("$key 必须是有限数值，实际 $number")
        }
        return number
    }

    /** 可选整数：缺键或 null 视为缺省；存在但非整数算失败。 */
    private fun optionalLong(root: JSONObject, key: String): Long? {
        if (!root.has(key) || root.isNull(key)) {
            return null
        }
        val value = root.get(key)
        return when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw DecisionParseException(
                "$key 必须是整数，实际是 ${value.javaClass.simpleName}"
            )
        }
    }

    private const val END_OF_INPUT = '\u0000'
}
