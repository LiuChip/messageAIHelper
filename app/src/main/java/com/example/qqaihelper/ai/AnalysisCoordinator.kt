package com.example.qqaihelper.ai

import com.example.qqaihelper.AppLogger
import com.example.qqaihelper.data.AnalysisRequest
import com.example.qqaihelper.data.AnalysisResult
import com.example.qqaihelper.data.Clock
import com.example.qqaihelper.data.ItemRepository
import com.example.qqaihelper.data.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 统一分析入口（任务 10；DESIGN.md:1789-1913 铁律：所有分析路径必须附上全量有效日程）。
 *
 * 三条输入路径（NOTIFICATION / TEXT / DOCUMENT）共用这一个协调器；有效集与画像在
 * 入口内部查询——构造函数不提供 events 默认参数，调用方连「忘记注入」的机会
 * 都没有（DESIGN.md:1836-1863：❌ analyze(rawContent, events = emptyList())）。
 * 批量大小的取舍：一次 analyze 恰好查一次 queryEffective + 一次画像 top30，
 * 约 1ms 的查询换「永远不漏」；120 条紧凑 JSON ≈ 14–15KB ≈ 4–5k token，安全区。
 *
 * 本任务边界：查询 → 组装提示词 → 单次 LLM 调用 → [DecisionParser] 严格解析 →
 * 返回 AnalysisResult(decision, emptyList(), null)。代码侧判定（confidence<0.7
 * 进草稿、target 不存在降级、过去时间拒绝、重叠标冲突）是任务 11
 * DecisionApplier 的职责，协调器保持纯粹、不写草稿。
 *
 * 可观测性（第 2 层保障）：每次分析必打日志
 * `Analyze[$source] 注入日程 N 条 + 画像 M 条`，N/M 可人工核对。
 *
 * 失败契约：[LlmException]（传输/超时/非 2xx）与 [DecisionParseException]
 * （决策 JSON 非法）按原类型向上抛——调用方应捕获这两类并按保守路径处理
 * （DESIGN 1756-1766：任何失败都偏向保留，不偏向丢弃）。
 *
 * 线程契约：内部把 DB 查询与日志落盘切到 [Dispatchers.IO]，调用方即使在
 * Main 上调用也不会阻塞主线程（AppGraph 同一约定：绝不在主线程读 SQLite）。
 */
class AnalysisCoordinator(
    private val itemRepository: ItemRepository,
    private val profileRepository: ProfileRepository,
    private val llmClient: LlmClient,
    private val clock: Clock
) {

    suspend fun analyze(request: AnalysisRequest): AnalysisResult =
        withContext(Dispatchers.IO) {
            val now = clock.now()
            val effective = itemRepository.queryEffective(now)
            val profile = profileRepository.listTopN(now, AnalysisPrompt.PROFILE_LIMIT)
            AppLogger.d("Analyze[${request.source}] 注入日程 ${effective.size} 条 + 画像 ${profile.size} 条")
            val user = AnalysisPrompt.user(request, effective, profile)
            val raw = llmClient.complete(AnalysisPrompt.SYSTEM, user, TIMEOUT_MS)
            AnalysisResult(DecisionParser.parse(raw), emptyList(), null)
        }

    companion object {
        /** 单次补全超时（毫秒）。 */
        const val TIMEOUT_MS = 30_000L
    }
}
