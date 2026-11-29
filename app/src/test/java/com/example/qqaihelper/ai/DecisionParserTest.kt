package com.example.qqaihelper.ai

import com.example.qqaihelper.data.Action
import com.example.qqaihelper.data.Decision
import com.example.qqaihelper.data.ItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 任务 9：严格决策 JSON 解析（DESIGN.md 决策输出契约 2500-2518 的解析侧）。
 *
 * 解析器只负责 JSON→Decision 映射与结构校验：
 * - 输入必须是单个 JSON object（额外正文 / Markdown 围栏 / 数组根一律拒绝）；
 * - 字段白名单：action / target_event_id / confidence / reason
 *   + update 载荷最小集 title / due_text / type / content / due_raw（snake_case，与
 *   DESIGN 的 target_event_id 命名约定一致）；未知字段拒绝；
 * - action 只接受 create / update / ignore（小写精确匹配，link 不在最终契约内）；
 * - confidence 必须是 0..1 内的数值；reason 必填。
 *
 * confidence<0.7 人工确认、target_event_id 不存在降级 create、过去时间拒绝、重叠标冲突
 * 等 DESIGN.md:2511-2518 判定规则属于后续任务的仓库侧 Enforcement，不在本类断言范围。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DecisionParserTest {

    private fun parseOrFail(raw: String): Decision = DecisionParser.parse(raw)

    private fun assertRejected(raw: String, expectedInMessage: String? = null) {
        try {
            DecisionParser.parse(raw)
            fail("应当解析失败，但解析成功: $raw")
        } catch (expected: DecisionParseException) {
            if (expectedInMessage != null) {
                assertTrue(
                    "错误消息应包含 '$expectedInMessage'，实际: ${expected.message}",
                    expected.message?.contains(expectedInMessage) == true
                )
            }
        }
    }

    // ---------- 合法输入 ----------

    @Test
    fun parsesFullCreateDecisionWithAllPayloadFields() {
        val decision = parseOrFail(
            """
            {
              "action": "create",
              "target_event_id": null,
              "confidence": 0.85,
              "reason": "用户要求新增日程",
              "title": "团队周会",
              "due_text": "明天下午三点",
              "type": "schedule",
              "content": "准备演示材料",
              "due_raw": "明天下午三点"
            }
            """.trimIndent()
        )

        assertEquals(Action.CREATE, decision.action)
        assertNull(decision.targetEventId)
        assertEquals(0.85, decision.confidence, 1e-9)
        assertEquals("用户要求新增日程", decision.reason)
        assertEquals("团队周会", decision.title)
        assertEquals("明天下午三点", decision.dueText)
        assertEquals(ItemType.SCHEDULE, decision.type)
        assertEquals("准备演示材料", decision.content)
        assertEquals("明天下午三点", decision.dueRaw)
    }

    @Test
    fun parsesMinimalIgnoreDecisionWithOnlyRequiredFields() {
        val decision = parseOrFail(
            """{"action": "ignore", "confidence": 0.9, "reason": "广告消息"}"""
        )

        assertEquals(Action.IGNORE, decision.action)
        assertNull(decision.targetEventId)
        assertEquals(0.9, decision.confidence, 1e-9)
        assertEquals("广告消息", decision.reason)
        assertNull(decision.title)
        assertNull(decision.dueText)
        assertNull(decision.type)
        assertNull(decision.content)
        assertNull(decision.dueRaw)
    }

    @Test
    fun parsesUpdateDecisionWithTargetEventIdAndPayload() {
        val decision = parseOrFail(
            """
            {
              "action": "update",
              "target_event_id": 123,
              "confidence": 0.75,
              "reason": "会期顺延一天",
              "title": "牙医预约（改期）",
              "due_text": "周五上午十点",
              "type": "task",
              "content": "改到周五",
              "due_raw": "周五上午十点"
            }
            """.trimIndent()
        )

        assertEquals(Action.UPDATE, decision.action)
        assertEquals(123L, decision.targetEventId)
        assertEquals(0.75, decision.confidence, 1e-9)
        assertEquals(ItemType.TASK, decision.type)
        assertEquals("牙医预约（改期）", decision.title)
        assertEquals("周五上午十点", decision.dueText)
    }

    @Test
    fun passesDueRawThroughVerbatim() {
        val decision = parseOrFail(
            """
            {"action": "create", "confidence": 0.8, "reason": "r", "due_raw": "下周三晚上八点半"}
            """.trimIndent()
        )

        assertEquals("下周三晚上八点半", decision.dueRaw)
    }

    @Test
    fun acceptsConfidenceAtInclusiveBounds() {
        assertEquals(0.0, parseOrFail(
            """{"action": "ignore", "confidence": 0.0, "reason": "r"}"""
        ).confidence, 1e-9)
        assertEquals(1.0, parseOrFail(
            """{"action": "ignore", "confidence": 1.0, "reason": "r"}"""
        ).confidence, 1e-9)
    }

    @Test
    fun acceptsAllThreeActionValues() {
        assertEquals(Action.CREATE, parseOrFail(
            """{"action": "create", "confidence": 0.5, "reason": "r"}"""
        ).action)
        assertEquals(Action.UPDATE, parseOrFail(
            """{"action": "update", "confidence": 0.5, "reason": "r", "target_event_id": 7}"""
        ).action)
        assertEquals(Action.IGNORE, parseOrFail(
            """{"action": "ignore", "confidence": 0.5, "reason": "r"}"""
        ).action)
    }

    // ---------- 结构拒绝 ----------

    @Test
    fun rejectsMalformedJson() {
        assertRejected("""{"action": "create", "confidence": }""", "JSON")
    }

    @Test
    fun rejectsMarkdownFencedJson() {
        assertRejected(
            "```json\n{\"action\": \"ignore\", \"confidence\": 0.9, \"reason\": \"r\"}\n```"
        )
    }

    @Test
    fun rejectsExtraTextAfterJsonObject() {
        assertRejected(
            """{"action": "ignore", "confidence": 0.9, "reason": "r"} 以上是我的分析，请采纳"""
        )
    }

    @Test
    fun rejectsJsLineCommentTailAfterJsonObject() {
        // JSONTokener.nextClean 会跳过 // 注释；逐字符检查必须把它当额外正文拒绝。
        assertRejected(
            """{"action": "ignore", "confidence": 0.9, "reason": "r"} // note""",
            "额外正文"
        )
    }

    @Test
    fun rejectsJsBlockCommentTailAfterJsonObject() {
        assertRejected(
            """{"action": "ignore", "confidence": 0.9, "reason": "r"} /* note */""",
            "额外正文"
        )
    }

    @Test
    fun rejectsNonObjectRootElement() {
        assertRejected("""[{"action": "ignore", "confidence": 0.9, "reason": "r"}]""")
    }

    @Test
    fun rejectsEmptyInput() {
        assertRejected("   ")
    }

    // ---------- 字段级拒绝 ----------

    @Test
    fun rejectsUnknownActionValue() {
        assertRejected(
            """{"action": "link", "confidence": 0.9, "reason": "r"}""",
            "link"
        )
    }

    @Test
    fun rejectsUppercaseActionValue() {
        assertRejected("""{"action": "CREATE", "confidence": 0.9, "reason": "r"}""")
    }

    @Test
    fun rejectsUnknownField() {
        assertRejected(
            """{"action": "ignore", "confidence": 0.9, "reason": "r", "note": "额外字段"}""",
            "note"
        )
    }

    @Test
    fun rejectsMissingAction() {
        assertRejected("""{"confidence": 0.9, "reason": "r"}""", "action")
    }

    @Test
    fun rejectsMissingConfidence() {
        assertRejected("""{"action": "ignore", "reason": "r"}""", "confidence")
    }

    @Test
    fun rejectsMissingReason() {
        assertRejected("""{"action": "ignore", "confidence": 0.9}""", "reason")
    }

    @Test
    fun rejectsNonNumericConfidence() {
        assertRejected("""{"action": "ignore", "confidence": "high", "reason": "r"}""")
    }

    @Test
    fun rejectsConfidenceAboveOne() {
        assertRejected("""{"action": "ignore", "confidence": 1.5, "reason": "r"}""", "confidence")
    }

    @Test
    fun rejectsConfidenceBelowZero() {
        assertRejected("""{"action": "ignore", "confidence": -0.1, "reason": "r"}""", "confidence")
    }

    @Test
    fun rejectsNonIntegerTargetEventId() {
        assertRejected(
            """{"action": "update", "target_event_id": 12.5, "confidence": 0.9, "reason": "r"}""",
            "target_event_id"
        )
    }

    @Test
    fun rejectsStringTargetEventId() {
        assertRejected(
            """{"action": "update", "target_event_id": "123", "confidence": 0.9, "reason": "r"}""",
            "target_event_id"
        )
    }

    @Test
    fun rejectsUnknownItemTypeValue() {
        assertRejected(
            """{"action": "create", "confidence": 0.9, "reason": "r", "type": "event"}""",
            "type"
        )
    }

    @Test
    fun rejectsNonStringTitle() {
        assertRejected(
            """{"action": "create", "confidence": 0.9, "reason": "r", "title": 123}""",
            "title"
        )
    }

    @Test
    fun rejectsNonStringReason() {
        assertRejected("""{"action": "ignore", "confidence": 0.9, "reason": 42}""", "reason")
    }
}
