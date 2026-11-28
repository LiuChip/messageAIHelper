# 实现规格说明（计划附属）

本说明只定义跨任务契约；执行步骤、测试命令与交付审查见 `2026-11-29-ai-schedule-rework.md`。未修改生产代码。

## 1. 最终架构与定案优先级

- 以 `/Users/liuchip/.hermes/projects/messageaihelper/DESIGN.md` 为唯一产品规格；其中明确标注“已取代/推翻”的早期方案不执行。全文已核对，重点为 DESIGN.md:382-459（实时与 Agent 分流）、728-924（SQLite 与有效性）、1101-1199（Kotlin 查询/参数化视图）、1375-1382（连续 3 轮无工具、每轮 60 秒）、1543-1913（过滤与铁律）、1994-2071（第三方开关）、2169-2326（自扩展）、2500-2518（决策）、2526-2575（批次）。
- DESIGN.md:2496 的早期“最大 10 轮”被 DESIGN.md:1378-1382 明确推翻；禁止重新引入 max_rounds=10。DESIGN.md:2303-2326 中生成工具的“沙箱测试”描述与人工闸门并列时，以 DESIGN.md:2273-2283、1994-2071 为准：不做自建沙箱，未审阅代码绝不执行。
- 输入范围固定为本任务批 0–7 的文字、通知、docx/PDF/Excel、拍照 OCR 和音频；不额外实现网页、Todoist 或聊天机器人。
- 继续 XML Views + MDC，AGP 9.4.1、minSdk 26、原生 SQLite；禁止 Room、Root、无障碍/GUI 自动化。Kotlin coroutines 沿用当前代码已有的 `kotlinx.coroutines` 路径；新增 AndroidX 依赖只允许 recyclerview/lifecycle/work-runtime/core 测试所需组件，不引入 Compose。
- `event 1—N item`；item 的 `schedule|task|memo` 共用一表；未归类用 `event_id=NULL`。
- 所有 SQLite 时间列统一存规范化 ISO-8601 UTC 字符串，格式固定为 `yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`（例如 `2027-01-15T06:08:00.000Z`），不使用 epoch milliseconds；固定宽度 UTC 格式可直接按字典序比较。`Clock.now():Long` 仍为计算提供 epoch milliseconds，仓库写库前转 ISO、读库后转 ISO，Long 只用于计算和仓库边界；DB 中绝不存 epoch。用户原始输入不丢。无日期一律在计算域取 `clock.now()+180 days` 后转 ISO 写入 `due`，`due_inferred=1`、`due_raw` 为原文（完全无时间线索时存原始全文）。明确日期 `due_inferred=0`。
- 通知、文字、文档都经 `AnalysisCoordinator.analyze`；每次从 SQLite 读取**全部**有效 item（无 top-N、无时间窗、无相似度筛选）及有效画像 top 30。空集也显式注入 `[]`。
- 通知分析是单次 LLM；整理才使用多轮 Agent；常见文件用预置 Python 工具，未知格式才走生成工具流程。
- 系统日历是可选同步目标，绝不作为有效日程事实源；应用 SQLite 才是事实源。
- Eta 代码在工作区不可见，因此只参考其职责边界，不虚构 Eta API：循环、工具目录、权限闸门、运行状态分别独立。执行批 3/5 时若取得 Eta 源码，先做差异记录，不把差异静默带入实现。

## 2. 核心 Kotlin 契约

包根均为 `com.example.qqaihelper`，以下相对 `app/src/main/java/com/example/qqaihelper/`。

```kotlin
enum class InputSource { NOTIFICATION, TEXT, DOCUMENT }
enum class ItemType { SCHEDULE, TASK, MEMO }
enum class Action { CREATE, UPDATE, IGNORE }
data class Decision(
  val action: Action, val targetEventId: Long?, val confidence: Double,
  val reason: String, val title: String?, val dueText: String?,
  val type: ItemType?, val content: String?, val dueRaw: String?
)
data class AnalysisRequest(
  val source: InputSource, val rawContent: String,
  val sourceApp: String?, val sourceSender: String?, val documentUri: String?
)
data class AnalysisResult(val decision: Decision, val itemIds: List<Long>, val draftId: Long?)
interface Clock { fun now(): Long }
```

```kotlin
class AnalysisCoordinator(
  private val itemRepository: ItemRepository,
  private val profileRepository: ProfileRepository,
  private val llm: LlmClient, private val clock: Clock
) {
  suspend fun analyze(request: AnalysisRequest): AnalysisResult
}
```

`Event` 的 `startAt/endAt/createdAt/updatedAt` 与 `Item` 的 `due/nextOccurrence/deletedAt/createdAt/updatedAt` 等 DB 时间字段均用 `String?`（`due` 按表约束为非空 `String`），值为上述规范化 ISO-8601 UTC；`Item` 字段完整一一对应 item 全部列。`Clock` 仍暴露 `Long` epoch，转换只发生在 repository/DB 边界。

`AnalysisCoordinator` 还必须构造并调用 `DecisionApplier.apply(request, decision, effectiveSnapshot)`；单次通知、文字和文档没有单独落库实现。

`analyze` 内先调用 `itemRepository.queryEffective(clock.now())` 和 `profileRepository.queryTop(30, clock.now())`，再构造请求；不存在可跳过查询的重载。输出只采纳严格 JSON。`confidence<0.7`、冲突、无效字段或低置信度更新均产生 draft；不存在 target 的 update 降级 create；过去时间拒绝写 item 并记录 rejected audit；ignore 不落 item 但落 audit。

```kotlin
interface LlmClient {
  suspend fun complete(system: String, user: String, timeoutMs: Long): String
}
interface AgentTool { val name: String; suspend fun execute(args: JSONObject): JSONObject }
interface AgentPermission {
  fun require(tool: String, phase: RunPhase)
}
enum class RunPhase { PROPOSE, APPLY, ROLLBACK }
data class RunProgress(val runId: String, val round: Int, val message: String)
class AgentLoop(
  private val model: LlmClient, private val catalog: ToolCatalog,
  private val permission: AgentPermission, private val runner: PythonRunner
) {
  suspend fun propose(input: String, onProgress: (RunProgress) -> Unit): String
}
```

Agent 每轮 60 秒；连续 3 轮无工具调用则取消并回滚，不使用固定最大轮数。PROPOSE 只允许只读工具和 staging 写入，APPLY/ROLLBACK 由用户动作单独授权。工具目录只暴露名字、扩展名、简述；不把源码塞入提示词。Android UI 不直接写整理 staging 数据。

## 3. 数据库契约

DB=`schedule.db`，v1 包含 `event/item/audit_log/draft/profile/capture_rule/tool/change_transaction/change_operation/reminder`；所有列表查询使用索引和明确排序。`v_joined_item` 只做连接；有效判定只存在于 `ItemRepository.EffectiveSql`，Python 通过只读桥调用同一查询结果，不复制条件。

`event`: id,title,category,status,start_at,end_at,merged_from,created_at,updated_at。
`item`: id,event_id,type,title,due,due_inferred,due_raw,next_occurrence,rrule,done,content,source_items,merged_into,deleted_at,source_app,source_sender,importance,ai_created,created_at,updated_at,calendar_event_id。

以上 `event` 的 `start_at/end_at/created_at/updated_at` 与 `item` 的 `due/next_occurrence/deleted_at/created_at/updated_at` 均为 SQLite `TEXT`，存规范化 ISO-8601 UTC 字符串；`due` 为 `TEXT NOT NULL`，其余可空时间列允许 `NULL`。有效集按同一格式的 ISO 字符串做字典序比较，不转换为 epoch 存库。

`draft`: id,source,raw_content,proposed_json,reason,status,created_at。
`audit_log`: id,action,item_id,transaction_id,reason,created_at。
`profile`: id,fact,confidence,source,last_used,use_count,expires_at,status,created_at。
`capture_rule`: package_name,enabled,keywords_json,keyword_mode,generic_enabled,generic_prompt。
`tool`: id,name,extensions_json,description,script_path,status,last_used,use_count,success_count,failure_count,sample_path,expected_sha256,builtin。
`change_transaction`: id,status,created_at,applied_at；`change_operation`: id,transaction_id,seq,forward_sql,inverse_sql,forward_args,inverse_args。
`rule_stat`: package_name,day,captured,keyword_hit,generic_judged,generic_kept，主键 `(package_name,day)`。
`reminder`: item_id UNIQUE,trigger_at,request_code,status。

有效 SQL：

```sql
SELECT * FROM v_joined_item
WHERE deleted_at IS NULL AND merged_into IS NULL AND done=0
 AND (event_status IS NULL OR event_status!='archived')
 AND COALESCE(next_occurrence,due)>=:now
 ORDER BY COALESCE(next_occurrence,due),id;
```

`queryEffective(now:Long)` 是唯一的仓库时间契约：调用方传 epoch milliseconds，仓库在边界将 `now` 转成规范化 ISO-8601 UTC 后通过 `:now` 参数绑定；不按 epoch 比较，不加额外时间过滤或 top-N。

重复项只维护 next_occurrence；支持 `FREQ=DAILY;INTERVAL=n`、`FREQ=WEEKLY;BYDAY=MO,...;INTERVAL=n`，可选 `UNTIL=2027-01-15T06:08:00.000Z`（与 DB 相同的规范化 ISO-8601 UTC，不使用 epochMs），不实现完整 iCalendar。所有写操作事务内更新所属 event：有有效子项则 active，否则 archived；空事件允许 active（用户刚建容器）。

迁移只执行一次：数据库不存在时读取外部及私有 `memo_list.txt`，复用 MemoParser 的块解析；分类日程→SCHEDULE，否则 MEMO；原“时间”是记录创建时间，不伪造为明确 due；无明确执行时间统一 180 天推断。标题=摘要；正文、关键信息、智能建议拼接进 content，并保留来源/发送人/重要性。事务成功后原文件原子重命名 `.bak`，失败 DB 删除可重试；同内容 `.bak` 不重复导入。

## 4. 文档、工具与 Python 边界

内置 bootstrap 解压到 `filesDir/termux`；解释器为 `$PREFIX/bin/python`，`.py` 只作为解释器数据读取。生产 APK 不启动 Termux App、不调用 Root，也不模拟任何 UI。进程并发 1、后台线程优先级、用完退出、stdout/stderr 上限 64KiB、文档工具 90 秒超时。运行时依赖安装必须用户发起；禁止任意 shell 字符串，参数用 argv。

Python 工具 stdout 只返回 `{"ok":true,"text":"...","images":[]}` 或 `{"ok":false,"error":"..."}`。内置 docx→Markdown 只提取段落、表格顺序与图片；用户先看到结果，再确认交给 Analyzer。PDF/Excel/OCR 在批 7 实现。

第三方工具默认禁止；开关开启必须展示 DESIGN 2032–2045 的风险文字。新导入或 Agent 生成工具均为 pending，不能执行；用户审阅源码后启用。失效保留脚本和样本，不自动删除。Agent 生成脚本必须先审阅后入库，不能“先试运行再确认”。

## 5. 测试与质量门槛

每个行为先写失败测试，保留失败输出，再最小实现。普通 JVM 用 JUnit4 + Robolectric 4.16.1（若与 AGP 9.4.1 实测不兼容，只把 Android 资源/SQLite 测试移到 instrumented，不改业务契约）；SQLite 迁移与 SQL 一律 `connectedDebugAndroidTest`。使用已连接 API 26+ 设备，命令 `./gradlew :app:connectedDebugAndroidTest`；无设备时明确标记批次未验收，不能以单元测试替代。

每批结束跑 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`，有设备再跑 connected；执行真实端到端样例，并将输出、设备/Android 版本、APK 路径记录到该批交付说明。审查分两阶段：先逐条对照本计划/DESIGN，再检查并发、数据丢失、权限、取消、UI 生命周期、敏感日志与测试有效性。不得用截图或 mock 成功代替真实集成。

## 6. 已识别的规格歧义与落地选择（执行时不得静默扩展）

1. DESIGN.md:958-967 对“中等模糊 30 天”仍写“由主人定”；本任务明确的是“无日期 now+180 天”。计划只把**完全无日期**固定 180 天；有“过几天/月底”等线索时由代码日期解析，仍无法得出日期的统一 180 天并标 inferred，不另造 30 天档。
2. DESIGN.md:1427 可把旧“时间”映到 due，但旧代码它是保存时间而非执行时间。为避免伪造明确日程，迁移一律视为无明确执行日期：保留原 created_at（转换为 ISO UTC TEXT），在计算域求 now+180 天再转 ISO UTC TEXT 写 due、inferred=1、due_raw 保留原始块；旧时间断言必须比较转换后的时间戳，不能期待 DB 中存 epoch。这是保守选择，需产品确认是否要让旧“日程”解析正文中的明确时间。
3. 最终 Decision 只有 create/update/ignore；DESIGN 早期 link 和整理 attach 不进入单次 Decision。update 的“补字段”数据结构未在最终 JSON 完整定义，计划用 `title/dueText/type/content/dueRaw` 最小集，不擅自支持任意列更新。
4. `item` 只有 due/next_occurrence，没有显式 end_at；冲突检测默认 60 分钟，长事件范围只能存 content/event.end_at。若需逐 item 自定义时长，应作为新规格变更，而不是执行时隐式加字段。
5. Eta 源在当前工作区不可见，无法核对真实 AgentLoop API；计划已把“四边界”写成可测接口，取得源码后必须做映射审查。
6. Termux 自定义 bootstrap、中文 OCR 引擎/模型、whisper.cpp Android 集成及供应商 STT endpoint 都需要锁版本和真机构建验证；DESIGN 未指定具体 commit/模型，计划要求执行时固定并记录，不在文档中编造 hash。
7. DESIGN 同时说 Python 直改共享 DB 与 UI 预览隔离。计划采用 PROPOSE staging + APPLY 短事务，不让 Agent 在长循环中直接改正式表；这是对两项约束的组合实现。
8. 系统日历在旧实现中是主要输出，但最终铁律要求自有有效集。计划将日历同步降级为可选输出；是否保留及账户选择 UI 尚需确认，不影响 SQLite 主流程验收。
