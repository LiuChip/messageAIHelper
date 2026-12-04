package com.example.qqaihelper.ai

/**
 * 把 [OpenAiCompatibleClient.from] 的配置解析推迟到第一次真实调用。
 *
 * 背景：AppGraph 的 analysisCoordinator 在组合根就装配 LlmClient；而
 * InputFragment 创建 ViewModel 时就会访问它。若此时用户尚未配置
 * API（新装机、纯手动记录使用），from() 的 typed 错误会把整个
 * Fragment 启动炸掉。
 *
 * 契约：构造零副作用、零 IO；第一次 [complete] 才解析配置——配置缺失
 * 的 [LlmException] 变成一次普通的「分析失败」，由调用方（ViewModel /
 * 通知重试）按既有错误路径处理，而不是进程崩溃。
 *
 * 并发：[lazy] 内建同步锁，多协程首发也只解析一次。
 */
class DeferredLlmClient(private val factory: () -> LlmClient) : LlmClient {
    private val delegate: LlmClient by lazy(factory)

    override suspend fun complete(system: String, user: String, timeoutMs: Long): String =
        delegate.complete(system, user, timeoutMs)
}
