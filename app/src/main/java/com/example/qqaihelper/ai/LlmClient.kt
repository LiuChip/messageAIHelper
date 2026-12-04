package com.example.qqaihelper.ai

/**
 * LLM 传输客户端契约（DESIGN 决策抽取链路的传输层，任务 9）。
 *
 * 失败面选择：受控异常 [LlmException]（而非 sealed Result）。
 * 原因：
 * - DESIGN 契约的返回类型就是 `String`（content），不额外包装成功分支；
 * - 调用方（后续任务的 AnalysisCoordinator/协程链路）在协程上下文中用
 *   try/catch 收集失败最直接，且失败类型统一为一种受控异常便于审计与
 *   降级（失败 → 人工草稿，不自动应用任何变更）；
 * - 所有传输失败（HTTP 非 2xx、超时、IO、响应畸形、配置缺失）都映射为
 *   [LlmException]，异常消息不携带密钥（REVIEW：密钥日志不打印 key）。
 */
class LlmException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 同步语义的单轮补全：system + user 两条消息，返回模型 content 文本。 */
interface LlmClient {
    suspend fun complete(system: String, user: String, timeoutMs: Long): String
}
