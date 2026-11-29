package com.example.qqaihelper.ai

import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ProfileFact
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONObject.NULL

/**
 * 统一分析入口的提示词组装（任务 10；DESIGN.md:1789-1913、1936-1956）。
 *
 * 固定的「先读有效集、再读输入」顺序是三层保障中的第 3 层（提示词层）；
 * 第 1、2 层（入口代码内部查询 + 可核对日志）由 [AnalysisCoordinator] 承担。
 *
 * 用户提示词三段，每段 = 标记行 + 换行后的纯 JSON 数组行（空集显式 `[]`），
 * 便于测试与日志核对直接按行解析：
 * - 【当前有效日程】全量有效条目——无 top-N、无时间窗、无截断（铁律）；
 * - 【用户画像】有效 top-[PROFILE_LIMIT]，最近接触优先；
 * - 【本次输入】来源应用/发送者 + 原文。
 *
 * 系统提示词的输出契约 = [DecisionParser] 的 9 个 snake_case 键，动作只允许
 * create/update/ignore（DESIGN 早期的 link 决策已废弃，不出现在提示词中）。
 */
object AnalysisPrompt {

    /** 注入画像条数上限（DESIGN.md:1843 queryTopN(30)；仅画像允许 top-N）。 */
    const val PROFILE_LIMIT = 30

    const val EFFECTIVE_SECTION = "【当前有效日程】"
    const val PROFILE_SECTION = "【用户画像】"
    const val INPUT_SECTION = "【本次输入】"

    const val SYSTEM: String = """你是日程整理助手。按以下顺序工作：

【第一步】先通读下面的【当前有效日程】列表，理解用户已有哪些安排。
【第二步】再阅读【本次输入】，判断它和已有日程的关系。
【第三步】输出决策：
  · create  新建事件（本次输入是全新安排）
  · update  补充已有事件（本次输入是某个已有日程的细节补充，必须给 event_id）
  · ignore  与日程无关（闲聊、广告、通知类无时间信息）

铁律：
· 任何判断都必须建立在【当前有效日程】基础上——不许凭想象补全。
· 若本次输入提到的时间与已有日程重叠，必须在 reason 里指出。
· 若 update 但找不到对应 event_id，降级为 create，并在 reason 里说明。

只输出一个 JSON object（不要 Markdown 围栏、不要任何多余文字），键只允许：
{"action":"create|update|ignore","target_event_id":整数或null,"confidence":0到1的小数,"reason":"判断依据","title":字符串或null,"due_text":字符串或null,"type":"schedule|task|memo"或null,"content":字符串或null,"due_raw":字符串或null}
未知键一律不得出现。"""

    /** 组装用户提示词；[effective] 允许为空集（显式 `[]`）。 */
    fun user(
        request: AnalysisRequest,
        effective: List<Item>,
        profile: List<ProfileFact>
    ): String = buildString {
        append(EFFECTIVE_SECTION)
        append("共 ${effective.size} 条（全量，无筛选）\n")
        append(itemJsonArray(effective))
        append('\n')
        append(PROFILE_SECTION)
        append("共 ${profile.size} 条（最多 $PROFILE_LIMIT 条，最近接触优先）\n")
        append(profileJsonArray(profile))
        append('\n')
        append(INPUT_SECTION)
        append('\n')
        if (request.sourceApp != null) append("来源应用：").append(request.sourceApp).append('\n')
        if (request.sourceSender != null) append("来源发送者：").append(request.sourceSender).append('\n')
        append("正文：\n")
        append(request.rawContent)
    }

    /** 有效日程 JSON 数组：id/type/title/due/next_occurrence/rrule/event_id。 */
    private fun itemJsonArray(items: List<Item>): String = JSONArray().apply {
        items.forEach { item ->
            put(
                JSONObject().apply {
                    put("id", item.id)
                    put("type", item.type.name.lowercase())
                    put("title", item.title)
                    put("due", item.due)
                    put("next_occurrence", item.nextOccurrence ?: NULL)
                    put("rrule", item.rrule ?: NULL)
                    put("event_id", item.eventId ?: NULL)
                }
            )
        }
    }.toString()

    /** 画像 JSON 数组：fact/confidence。 */
    private fun profileJsonArray(profile: List<ProfileFact>): String = JSONArray().apply {
        profile.forEach { fact ->
            put(
                JSONObject().apply {
                    put("fact", fact.fact)
                    put("confidence", fact.confidence)
                }
            )
        }
    }.toString()
}
