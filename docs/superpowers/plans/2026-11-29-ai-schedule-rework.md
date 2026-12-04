# AI 日程助手完整改造实施计划（批 0–7）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不丢旧备忘、不牺牲有效日程完整性的前提下，将现有通知归档应用改造为可录入、可提醒、可整理、可扩展工具且可审计回滚的 AI 日程助手。

**Architecture:** XML Views + 原生 SQLite；event/item 单一事实源，通知/文字/文档汇入强制注入全部有效条目的 `AnalysisCoordinator`。整理使用受权限和事务约束的 Python Agent，文档使用内置 Python 工具；Eta 仅作为 AgentLoop、工具目录、权限、运行状态四边界的参考，不虚构其代码接口。

**Tech Stack:** Kotlin、XML + MDC-Android、SQLiteOpenHelper、JUnit4、Robolectric 4.16.1、AndroidX instrumented test、OkHttp、Termux bootstrap/Python；AGP 9.4.1、minSdk 26。禁止 Room、Compose 强制迁移、Root、无障碍或 GUI 自动化。

**规格与审查入口:** `/Users/liuchip/.hermes/projects/messageaihelper/DESIGN.md`（完整定案）；[实现规格说明](2026-11-29-ai-schedule-rework-design-notes.md)（跨任务接口、数据库、Python、安全与测试契约）。冲突时采用 DESIGN 明确标为最终的规则，尤其 DESIGN.md:1378-1382 覆盖 :2496 的 10 轮建议。每批可测试交付，但不得跳过前一批验收。

**统一约定:** 下文相对 `app/` 的生产路径从 `src/main/` 开始，测试从 `src/test/` 或 `src/androidTest/` 开始；Kotlin 包根 `com.example.qqaihelper`。`P=src/main/java/com/example/qqaihelper`，`R=src/main/res`，`U=src/test/java/com/example/qqaihelper`，`I=src/androidTest/java/com/example/qqaihelper`。命令均在仓库根执行。所有步骤勾选前必须真实完成；失败输出保留在对应 `docs/superpowers/plans/evidence/batch-N/`。

**TDD 与提交约定:** 每个任务先 RED（新增断言在旧实现上失败），再 GREEN（最小实现），随后运行指定回归并单独提交；不得一次提交多个任务。测试类/方法名与路径必须原样使用。数据库测试在真实 Android SQLite 上跑；纯 JSON/时间/状态机可用 JVM。无连接设备时 connected 任务与批次不得标为已验收。

---

## 批 0：数据库、迁移、有效集与后台维护（任务 1–7）

### 任务 1：锁定测试工具链与基线

**Files:** Modify `app/build.gradle.kts`、`gradle/libs.versions.toml`；Create `docs/superpowers/plans/evidence/batch-0/baseline.txt`。

- [ ] **RED/基线：** 运行 `./gradlew :app:testDebugUnitTest :app:assembleDebug`；把完整命令、退出码和现有 4 个测试类结果写入 `docs/superpowers/plans/evidence/batch-0/baseline.txt`。若基线失败，先记录原始错误，不得借本改造暗改无关行为。
- [ ] **RED：** 在 `app/build.gradle.kts` 的 `testImplementation`/`androidTestImplementation` 断言依赖清单中检查 `org.robolectric:robolectric:4.16.1` 和 `androidx.test:core-ktx:1.6.1`；首次运行 `./gradlew :app:dependencies --configuration debugUnitTestRuntimeClasspath`，预期缺少 Robolectric。
- [ ] **GREEN：** 只在测试配置加入 `testOptions { unitTests.isIncludeAndroidResources = true }`、`testImplementation("org.robolectric:robolectric:4.16.1")`、`testImplementation("androidx.test:core-ktx:1.6.1")`；保留 JUnit4、minSdk 26 与全部生产依赖。若 Robolectric 与 AGP 9.4.1 不兼容，移除 Robolectric，仅把 Android 资源测试移到 androidTest，并在证据中记录实际错误。
- [ ] **VERIFY：** 运行基线两条命令和 `./gradlew :app:connectedDebugAndroidTest`；无设备时记录 `adb devices` 空列表并暂停批次验收。
- [ ] **COMMIT：** `git add app/build.gradle.kts gradle/libs.versions.toml docs/superpowers/plans/evidence/batch-0 && git commit -m "test: establish schedule rework test harness"`。

### 任务 2：建立原生 SQLite schema 与模型

**Files:** Create `P/data/Models.kt`、`P/data/ScheduleDbHelper.kt`、`I/data/ScheduleDbHelperTest.kt`。

- [ ] **RED：** 新建 `ScheduleDbHelperTest.schemaCreatesConstraintsViewsAndIndexes()`，用 `ApplicationProvider.getApplicationContext<Context>()` 创建 helper，查询 `sqlite_master` 断言 `event/item/v_joined_item/v_event_summary` 存在；用 `ContentValues` 插入 `type='invalid'`、`due=null` 各断言 `SQLiteConstraintException`；断言 `PRAGMA foreign_keys` 为 1。运行 `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.qqaihelper.data.ScheduleDbHelperTest`，预期类不存在。
- [ ] **GREEN：** `Models.kt` 定义附属说明的 `Clock/ItemType/InputSource/Action/Decision/AnalysisRequest/AnalysisResult`，以及 `Event(id:Long,title:String,category:String?,status:String,startAt:String?,endAt:String?,createdAt:String,updatedAt:String?)`、`Item`（完整对应 item 全部列；`due:String`、`nextOccurrence/deletedAt/createdAt/updatedAt` 等时间字段按可空性使用 `String`/`String?`，不得使用 `Long` 保存 DB 时间）。所有 DB 时间值使用附属说明规定的规范化 ISO-8601 UTC 字符串，`Clock.now():Long` 只在计算和仓库边界使用并负责转换。`ScheduleDbHelper(context)` 使用 `DATABASE_NAME="schedule.db"`、`DATABASE_VERSION=1`，在 `onConfigure` 开 foreign keys/WAL，在 `onCreate` 执行附属说明全部表、索引、视图；`onUpgrade` 对未知版本抛错而非静默删库。
- [ ] **VERIFY：** 重跑指定 instrumented 测试，预期约束与视图断言全绿；再查 item 外键 `ON DELETE SET NULL` 与 `v_event_summary` 的计数。
- [ ] **REVIEW：** 规格审查逐列对照 DESIGN.md:1201-1280；质量审查检查 SQL 注入、CLOSE、WAL 和 NOT NULL，不接受 Room。
- [ ] **COMMIT：** `git add app/src/main/java/com/example/qqaihelper/data app/src/androidTest/java/com/example/qqaihelper/data/ScheduleDbHelperTest.kt && git commit -m "feat: add native schedule database schema"`。

### 任务 3：旧 memo 真实迁移且可重试

**Files:** Create `P/data/LegacyMemoMigrator.kt`、`I/data/LegacyMemoMigratorTest.kt`；Modify `P/StorageHelper.kt` 仅增加只读候选路径 API。

- [ ] **RED：** `LegacyMemoMigratorTest` 建临时外部/私有 memo 文件，内容含来源、发送人、分类、时间、重要性、摘要、多行关键信息/智能建议/内容。`migratesAllFieldsAndRenamesSource()` 固定 `now=1_800_000_000_000L`，断言两条 item、`event_id=null`、摘要为 title、原文关键信息不丢；无明确日期项在计算域以 `now+180*24*60*60*1000` 求值，再转成规范化 ISO-8601 UTC 字符串与 DB 的 `due` 比较，同时断言 `due_inferred=1`、`due_raw` 为原文；旧“时间”写入 `created_at` 前也转成 ISO，断言比较转换后的时间戳而非 epoch 文本，且 DB 不存 epoch milliseconds。断言源文件只变 `.bak`。先运行并看到 `Unresolved reference: LegacyMemoMigrator`。
- [ ] **GREEN：** 实现 `LegacyMemoMigrator(context, helper, clock)` 的 `migrateIfNeeded(): MigrationResult(count:Int,backupPaths:List<String>)`：DB 不存在且未迁移才执行，复用 `MemoParser.splitMemos` 和字段规则；逐条在单事务写入，提交后原子 rename；失败关闭并删除半成品 DB，使下次可重试。日程分类映射 SCHEDULE，其余 MEMO；旧“时间”仅写 created_at，不冒充明确 due。
- [ ] **RED→GREEN：** 增 `rollbackDoesNotLeavePartialDatabase()` 和 `existingBackupIsNotImportedTwice()`：第二条注入故障、重复调用；断言没有半条记录、`.bak` 不重复导入。重跑整个 `LegacyMemoMigratorTest`。
- [ ] **REVIEW：** 规格审查检查 DESIGN.md:1411-1449 的字段映射；质量审查模拟 rename 失败、空文件、外部不可读和进程中断，禁止删除原文。
- [ ] **COMMIT：** 添加上述三个生产/测试文件，提交 `feat: migrate legacy memos into sqlite safely`。

### 任务 4：Item/Event 仓库与唯一有效集定义

**Files:** Create `P/data/ItemRepository.kt`、`P/data/EventRepository.kt`、`I/data/ItemRepositoryTest.kt`。

- [ ] **RED：** `ItemRepositoryTest.effectiveQueryImplementsAllFiveRules()` 插入 DESIGN.md:1308-1333 的 9 条样本（正常、重复、过期、完成、软删、合并、归档），固定 now，断言仅 4 个预期 id；`dueInferenceUsesExactly180Days()` 断言 180 天和 due_raw；`crudIsSoftDeleteAndTransactional()` 断言创建/更新/完成/软删可查询且物理记录仍在。先运行，预期仓库不存在。
- [ ] **GREEN：** 实现 `ItemRepository.EffectiveSql`（附属说明 SQL 原文，精确语义为 `COALESCE(next_occurrence,due)>=:now`）、`queryEffective(now:Long):List<Item>`、`create(item:Item):Long`、`update(item:Item)`、`setDone(id:Long,done:Boolean,now:Long)`、`softDelete(id:Long,now:Long)`、`get(id:Long):Item?`。仓库统一接收 `Long` epoch 作为 `now`，在边界转换为规范化 ISO-8601 UTC 并用 `:now` 参数绑定；模型和 DB 的时间列为 ISO `String`，不得把 epoch 写库。全部 rawQuery 使用参数绑定，不加时间过滤或 top-N。`EventRepository` 实现 `create/rename/attach/detach/listWithSummary`，写操作同事务刷新 archive 状态。
- [ ] **VERIFY：** 运行 `ItemRepositoryTest`，再用 SQL 插入规范化 ISO-8601 UTC 的 `next_occurrence` 未来但 due 过去的 schedule，断言仍有效且按字典序比较；task/memo 不使用重复例外。
- [ ] **REVIEW：** 规格审查确认没有时间窗/top-N/系统日历读取；质量审查检查 Cursor 关闭、整数/布尔映射、归档反转和并发写事务。
- [ ] **COMMIT：** `git add app/src/main/java/com/example/qqaihelper/data/ItemRepository.kt app/src/main/java/com/example/qqaihelper/data/EventRepository.kt app/src/androidTest/java/com/example/qqaihelper/data/ItemRepositoryTest.kt && git commit -m "feat: centralize effective schedule queries"`。

### 任务 5：重复日程推进与事件自动归档

**Files:** Create `P/data/RecurrenceCalculator.kt`、`P/data/MaintenanceRepository.kt`、`U/data/RecurrenceCalculatorTest.kt`、`I/data/MaintenanceRepositoryTest.kt`。

- [ ] **RED：** `RecurrenceCalculatorTest` 参数化测试每天、每周多 BYDAY、INTERVAL=2、UNTIL 边界、跨 DST（注入 `TimeZone`），方法 `next(after:Long,firstDue:Long,rule:String,zone:TimeZone):Long?`；旧代码预期 unresolved。`MaintenanceRepositoryTest.maintainAdvancesAndArchives()` 断言过期重复项推进、无有效子项事件 archived、新增有效子项恢复 active。
- [ ] **GREEN：** 实现附属说明限定的 DAILY/WEEKLY 文法，`UNTIL` 与 `next_occurrence` 均使用规范化 ISO-8601 UTC 字符串，计算时在边界与 `Long` epoch 互转，不写 epoch 到 DB；非法 RRULE 抛 `IllegalArgumentException` 并保留原数据；`MaintenanceRepository.maintain(now:Long):Int` 单事务推进并归档，返回变化数，不用完整 RRULE 库。
- [ ] **VERIFY：** 运行两个测试和任务 4 回归，断言 `due` 首次时间不被推进改写。
- [ ] **REVIEW：** 检查 DST、UNTIL、空事件例外、事务失败不部分推进。
- [ ] **COMMIT：** 添加五个文件，提交 `feat: maintain recurrences and event archive state`。

### 任务 6：接入每日 WorkManager，而不是轮询 Service

**Files:** Modify `app/build.gradle.kts`、`P/BootReceiver.kt`；Create `P/data/MaintenanceWorker.kt`、`P/data/MaintenanceScheduler.kt`、`I/data/MaintenanceSchedulerTest.kt`。

- [ ] **RED：** `MaintenanceSchedulerTest.schedulesUniqueDailyWork()` 用 `WorkManager.getTestInstance` 或 instrumented `WorkManagerTestInitHelper` 初始化，调用两次 `schedule(context)`，断言唯一 periodic work `schedule_maintenance`、约束不要求充电（紧急分析不能推迟），worker 调 `maintain(clock.now())`。先因依赖/类缺失失败。
- [ ] **GREEN：** 添加与 AGP/Kotlin 兼容的 `androidx.work:work-runtime-ktx:2.10.1`；Worker 返回 success/retry，调度 `PeriodicWorkRequestBuilder<MaintenanceWorker>(24, HOURS)`、`ExistingPeriodicWorkPolicy.UPDATE`；BootReceiver 在 BOOT_COMPLETED 后仅重新 schedule，不创建常驻轮询。
- [ ] **VERIFY：** 运行 `MaintenanceSchedulerTest`、任务 5 测试及 lint；测试 worker 异常返回 retry 且数据库事务回滚。
- [ ] **REVIEW：** 检查 reboot、进程重启、重复调度和取消行为；禁止精确前台定时轮询。
- [ ] **COMMIT：** 提交 `feat: schedule daily schedule maintenance`。

### 任务 7：批 0 真实交付与双阶段审查

**Files:** Create `P/AppGraph.kt`、`I/AppGraphMigrationTest.kt`、`docs/superpowers/plans/evidence/batch-0/delivery.md`；Modify `P/HomeActivity.kt` 仅在 `onCreate` 调用 AppGraph 初始化。

- [ ] **RED：** `AppGraphMigrationTest.coldStartMigratesBeforeAnyUiRead()` 先放 memo，再创建 `AppGraph(context)`，断言迁移后 UI 所用 repository 读到全部 item，第二次初始化 count 不翻倍。先失败。
- [ ] **GREEN：** `AppGraph` 提供单例 db/helper/repositories/clock，并在 IO 线程初始化迁移；HomeActivity 用 lifecycleScope 启动后刷新，不在主线程读 SQLite。不得在此批把新生产分析写回文本。
- [ ] **VERIFY：** 运行 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest`，记录设备型号/API/APK 路径；真机安装后冷启动两次，核对 memo 数量与 `.bak`。
- [ ] **双审查：** 规格审查逐项勾选 DESIGN 批 0 ①–④；质量审查做迁移中断、重复冷启动、9 类有效样本、重复推进、并发读写。发现项修复并重跑，不可只写“通过”。
- [ ] **COMMIT：** 提交 `feat: deliver verified sqlite foundation`，并将命令摘要写 delivery.md。

---

## 批 1：四栏、统一分析、可见结果、提醒、撤销与 P0 UI（任务 8–15）

### 任务 8：四栏 XML 导航壳与 DayNight

**Files:** Modify `P/HomeActivity.kt`、`R/layout/activity_home.xml`、`R/values/themes.xml`、`R/values-night/themes.xml`、`R/menu/home_bottom_nav.xml`、`app/src/main/AndroidManifest.xml`；Create `P/ui/ScheduleFragment.kt`、`P/ui/InputFragment.kt`、`P/ui/ToolsFragment.kt`、`P/ui/SettingsFragment.kt`、`U/ui/HomeNavigationTest.kt`。

- [ ] **RED：** Robolectric `HomeNavigationTest` 启动 launcher，断言 BottomNavigationView 四项 id 为 schedule/input/tools/settings；逐项点击后 `supportFragmentManager.findFragmentById(R.id.fragmentContainer)` 类型正确，重建后保留选中项；主题 parent 为 `Theme.Material3.DayNight.NoActionBar`。
- [ ] **GREEN：** HomeActivity 只承担导航；用四个 Fragment 和 `BottomNavigationView.setOnItemSelectedListener`，默认 schedule，savedInstanceState 恢复。旧 Main/Settings/AiOptions/LogViewer 通过设置入口启动，暂不删除。改 DayNight 并新增四栏字符串中英文。
- [ ] **VERIFY：** 运行 HomeNavigationTest 和 assemble；minSdk 26 真机验证深/浅主题、旋转、返回键。
- [ ] **REVIEW：** 对照 DESIGN.md:80-210；质量检查 Fragment 重复叠加、状态恢复和无 Compose。
- [ ] **COMMIT：** 提交 `feat: add four tab material navigation shell`。

### 任务 9：OpenAI/本地 LlmClient 与严格决策解析

**Files:** Create `P/ai/LlmClient.kt`、`P/ai/OpenAiCompatibleClient.kt`、`P/ai/DecisionParser.kt`、`U/ai/DecisionParserTest.kt`、`U/ai/OpenAiCompatibleClientTest.kt`；Modify `P/AiOptionsActivity.kt` 只暴露现有配置读取。

- [ ] **RED：** `DecisionParserTest` 覆盖合法 create/update/ignore、Markdown fence 拒绝、缺 confidence、非数值、未知 action、越界 confidence；`OpenAiCompatibleClientTest` 用 OkHttp MockWebServer 验证 Authorization、model、temperature、timeout、错误码，不打印 key。
- [ ] **GREEN：** `DecisionParser.parse(raw:String):Decision` 只接受单个 JSON object 和 DESIGN.md:2500-2508 字段，额外正文拒绝；`OpenAiCompatibleClient` 实现附属 LlmClient，复用现有 api_url/key/model 与 LocalLlmManager endpoint，不在 NotificationListener 内复制网络代码。
- [ ] **VERIFY：** 运行两个测试，断言 HTTP 401/500 和超时抛受控 `LlmException`；空 choices 不崩溃。
- [ ] **REVIEW：** 检查密钥日志、TLS 配置不被放松、云端/本地同一契约。
- [ ] **COMMIT：** 提交 `feat: isolate llm transport and decision parsing`。

### 任务 10：统一分析入口强制全量有效集和画像

**Files:** Create `P/ai/AnalysisPrompt.kt`、`P/ai/AnalysisCoordinator.kt`、`P/data/ProfileRepository.kt`、`P/data/DraftRepository.kt`、`I/ai/AnalysisCoordinatorTest.kt`。

- [ ] **RED：** instrumented 测试用真实 DB + fake LlmClient 捕获 system/user；分别传 NOTIFICATION/TEXT/DOCUMENT，断言每次都调用 `queryEffective(now)`、全部有效 item 以 JSON 数组出现（包括远期且无 top-N）、空集为 `[]`、画像仅有效 top30；日志含 `Analyze[$source] 注入日程 N 条 + 画像 M 条`。先编译失败。
- [ ] **GREEN：** 按附属签名实现 `AnalysisCoordinator.analyze`；`AnalysisPrompt` 固定“先读有效集再输入”和 create/update/ignore 输出（不采用 DESIGN 早期 link 决策）；ProfileRepository/DraftRepository 提供最小真实 CRUD。分析只在协调器内查 DB，不提供 events 默认参数或绕过入口。
- [ ] **VERIFY：** 运行测试并额外塞入 120 个有效 item，fake 捕获 120 个 id；从系统 CalendarContract 放假事件，断言它不出现在 prompt。
- [ ] **REVIEW：** 对照 DESIGN.md:1789-1913、1936-1956；质量检查批量调用仍用同一协调器、查询顺序和敏感正文日志。
- [ ] **COMMIT：** 提交 `feat: enforce effective context for every analysis path`。

### 任务 11：代码侧决策、冲突与草稿应用

**Files:** Create `P/ai/DecisionApplier.kt`、`P/data/ConflictDetector.kt`、`I/ai/DecisionApplierTest.kt`。

- [ ] **RED：** 测试矩阵：`<0.7` 进 draft；update 不存在 target 改 create；过去 due 拒绝且无 item；区间重叠只标 conflict/draft 不覆盖；ignore 仅 audit；合法 create 落 item；合法 update 只补目标 event/内容且保留原字段；无日期 create 严格 now+180 天并保 due_raw。
- [ ] **GREEN：** `DecisionApplier.apply(request,decision,effectiveSnapshot):AnalysisResult` 在 DB 事务执行；`ConflictDetector` 用 `[start,end)` 区间相交（无结束默认 60 分钟），不写系统日历；目标 event/id 用真实 SQL 校验，冲突 reason 进入 draft/audit。
- [ ] **VERIFY：** 跑完整矩阵和任务 10 回归，断言非法 JSON 永不清空现有 item。
- [ ] **REVIEW：** 对照 DESIGN.md:2500-2518；质量检查 update 非存在降级、draft 原子性、过去时间采用注入 Clock。
- [ ] **COMMIT：** 提交 `feat: validate ai decisions before persistence`。

### 任务 12：文字录入端到端与通知接真实协调器

**Files:** Create `P/ui/InputViewModel.kt`、`P/ui/InputFragment.kt`（替换壳）、`R/layout/fragment_input.xml`、`I/ai/TextInputIntegrationTest.kt`；Modify `P/QQNotificationListener.kt`、`P/AppGraph.kt`。

- [ ] **RED：** `TextInputIntegrationTest` 用 fake LLM 返回 create，点击 fragment 分析，断言真实 SQLite 新 item、进度状态和可点击结果；notification 测试投递 StatusBarNotification 后捕获同一 fake 请求含有效 item，旧 8 字段文本不再被接受。
- [ ] **GREEN：** InputViewModel 调用 AppGraph.analysisCoordinator；InputFragment 包含 OutlinedTextInput、分析按钮、进度、结果/草稿入口，空文本禁用。通知服务保留权限/白名单/10 秒去重/Webhook/本地模型生命周期，将 `sendToAI/buildSystemPrompt/handleAiResponse/saveMemo/queryUpcomingEvents/detectConflict` 的旧链路替换为协调器调用；禁止继续 append memo_list.txt。
- [ ] **VERIFY：** 跑 TextInputIntegrationTest、原 MessageFilter/ScheduleWindow 回归；真机发文字和测试通知，重启后 item 仍在。
- [ ] **REVIEW：** 搜索生产代码确认三条输入没有另建 LLM 路径；质量检查 Service 销毁取消协程、10 秒去重不丢不同来源同文消息。
- [ ] **COMMIT：** 提交 `feat: route text and notifications through unified analysis`。

### 任务 13：事件分组日程页、今日审计与搜索入口可见性

**Files:** Create `P/ui/ScheduleAdapter.kt`、`P/ui/ScheduleViewModel.kt`、`P/ui/ScheduleFragment.kt`（替换壳）、`R/layout/fragment_schedule.xml`、`R/layout/item_event.xml`、`R/layout/item_schedule.xml`、`U/ui/ScheduleViewModelTest.kt`；Modify `R/values*/strings.xml`。

- [ ] **RED：** `ScheduleViewModelTest` 给两个 event、未归类 item、完成 task、今日 create/update/ignore audit，断言 grouped rows、schedule/task 计数、task_done、未归类组、今日“新增/忽略/修改”分别出现；空 DB 显示空态。先失败。
- [ ] **GREEN：** ViewModel 从 EventRepository.listWithSummary + ItemRepository 查询组装不可变 UI state；XML RecyclerView 按事件容器显示，支持 task done checkbox、due_inferred 的“时间待确认”chip、顶部搜索框和“整理”按钮（按钮此批显示禁用并标注后续批 3，不伪造成功）。
- [ ] **VERIFY：** 运行测试及 fragment 重建测试；真机确认新增通知后 `onResume` 刷新、忽略可在今日记录看到。
- [ ] **REVIEW：** 对照 DESIGN.md:604-726、1385-1409；质量检查 adapter 稳定 id、点击位置不过期、主线程无 DB。
- [ ] **COMMIT：** 提交 `feat: show grouped schedule and daily audit results`。

### 任务 14：AlarmManager 本地提醒与 AI 一键撤销

**Files:** Create `P/reminder/ReminderScheduler.kt`、`P/reminder/ReminderReceiver.kt`、`P/reminder/ReminderNotifier.kt`、`P/data/AiUndoRepository.kt`、`I/reminder/ReminderSchedulerTest.kt`、`I/data/AiUndoRepositoryTest.kt`；Modify `AndroidManifest.xml`、`P/data/DecisionApplier.kt`、`P/ui/ScheduleFragment.kt`、`P/BootReceiver.kt`。

- [ ] **RED：** Reminder 测试验证 schedule/create/update/done/delete/cancel/boot reschedule，requestCode 稳定，过去时间不响；API 31+ 无精确权限时 fallback `setAndAllowWhileIdle` 并可见提示。Undo 测试一次 AI 事务建 3 条，撤销后三条 soft delete、audit 记录，用户手动建的不撤销。
- [ ] **GREEN：** `ReminderScheduler.sync(item:Item)` 用 PendingIntent FLAG_IMMUTABLE+UPDATE_CURRENT，数据含 itemId；Receiver 从 DB 再校验有效且未完成再通知，点击打开日程。DecisionApplier 同事务写 reminder；AiUndoRepository `undoLatestBatch():Int` 只软删同一 audit transaction 且 `ai_created=1` 的 item 并取消提醒；BootReceiver 重建未来提醒。
- [ ] **VERIFY：** instrumented 全绿；真机 API 26+ 实测重启、完成、撤销后提醒不残留，通知渠道可见。
- [ ] **REVIEW：** 检查权限降级、ID 碰撞、重复广播、撤销幂等；不请求 Root/后台弹窗。
- [ ] **COMMIT：** 提交 `feat: add local task reminders and ai undo`。

### 任务 15：修应用选择四 bug，批 1 端到端验收

**Files:** Create `P/ui/AppPickerDialog.kt`、`P/ui/AppPickerAdapter.kt`、`U/ui/AppPickerDialogTest.kt`、`docs/superpowers/plans/evidence/batch-1/delivery.md`；Modify `P/MainActivity.kt:240-265`、`R/layout/dialog_app_picker.xml`、`R/layout/item_app_choice.xml`。

- [ ] **RED：** Robolectric 提供同名 QQ/QQ HD、厂商 FLAG_SYSTEM 短信和普通应用，断言 label+package 两行、搜索 label/package、勾选状态过滤后不丢、默认隐藏系统应用、开关后显示系统应用；过滤规则候选也显示包名。
- [ ] **GREEN：** AppPickerDialog 用 RecyclerView + EditText TextWatcher + Switch，移除 `FLAG_SYSTEM==0` 硬过滤，仅排除本应用；保存 `monitored_packages` 为去重排序包名；MainActivity 的旧多选 dialog 改为该组件。
- [ ] **VERIFY：** 跑 AppPickerDialogTest 和 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest`；真机走“通知/文字→分析→分组显示→提醒→撤销→草稿冲突”。
- [ ] **双审查：** 逐条验收 DESIGN 批 1 ⑤–⑪ 和四个 UI bug；质量审查 LLM 错误、低置信度、日历无权限、service 重启、提醒重启、撤销幂等，记录证据。
- [ ] **COMMIT：** 提交 `fix: complete searchable app picker and batch one delivery`。

---

## 批 2：搜索、编辑与事件手动纠正（任务 16–19）

### 任务 16：标题/内容/来源/时间搜索

**Files:** Create `P/data/SearchRepository.kt`、`P/ui/SearchViewModel.kt`、`I/data/SearchRepositoryTest.kt`、`U/ui/SearchViewModelTest.kt`；Modify `P/ui/ScheduleFragment.kt`、`R/layout/fragment_schedule.xml`。

- [ ] **RED：** SQL 测试覆盖标题、content、source_app、source_sender、格式化 due 范围，中文子串、`%/_` 字面量、软删/合并不返回、按 due 排序；ViewModel 300ms debounce、旧查询结果不得覆盖新查询。
- [ ] **GREEN：** `SearchRepository.query(text:String,from:Long?,to:Long?):List<Item>` 参数绑定，ESCAPE '\'；SearchViewModel 用 supervisorJob 取消旧搜索，Fragment 搜索框切到结果列表，清空恢复分组。
- [ ] **VERIFY：** 运行两个测试和 SQL 注入样例 `"' OR 1=1 --"`，预期只按文本匹配。
- [ ] **REVIEW：** 对照 DESIGN 批 2 ⑫；质量检查索引/大小写、空查询、协程取消和敏感日志。
- [ ] **COMMIT：** 提交 `feat: search schedule items across fields and time`。

### 任务 17：完整条目编辑与推断时间确认

**Files:** Create `P/ui/ItemEditActivity.kt`、`P/ui/ItemEditViewModel.kt`、`R/layout/activity_item_edit.xml`、`I/data/ItemEditIntegrationTest.kt`；Modify `AndroidManifest.xml`、`P/data/ItemRepository.kt`。

- [ ] **RED：** 集成测试加载现有 item，修改标题、类型、due、event_id、content 保存后重开一致；明确时间使 due_inferred=0；空标题/空时间拒绝；修改 type 为 task 同步 reminder，改 memo 取消；保留 created_at/source。
- [ ] **GREEN：** XML form 用 TextInputLayout、类型 RadioGroup、日期时间 picker、event spinner；ViewModel 仅通过 repository 更新，调用 ReminderScheduler.sync；“时间待确认”快捷今天/明天/一周/一个月/保留半年均经同一保存路径。
- [ ] **VERIFY：** 跑测试并验证非法 event id 外键失败不部分保存。
- [ ] **REVIEW：** 检查所有 due 非空、原文不丢、编辑不标 ai_created、配置变更不丢表单。
- [ ] **COMMIT：** 提交 `feat: edit schedule items and confirm inferred times`。

### 任务 18：事件新建/改名/归档与移入移出

**Files:** Create `P/ui/EventEditActivity.kt`、`P/ui/EventActionsViewModel.kt`、`R/layout/activity_event_edit.xml`、`I/data/EventActionsIntegrationTest.kt`；Modify `P/ui/ScheduleFragment.kt`、`P/data/EventRepository.kt`。

- [ ] **RED：** 测试 create event、rename、attach、detach 到未归类、手动 archive/unarchive；归档后子项不进有效集，取消归档且子项未过期则恢复；不存在 item/event 报错，事务中多步失败不部分迁移。
- [ ] **GREEN：** EventActionsViewModel 调 EventRepository，UI 提供容器表单和 item 多选移动；手工操作 `ai_created=0`，audit 记录 action 和 transaction id；不使用 merge_events 代替普通移动。
- [ ] **VERIFY：** 真机旋转/返回后刷新分组计数，确认 Event.start/end 可空且不自动从子项聚合。
- [ ] **REVIEW：** 对照 DESIGN.md:628-667 和批 2 ⑭；检查空容器、并发 item 删除和未归类路径。
- [ ] **COMMIT：** 提交 `feat: allow manual event container corrections`。

### 任务 19：备份切换到 SQLite 与批 2 验收

**Files:** Modify `P/DataExporter.kt`、`P/DataImporter.kt`、`P/SettingsActivity.kt`；Create `I/data/SqliteBackupTest.kt`、`docs/superpowers/plans/evidence/batch-2/delivery.md`；Modify `AndroidManifest.xml` 移除 MANAGE_EXTERNAL_STORAGE 的运行时依赖。

- [ ] **RED：** `SqliteBackupTest` 导出真实 DB+profiles/rules/tools metadata+不含明文凭据的 prefs，导入空安装，断言行数、关系、审计一致；重复导入不复制主键冲突；篡改/旧 memo zip 显示可理解错误或走迁移，绝不 append 回正式文本。
- [ ] **GREEN：** 导出 checkpoint 后 `schedule.db` 与 schema version/prefs JSON 到 SAF zip；导入先写临时 DB、验证完整性/版本，再备份现 DB 并原子替换，API key 默认不导出。移除 memo_list.txt 正式导出导入分支；旧 zip 仅显式“导入旧备忘”时调用 Migrator。
- [ ] **VERIFY：** 跑全部测试、lint/assemble/connected；真机 SAF 导出→清数据→导入→搜索/编辑/事件关系/提醒恢复。
- [ ] **双审查：** 验收批 2 ⑫–⑭及备份安全；质量审查 zip-slip、临时文件、进程中断、敏感 key、旧数据只读保护。
- [ ] **COMMIT：** 提交 `feat: deliver searchable editable sqlite schedules`。

---

## 批 3：Python 整理 Agent、事务与界面（任务 20–25）

### 任务 20：整理工具目录和独立权限边界

**Files:** Create `P/agent/AgentContracts.kt`、`P/agent/ToolCatalog.kt`、`P/agent/AgentPermission.kt`、`P/agent/RunStateStore.kt`、`U/agent/ToolCatalogTest.kt`、`U/agent/RunStateStoreTest.kt`。

- [ ] **RED：** 工具目录测试注册 DESIGN.md:1489-1511 的 14 个名字（不含 link_items），断言只输出 name/args/一句话描述，不泄漏源码；权限测试 PROPOSE 下 create_event 可写 staging、commit/rollback 拒绝，APPLY 才允许 commit；运行状态测试 IDLE/PROPOSING/PREVIEW/APPLYING/ROLLED_BACK/FAILED 合法迁移。
- [ ] **GREEN：** 实现附属 AgentTool/AgentPermission/RunPhase/RunProgress，`ToolCatalog.require(name)`、`namesForPrompt()`、`dispatch`；`RunStateStore` 用 StateFlow 和单调 runId，取消只影响当前 run，UI 只订阅状态不自行改库。
- [ ] **VERIFY：** 跑两个测试；构造未知 tool、重复 runId、跨阶段调用均失败。
- [ ] **REVIEW：** 若此时取得 Eta，逐类对照 AgentLoop/目录/权限/状态并记录具体路径；否则记录“Eta 源不可见，仅按四边界验证”，不声称逐行移植。
- [ ] **COMMIT：** 提交 `feat: define agent catalog permission and run boundaries`。

### 任务 21：SQLite staging 事务与逆操作日志

**Files:** Create `P/agent/ChangeTransactionStore.kt`、`I/agent/ChangeTransactionStoreTest.kt`。

- [ ] **RED：** 测试 begin 得到 transaction_id；create/attach/merge/delete 各写 forward/inverse operation；preview diff 对正式 DB 不可见；cancel/timeout rollback 后原始行逐字段相同；commit 一次后 UI 可见；重复 commit/rollback 幂等拒绝。
- [ ] **GREEN：** 实现 `ChangeTransactionStore.begin():String`、`record(transactionId:String,operation:ChangeOperation)`、`preview(tid):List<Change>`、`commit(tid)`、`rollback(tid)`。用独立 staging 表/连接快照与串行写锁，不在长 LLM 调用中持有 Android SQLite 写事务；operation 保存参数化 SQL/args，不拼接任意模型 SQL。
- [ ] **VERIFY：** 中断进程后恢复只有 PROPOSE 的 tid 为 rolled_back；100 次 attach 后 rollback 校验行数和内容。
- [ ] **REVIEW：** 对照 DESIGN.md:669-726、1525-1541；检查 UI 快照隔离、锁释放、逆操作顺序和数据库升级。
- [ ] **COMMIT：** 提交 `feat: stage reversible agent schedule changes`。

### 任务 22：事件与条目整理工具

**Files:** Create `P/agent/tools/EventTools.kt`、`P/agent/tools/ItemTools.kt`、`I/agent/tools/ScheduleToolsTest.kt`。

- [ ] **RED：** 对 `list_events/create_event/attach_item/detach_item/merge_events/split_event/rename_event/list_items/get_similar_items/merge_items/delete_items/begin_transaction/commit_transaction/rollback_transaction/query_effective_items` 各写一个真实行为断言；merge event 保留 merged_from，split 恢复子项；merge item 保留 source_items；similar 只建议不修改；effective 与 ItemRepository 数量一致。
- [ ] **GREEN：** 每个 tool 只构造白名单 repository 操作并写 ChangeTransactionStore；query_effective_items 从 Kotlin 同一 `EffectiveSql` 结果桥接，Python 不复制过滤 SQL；delete 只软删；参数 schema 拒绝未知 id、空 ids 和跨 tid 操作。
- [ ] **VERIFY：** 运行完整 ScheduleToolsTest 和批 0 ItemRepositoryTest；断言无 `link_items`。
- [ ] **REVIEW：** 检查 merge title 可编辑、原顺序按时间、合并可拆、AI 内容永不物理删除。
- [ ] **COMMIT：** 提交 `feat: implement reversible event and item agent tools`。

### 任务 23：PythonRunner 与无固定轮数 AgentLoop

**Files:** Create `P/agent/PythonRunner.kt`、`P/agent/AgentLoop.kt`、`P/agent/TermuxPythonRunner.kt`（批 5 前为明确 unavailable 实现）、`U/agent/AgentLoopTest.kt`。

- [ ] **RED：** fake model 脚本化响应测试：工具调用→观察→继续；连续 3 轮无 tool 自动 cancel+rollback；第 4 轮才出现工具则第 3 轮已停止；每轮 `withTimeout(60_000)`；第 20 轮仍有进展可继续，证明无 max_rounds；用户 cancel 和 runner 异常回滚；PROPOSE 权限拦截 commit。
- [ ] **GREEN：** 按附属签名实现 AgentLoop，轮内调用 catalog.dispatch，JSON 协议工具调用形如 `{"tool":"list_items","args":{"event_id":1}}`，结束形如 `{"final":"preview-ready"}`；无 tool 计数只在成功轮次递增，发生 tool 清零；`PythonRunner` argv/timeout/stdout 接口，TermuxPythonRunner 在 bootstrap 未安装时返回明确 unavailable，不伪造解析结果。
- [ ] **VERIFY：** 运行 AgentLoopTest，使用虚拟时间证明 60 秒边界和连续 3 轮，不等待真实分钟。
- [ ] **REVIEW：** 质量检查 60 秒是每轮非全局、异常终于回滚、进度不含正文敏感信息；规格禁止 10 轮上限。
- [ ] **COMMIT：** 提交 `feat: add bounded-progress agent loop without round cap`。

### 任务 24：整理界面、diff 确认与回滚

**Files:** Create `P/ui/OrganizeActivity.kt`、`P/ui/OrganizeViewModel.kt`、`P/ui/ChangeDiffAdapter.kt`、`R/layout/activity_organize.xml`、`R/layout/item_change_diff.xml`、`U/ui/OrganizeViewModelTest.kt`；Modify `P/ui/ScheduleFragment.kt`、`AndroidManifest.xml`。

- [ ] **RED：** ViewModel 状态测试进度“读取 N 条/当前轮次”、preview 后正式 DB 不变、取消 rollback、确认 apply 后变更可见、完成后可一键 rollback、连续无进展展示失败原因；旧 run 回调不能覆盖新 run。
- [ ] **GREEN：** 日程页启用“整理”按钮；OrganizeActivity 用 LinearProgressIndicator、状态文本、diff RecyclerView、取消/确认按钮；ViewModel 调 AgentLoop.propose，确认才 permission APPLY + commit；生命周期销毁取消 UI 订阅但后台 run 状态由 RunStateStore 可恢复，离开预览默认取消。
- [ ] **VERIFY：** 真机整理至少 40 条混合 item，预览 merge/create/attach 后分别测取消、确认和一键回滚。
- [ ] **REVIEW：** 对照 DESIGN.md:669-726；质量检查按钮双触、进程死亡、前后台切换、diff 字段可读。
- [ ] **COMMIT：** 提交 `feat: preview confirm and rollback agent organization`。

### 任务 25：批 3 真实 Agent 交付审查

**Files:** Create `I/agent/OrganizeEndToEndTest.kt`、`docs/superpowers/plans/evidence/batch-3/delivery.md`；Modify `P/AppGraph.kt` 组装 agent 依赖。

- [ ] **RED：** 端到端测试预置重复“秋招/找实习”和未归类 item，用可控真实 Python runner（批 5 未到时可用本机解释器测试实现，不将 fake 作为生产成功）驱动 propose；断言正式库预览前不变、取消无变更、重跑确认有变更。
- [ ] **GREEN：** AppGraph 串起 catalog/permission/transaction/loop/runState，所有 Android 写操作经同一 store；缺失 Termux 时 UI 明确“运行环境将在批 5 提供”，批次完整验收顺延到批 5 真机复测。
- [ ] **VERIFY：** 运行全套 JVM/lint/assemble/connected，保存 40 条实测日志和回滚前后数据库 checksum。
- [ ] **双审查：** 验收 DESIGN 批 3 ⑮–⑱；质量审查模型任意 SQL、工具越权、run 超时、连续三轮、合并可拆、回滚幂等。没有真实 runner 时交付标为 blocked-by-batch-5，不伪称批 3 已真机验收。
- [ ] **COMMIT：** 提交 `test: verify organization agent delivery boundaries`。

---

## 批 4：规则、泛式过滤、统计与画像（任务 26–31）

### 任务 26：CaptureRule 仓库和规则管理 XML 页面

**Files:** Create `P/data/CaptureRuleRepository.kt`、`P/ui/RulesActivity.kt`、`P/ui/RuleEditActivity.kt`、`P/ui/RulesAdapter.kt`、`R/layout/activity_rules.xml`、`R/layout/activity_rule_edit.xml`、`I/data/CaptureRuleRepositoryTest.kt`；Modify `P/ui/SettingsFragment.kt`、`AndroidManifest.xml`。

- [ ] **RED：** 仓库测试保存 enabled/package/keywords AND OR/genericEnabled/genericPrompt；默认未知包不捕获、显式停用跳过；空关键词不命中并进入 generic；UI 测试每个 App 一条规则、编辑后重开一致、系统 App 可选择。
- [ ] **GREEN：** CaptureRuleRepository 使用 SharedPreferences 旧规则一次性只读迁移到 capture_rule 表，字段与 DESIGN.md:1633-1647 对齐；RulesActivity/RuleEditActivity 用 AppPickerDialog 和 Material form，设置入口可见；保存包名为主键并校验。
- [ ] **VERIFY：** 运行 repository/UI 测试和旧 MessageFilterTest；迁移旧 `pkg|a,b|AND` 后行为不回归。
- [ ] **REVIEW：** 对照 DESIGN.md:1610-1687；检查规则开关与总 service_enabled 独立、旧 pref 不写回。
- [ ] **COMMIT：** 提交 `feat: manage per app capture rules`。

### 任务 27：三级过滤分流与批量突发队列

**Files:** Create `P/filter/FilterDecision.kt`、`P/filter/NotificationPipeline.kt`、`P/filter/BurstBatcher.kt`、`U/filter/NotificationPipelineTest.kt`、`U/filter/BurstBatcherTest.kt`；Modify `P/QQNotificationListener.kt`。

- [ ] **RED：** 测试 disabled 丢、关键词 AND/OR 命中直接 ANALYZE、未命中进 GENERIC、generic disabled/解析错误保守 ANALYZE；Batcher 测试 60 条按 10 分批、不同 package 不混批、1 秒 flush、取消/服务销毁不重复。
- [ ] **GREEN：** `NotificationPipeline.route(rule,message):FilterDecision` 为纯代码；BurstBatcher 按 package 队列和 `chunked(10)` 输出带稳定 index 的消息；QQNotificationListener 只接收 pipeline 结果，ANALYZE 才 AnalysisCoordinator，GENERIC 交任务 28；保留 10 秒去重且 key 包含 package+title+text。
- [ ] **VERIFY：** 300 条群聊模拟验证每批最多 10、每条原 index 可追踪，关键词命中不发 generic 请求。
- [ ] **REVIEW：** 对照 DESIGN.md:1543-1580、1713-1743；质量检查乱序、重复通知、队列上限和服务生命周期。
- [ ] **COMMIT：** 提交 `feat: route notifications through three filter levels`。

### 任务 28：泛式过滤 JSON 批处理与保守容错

**Files:** Create `P/filter/GenericFilter.kt`、`P/filter/GenericFilterParser.kt`、`U/filter/GenericFilterParserTest.kt`、`U/filter/GenericFilterTest.kt`。

- [ ] **RED：** parser 覆盖 DESIGN.md:1745-1765：非 JSON 全 keep、缺 keep 该条 keep、results 长度不匹配缺失 keep、重复/非法 index 不丢原消息；GenericFilter 5 秒超时全 keep，批请求只含该 App 规则和十条消息，返回逐条 reason。
- [ ] **GREEN：** `GenericFilterParser.parse(raw:String,count:Int):List<GenericResult>` 默认 `keep=true`；`GenericFilter.filter(rule,messages)` 调 LlmClient timeoutMs=5000，按原 index 重排；通过才 AnalysisCoordinator，失败写日志不发正文/key。
- [ ] **VERIFY：** 用 fake LLM 模拟广告丢弃、招聘会保留、部分响应和超时；真机只观察日志不依赖广告样本伪造成功。
- [ ] **REVIEW：** 检查泛式不是安全闸、所有异常偏保留、关键词命中不重复 generic。
- [ ] **COMMIT：** 提交 `feat: add conservative batched generic notification filtering`。

### 任务 29：规则命中统计与设置可视化

**Files:** Create `P/data/RuleStatsRepository.kt`、`P/ui/RuleStatsView.kt`、`I/data/RuleStatsRepositoryTest.kt`；Modify `P/filter/NotificationPipeline.kt`、`P/filter/GenericFilter.kt`、`P/ui/RulesActivity.kt`、`R/layout/activity_rules.xml`。

- [ ] **RED：** 统计测试 210 捕获、62 关键词、148 generic、18 通过，断言 captured/keyword/generic/kept 和百分比，本周窗口、停用 App、除零；repository 更新在消息实际分流后发生且失败不阻塞通知。
- [ ] **GREEN：** 新表 `rule_stat(package_name,day,captured,keyword_hit,generic_judged,generic_kept)` 主键 package+day，原子 UPSERT；RulesActivity 每规则显示本周数字和低通过率提示，不将“省 token”当主要指标。
- [ ] **VERIFY：** 运行 SQL 测试并模拟完整 210 条，UI 数值与表一致。
- [ ] **REVIEW：** 对照 DESIGN.md:1777-1787；检查时区日界、UPSERT 并发、统计不记录正文。
- [ ] **COMMIT：** 提交 `feat: expose capture and generic filter statistics`。

### 任务 30：画像 CRUD、LRU、确认与过期降级

**Files:** Create `P/data/ProfileRepository.kt`（扩展）、`P/ui/ProfileActivity.kt`、`P/ui/ProfileAdapter.kt`、`R/layout/activity_profile.xml`、`I/data/ProfileRepositoryTest.kt`；Modify `P/ui/SettingsFragment.kt`、`P/ai/AnalysisCoordinator.kt`、`AndroidManifest.xml`。

- [ ] **RED：** 测试 fact/confidence/source/last_used/use_count/expires_at；Agent 提议 status=pending 不进 prompt，用户确认 active；top30 按 last_used 降序；读取命中更新 LRU；expires_at<now 只把 confidence 降至 0.3 并提示，不删除；编辑/删除立即生效。
- [ ] **GREEN：** 完整 ProfileRepository `queryTop(limit,now)`、`propose`、`confirm`、`upsertUserFact`、`delete`、`markUsed`；ProfileActivity 可增删改、确认 pending、显示来源/置信度/过期。协调器继续只取 top30，不把整个 JSON 块塞入。
- [ ] **VERIFY：** 31 条活跃画像恰好 30 条；过期课程降级，用户明确告知事实不被自动删。
- [ ] **REVIEW：** 对照 DESIGN.md:2336-2425；质量检查错误画像不能单向污染、并发 last_used、top30 是唯一限制（有效日程没有限制）。
- [ ] **COMMIT：** 提交 `feat: add editable expiring lru user profiles`。

### 任务 31：批 4 规则与画像真实验收

**Files:** Create `I/filter/RulePipelineIntegrationTest.kt`、`docs/superpowers/plans/evidence/batch-4/delivery.md`。

- [ ] **RED：** 真实 DB + fake transport 集成：未选 App 0 请求；关键词命中仅 1 完整分析；未命中 generic keep 后 1 完整分析且含全部有效 item+30 画像；generic false 无 item；异常保守进入完整分析；统计一致。
- [ ] **GREEN：** 修复集成暴露的真实依赖组装，不为测试加生产旁路；确保通知和文字仍共用协调器。
- [ ] **VERIFY：** 全量 test/lint/assemble/connected，真机配置招聘 App 模板并验证私信/具体招聘会/优惠三类样例。
- [ ] **双审查：** 验收批 4 ⑲–㉒；质量审查隐私、默认保守、批处理索引、画像过期、旧规则迁移，保存结果矩阵。
- [ ] **COMMIT：** 提交 `test: deliver verified rules and profile pipeline`。

---

## 批 5：Termux、工具目录、docx 与体检（任务 32–37）

### 任务 32：可复现的自定义 Termux bootstrap 构建与校验

**Files:** Create `tools/termux/build_bootstrap.sh`、`tools/termux/verify_bootstrap.sh`、`tools/termux/BUILD.md`、`app/src/main/assets/termux/bootstrap-<abi>.zip.sha256`、`tools/termux/licenses/`；Modify `app/build.gradle.kts` 只打包 ABI 对应资产。

- [ ] **RED：** `tools/termux/verify_bootstrap.sh`（本任务同时创建）先因资产缺失失败；校验每 ABI zip SHA-256、含 bin/python、路径前缀适配 `com.example.qqaihelper`、无 Root 脚本、许可证存在。构建文档必须固定 termux-packages commit、NDK/SDK/Python 版本和可复现命令。
- [ ] **GREEN：** `build_bootstrap.sh <arm64-v8a|x86_64>` 调 termux-packages `build-bootstraps.sh` 的自定义包名流程，产物进对应 assets；不在计划编写阶段实际下载/打包。`BUILD.md` 记录约 50MB 实际安装占用以真机测量为准，不能把估算写成测试值。
- [ ] **VERIFY：** 在有构建依赖的环境运行脚本和 sha256 检查；CI/无网环境缺资产必须明确失败而非下载不明二进制。
- [ ] **REVIEW：** 检查 GPL/第三方许可、供应链 hash、ABI 拆分、W^X：执行解释器而不是 exec .py。
- [ ] **COMMIT：** 提交 `build: add reproducible termux bootstrap packaging`。

### 任务 33：BootstrapInstaller 与有界 Python 进程

**Files:** Create `P/python/BootstrapInstaller.kt`、`P/python/PythonProcessRunner.kt`、`P/agent/TermuxPythonRunner.kt`（替换 unavailable）、`I/python/BootstrapInstallerTest.kt`、`I/python/PythonProcessRunnerTest.kt`。

- [ ] **RED：** 安装测试首次解压、hash 不符不解压、进程中断清临时目录、重开幂等；runner 测试 argv 中文/空格、单并发、64KiB 输出上限、90 秒超时 kill 进程树、后台优先级、结束不常驻。
- [ ] **GREEN：** BootstrapInstaller 安装到 `filesDir/termux` 临时目录后原子 rename，只给应用自身权限；PythonProcessRunner 用 ProcessBuilder(argv) 启动 `$PREFIX/bin/python script args`，设 PREFIX/LD_LIBRARY_PATH，无 shell；TermuxPythonRunner 实现批 3 PythonRunner。
- [ ] **VERIFY：** 真机 arm64 运行 `python -c 'import sys;print(sys.version)'` 和脚本 hello，记录耗时/RSS；杀进程后文件不损坏。
- [ ] **REVIEW：** 检查 W^X、路径注入、zip-slip、stdout 限额、并发锁和超时；不启动 Termux App 或 GUI。
- [ ] **COMMIT：** 提交 `feat: run bounded python tools from private termux runtime`。

### 任务 34：运行时装库与工具数据库目录

**Files:** Create `P/python/PackageInstaller.kt`、`P/tools/ToolRepository.kt`、`P/tools/ToolCatalogProvider.kt`、`I/python/PackageInstallerTest.kt`、`I/tools/ToolRepositoryTest.kt`。

- [ ] **RED：** 包安装测试只有用户点击才运行固定 allowlist 的 11 库，版本锁定/hash、失败可重试、任意 pip 字符串拒绝；ToolRepository 测试 builtin/pending/normal/stale、扩展名+描述 prompt 视图、LRU、成功失败计数、源码路径在私有 tools 目录。
- [ ] **GREEN：** PackageInstaller 使用 argv `python -m pip install --no-deps <wheel>` 或 bootstrap pkg 的固定包清单，预置 wheel 随资产并校验；ToolRepository 实现附属 tool 表 CRUD，`catalogDescriptions()` 只给扩展名+一句话；状态转换 pending→normal→stale，不物理删 stale。
- [ ] **VERIFY：** 真机安装 DESIGN.md:1960-1975 列出的 Pillow/lxml/chardet/python-pptx/pypdf/python-docx/openpyxl/python-dateutil/xlrd/pdfplumber/certifi，逐个 import，实测总占用写证据。
- [ ] **REVIEW：** 对照 DESIGN.md:1958-1992、2189-2257；检查包管理不开放任意 shell、依赖许可证和存储不足。
- [ ] **COMMIT：** 提交 `feat: install document libraries and persist tool catalog`。

### 任务 35：工具选项卡与源码/试运行操作

**Files:** Create `P/ui/ToolsViewModel.kt`、`P/ui/ToolsFragment.kt`（替换壳）、`P/ui/ToolEditActivity.kt`、`P/ui/ToolsAdapter.kt`、`R/layout/fragment_tools.xml`、`R/layout/activity_tool_edit.xml`、`R/layout/item_tool.xml`、`U/ui/ToolsViewModelTest.kt`。

- [ ] **RED：** ViewModel 测试列表名称/描述/扩展名/状态/次数/成功率，LRU/成功率/扩展名排序；pending 禁止试运行，normal 可启停/编辑/试运行/导出，stale 保留源码；源码写坏不自动执行。
- [ ] **GREEN：** XML 工具页用 RecyclerView、AssistChip 状态、排序菜单和新增/导入按钮（第三方入口由批 6 开关控制）；编辑页显示完整 Python 源码；试运行通过 PythonProcessRunner 并显示 stdout/stderr，导出 SAF；内置源码也只通过统一 runner。
- [ ] **VERIFY：** Robolectric/JVM 测试和真机状态切换、旋转、进程结束；运行状态与 Agent RunState 不混用。
- [ ] **REVIEW：** 对照 DESIGN.md:212-284；检查 pending 闸门、源码编辑权限、成功率除零和敏感输出。
- [ ] **COMMIT：** 提交 `feat: make python tools visible editable and testable`。

### 任务 36：真实 docx→Markdown 工具与文档先预览

**Files:** Create `app/src/main/python/tools/docx_to_markdown.py`、`P/tools/DocxDocumentAdapter.kt`、`P/ui/DocumentPreviewActivity.kt`、`R/layout/activity_document_preview.xml`、`app/src/androidTest/assets/sample.docx`、`I/tools/DocxDocumentAdapterTest.kt`。

- [ ] **RED：** 用 python-docx 生成固定 sample.docx（标题、段落、表格、图片），Android 测试把用户 SAF 文件复制到私有 input，执行真实 Python，断言 Markdown 标题/段落/表格顺序和图片文件；损坏/加密 docx 返回 `ok=false`，90 秒可终止；未点“分析”不调用 LLM。
- [ ] **GREEN：** Python 脚本只读 argv 输入、写 argv 输出目录，stdout 严格附属 JSON；DocxDocumentAdapter 实现 `parse(uri):ParsedDocument`，DocumentPreviewActivity 展示 Markdown/图片和“重新选择/交给 AI 分析”，确认后 `AnalysisRequest(source=DOCUMENT,rawContent=markdown,sourceApp=null,sourceSender=null,documentUri=uri.toString())`。
- [ ] **VERIFY：** 真机从 SAF 选择真实 docx，预览后确认，DB item 存在且 prompt 含全部有效 item；取消预览 DB 不变。
- [ ] **REVIEW：** 对照 DESIGN.md:1903-1913、2150-2167；检查文档解析不能静默建日程、路径权限、临时文件清理。
- [ ] **COMMIT：** 提交 `feat: preview docx markdown before unified analysis`。

### 任务 37：工具体检与批 5 真机交付

**Files:** Create `P/tools/ToolHealthChecker.kt`、`P/tools/ToolHealthWorker.kt`、`I/tools/ToolHealthCheckerTest.kt`、`app/src/androidTest/assets/docx_expected.sha256`、`docs/superpowers/plans/evidence/batch-5/delivery.md`。

- [ ] **RED：** 体检测试样本本地不上传，正常输出 hash 一致保持 normal，不一致标 stale，连续失败标 stale 不删除源码/样本；缺样本显示 unknown 而非假通过；充电+idle 才定期自动体检，手动体检不受充电约束。
- [ ] **GREEN：** ToolHealthChecker 顺序跑 normal 工具、比较 `expected_sha256`、更新计数；Worker 唯一周期任务 Constraints requiresCharging/requiresDeviceIdle，网络不需要；样本存私有 tool 目录，docx 内置工具登记真实样本和 hash。
- [ ] **VERIFY：** 全套 test/lint/assemble/connected；真机 docx 解析→预览→分析、体检故障→stale、重新启用；复跑批 3 的 40 条真实 Python Agent 整理，解除其 blocked-by-batch-5。
- [ ] **双审查：** 验收批 5 ㉓–㉗并补批 3 真机验收；质量检查安装体积、包 hash、进程资源、样本隐私、体检周期和失败降级。
- [ ] **COMMIT：** 提交 `feat: deliver verified termux document tools and health checks`。

---

## 批 6：运行时自扩展与第三方风险边界（任务 38–42）

### 任务 38：未知格式路由与 Agent 工具生成会话

**Files:** Create `P/tools/FormatRouter.kt`、`P/tools/ToolLearningAgent.kt`、`P/tools/GeneratedToolDraft.kt`、`U/tools/FormatRouterTest.kt`、`U/tools/ToolLearningAgentTest.kt`。

- [ ] **RED：** 已知 .docx 直接 normal 工具零 LLM；未知扩展名进入 Agent；工具 prompt 只含扩展名+简述；生成响应必须含 name/extensions/description/source，文件路径由代码分配；90 秒超时降级“请复制文字粘贴”，未生成 pending 前不能运行。
- [ ] **GREEN：** FormatRouter 查 ToolRepository；ToolLearningAgent 用 AgentLoop 的目录/权限/运行状态，但工具名限定 `inspect_file_metadata/propose_tool_source`，不允许执行任意生成源码；GeneratedToolDraft 保存源码和说明，状态 pending，后台进度明确“正在学习新格式，约需 1 分钟”。
- [ ] **VERIFY：** 测试 20 轮有进展不被固定轮数杀掉、3 轮无工具/60 秒规则仍生效；已知 docx 无模型调用。
- [ ] **REVIEW：** 对照 DESIGN.md:2169-2187、2259-2283；人工确认前不能“沙箱试运行”。
- [ ] **COMMIT：** 提交 `feat: route unknown formats to reviewable tool learning`。

### 任务 39：pending 源码审阅、启用与工具记忆 LRU

**Files:** Create `P/tools/ToolApprovalRepository.kt`、`P/ui/ToolApprovalActivity.kt`、`R/layout/activity_tool_approval.xml`、`I/tools/ToolApprovalRepositoryTest.kt`；Modify `P/ui/ToolsFragment.kt`。

- [ ] **RED：** 测试 pending 不能 runner.execute；展示完整源码/diff，用户允许才 normal；拒绝保留 rejected 记录且不执行；启用后记忆只含 name/extensions/description/path/last_used/count/rate，catalog prompt 不含源码；超容量淘汰最久未用非内置工具但不删源码审计。
- [ ] **GREEN：** ToolApprovalRepository `approve(id):Tool`、`reject(id)` 事务更新状态并写 audit；ToolApprovalActivity 强制滚动/查看源码后按钮可用，但不假装这是安全扫描；ToolRepository 实现可配置 LRU 容量，默认 50，只从 prompt 活跃目录淘汰，物理脚本保留。
- [ ] **VERIFY：** 真实生成一个仅解析自定义 `.course` 文本的脚本，未批准运行返回 permission denied，批准后真实样本成功。
- [ ] **REVIEW：** 检查 DESIGN 工具状态机、记忆短、LRU 不丢审计、Agent 无自我批准能力。
- [ ] **COMMIT：** 提交 `feat: require human approval for generated tools`。

### 任务 40：第三方总开关与文件/URL 导入

**Files:** Create `P/tools/ThirdPartyToolPolicy.kt`、`P/tools/ToolImporter.kt`、`P/ui/SecuritySettingsActivity.kt`、`I/tools/ThirdPartyToolPolicyTest.kt`、`I/tools/ToolImporterTest.kt`；Modify `P/ui/SettingsFragment.kt`、`P/ui/ToolsFragment.kt`、`AndroidManifest.xml`。

- [ ] **RED：** 默认开关 false 时文件/URL/Agent 外部导入全拒绝；第一次开启必须展示 DESIGN.md:2029-2045 完整风险，取消不写 true；确认后导入仍 pending；manifest 缺 name/extensions/script 或路径穿越/非 https/超 1MiB 均拒绝。
- [ ] **GREEN：** ThirdPartyToolPolicy 只存 boolean 和 warning 版本，不做 AST/沙箱/每次执行确认；ToolImporter 从 SAF 或 HTTPS 下载到临时私有目录，大小限制、ZIP 逐 entry 校验、保存 manifest+source pending；内置工具不受开关影响。
- [ ] **VERIFY：** 真机关闭时所有新增入口禁用，warning 取消/确认两条路径正确；恶意 `../../x` 样本无目录外写入。
- [ ] **REVIEW：** 对照 DESIGN.md:1994-2071；质量检查免责声明不是执行许可、pending 仍需任务 39 审阅、下载不自动跑。
- [ ] **COMMIT：** 提交 `feat: gate third party tool imports behind explicit risk opt in`。

### 任务 41：失效检测、手动修复与重新学习

**Files:** Create `P/tools/ToolRecovery.kt`、`P/tools/RelearnToolAgent.kt`、`I/tools/ToolRecoveryTest.kt`；Modify `P/ui/ToolsFragment.kt`、`P/tools/ToolHealthChecker.kt`。

- [ ] **RED：** 连续 3 次执行失败或体检 hash 不同→stale；stale 不再被 FormatRouter 选择；手动编辑后须用户保存并显式启用 normal；重新学习生成新版本 pending，旧版源码/样本保留可 diff；删除需确认且仅用户主动，内置样本不随陈旧消失。
- [ ] **GREEN：** ToolRecovery 记录 failure/stale 原因并管理版本目录；RelearnToolAgent 输入旧源码摘要+失败原因+扩展名，不执行旧/新未批代码；UI 提供“重新学习/手动修复/删除”三动作，状态转换与 ToolRepository 一致。
- [ ] **VERIFY：** 用修改后的样本让 docx 副本体检失败，确认自动降级；批准修复后同一样本转 normal。
- [ ] **REVIEW：** 对照 DESIGN.md:253-284；检查“失效≠删除”、重学人工闸门和旧版本可比较。
- [ ] **COMMIT：** 提交 `feat: recover stale tools without losing source history`。

### 任务 42：批 6 自扩展端到端与安全验收

**Files:** Create `I/tools/ToolLearningEndToEndTest.kt`、`docs/superpowers/plans/evidence/batch-6/delivery.md`。

- [ ] **RED：** 完整未知 `.course` 样本：路由→Agent 提议 pending→拒绝零执行→再提议批准→运行→Markdown 预览→统一分析；开关关闭时导入拒绝；样本改变后 stale→重学 pending→批准恢复。任何步骤模型输出 shell/源码都不能绕过 argv runner。
- [ ] **GREEN：** 仅修真实集成问题，保持生产无测试后门；记录每次权限决策和 run 状态。
- [ ] **VERIFY：** test/lint/assemble/connected，真机执行两条路径，抓文件mtime证明批准前未执行；检查工具 prompt 长度只含简述。
- [ ] **双审查：** 验收批 6 ㉘–㉚；红队审查 pending 执行、第三方开关、URL/ZIP、危险代码免责声明、LRU、stale 源码保留。
- [ ] **COMMIT：** 提交 `test: deliver safe runtime tool learning workflow`。

---

## 批 7：音频、拍照 OCR、PDF/Excel 与本地模型完善（任务 43–47）

### 任务 43：音频固定 STT pipeline，不使用 Agent

**Files:** Create `P/input/AudioTranscriber.kt`、`P/input/CloudAudioTranscriber.kt`、`P/input/LocalWhisperTranscriber.kt`、`P/input/AudioInputController.kt`、`U/input/AudioInputControllerTest.kt`、`I/input/AudioInputIntegrationTest.kt`；Modify `P/ui/InputFragment.kt`、`R/layout/fragment_input.xml`。

- [ ] **RED：** 测试录音权限拒绝不启动、合法 m4a/wav 固定顺序 validate→transcribe→preview→用户确认→Analyzer，AgentLoop 调用次数为 0；空转写/超时/取消不落库；云端和本地 whisper 可配置，上传前明确提示。
- [ ] **GREEN：** AudioTranscriber 接口 `suspend fun transcribe(uri:Uri):String`；Cloud 用现有多模态/STT OpenAI-compatible endpoint，本地通过受控 whisper.cpp 进程/库接口（模型由用户下载并校验），不运行时写 STT 工具；InputFragment 加录音/选音频和文本预览。
- [ ] **VERIFY：** 真机录“明天下午三点开会”，预览正确后确认，fake/真实 LLM 均经统一协调器且含有效 item；取消无 item。
- [ ] **REVIEW：** 对照 DESIGN.md:2085-2098；检查麦克风权限、模型文件 hash、隐私和固定 pipeline 非 Agent。
- [ ] **COMMIT：** 提交 `feat: add reviewed audio transcription input`。

### 任务 44：拍照 OCR 预置工具与图片预览

**Files:** Create `app/src/main/python/tools/image_ocr.py`、`P/tools/ImageOcrAdapter.kt`、`P/input/CameraInputController.kt`、`I/tools/ImageOcrAdapterTest.kt`、`app/src/androidTest/assets/schedule_notice.png`；Modify `P/ui/InputFragment.kt`、`AndroidManifest.xml`、`R/xml/file_paths.xml`。

- [ ] **RED：** 真实测试图片含中文日程，OCR 输出必须保留原文顺序；相机权限拒绝无文件、旋转不丢照片、损坏图片失败、90 秒超时；OCR 文本先预览，用户确认才 DOCUMENT 分析，Agent 不调用。
- [ ] **GREEN：** CameraInputController 用 FileProvider 拍照和 SAF 选图；image_ocr.py 使用可复现安装的 OCR 引擎（Android 真机支持的中文模型随资产/hash，不能用桌面专属命令）；ImageOcrAdapter 经 PythonProcessRunner 返回统一 JSON，复用 DocumentPreviewActivity。
- [ ] **VERIFY：** 真机拍照/相册两条路径，记录 OCR 引擎/模型版本和准确率样例；低置信度允许用户编辑后再分析。
- [ ] **REVIEW：** 检查拍照不是 GUI 自动化、临时照片清理、EXIF/隐私、OCR 不静默建日程。
- [ ] **COMMIT：** 提交 `feat: add camera ocr with editable analysis preview`。

### 任务 45：PDF 与 Excel 预置工具

**Files:** Create `app/src/main/python/tools/pdf_to_markdown.py`、`app/src/main/python/tools/excel_to_markdown.py`、`P/tools/PdfDocumentAdapter.kt`、`P/tools/ExcelDocumentAdapter.kt`、`I/tools/PdfExcelDocumentAdapterTest.kt`、真实样本 `sample.pdf/sample.xlsx`。

- [ ] **RED：** PDF 样本含多页文本/表格，断言页序和文本；Excel 多 sheet/合并单元格/日期，断言 sheet 名和 Markdown 表格、日期不被浮点格式化破坏；加密/损坏文件受控失败，已知格式零 Agent/零格式识别 LLM。
- [ ] **GREEN：** PDF 用 pdfplumber/pypdf 预置库，Excel 用 openpyxl（旧 xls 用 xlrd），只读私有输入、输出统一 JSON；Adapter 复用文档预览，再经 AnalysisCoordinator；每份文档解析后有效集在分析时重新查询，不使用过期快照。
- [ ] **VERIFY：** 真机各解析一个样本，检查预览/取消/确认；长文档按标题分块逐块分析但每块都重新强制注入全部有效集，最终由代码合并 item ids。
- [ ] **REVIEW：** 对照 DESIGN.md:2150-2167；检查文档 bombs、页数/大小限制、错误清理、不擅自 Agent 化常见格式。
- [ ] **COMMIT：** 提交 `feat: add deterministic pdf and excel document tools`。

### 任务 46：本地小模型接入统一协调器与设置迁移

**Files:** Create `P/ai/ModelProvider.kt`、`P/ai/ModelSettingsViewModel.kt`、`U/ai/ModelProviderTest.kt`；Modify `P/AiOptionsActivity.kt`、`P/AppGraph.kt`、`P/ai/OpenAiCompatibleClient.kt`、`P/ui/SettingsFragment.kt`。

- [ ] **RED：** 测试选择 cloud/local 后同一 LlmClient 契约、本地无插件明确错误、切云端停止 LocalLlmManager server、切本地使用端口和 plugin.id；本地同样必须收全部有效 item+画像，不得退回旧 8 字段 prompt；缺 key/URL/model 分别报错且不记录 secret。
- [ ] **GREEN：** ModelProvider 从现有 SharedPreferences 构造客户端，LocalLlmManager 生命周期集中管理；AiOptions 的设置入口嵌入新 SettingsFragment，旧三档 MODE_NONE/CODE_CHECK/AI_ANALYSIS 移除，统一只有“全部有效集分析”；模型下载/本地推理沿用 localllm，不重造。
- [ ] **VERIFY：** 真机分别用云端和本地模型分析同一“近期交周报”样例，两者均 180 天推断+due_raw；断网云端失败不丢原文，本地可用。
- [ ] **REVIEW：** 检查本地不再绕过铁律、服务端口/密钥、旧配置迁移、无日程三档残留。
- [ ] **COMMIT：** 提交 `feat: unify cloud and local models behind analysis contract`。

### 任务 47：批 7 与全计划最终双阶段验收

**Files:** Create `I/FinalAcceptanceTest.kt`、`docs/superpowers/plans/evidence/batch-7/delivery.md`、`CHANGELOG.md` 更新说明；Modify `README.md` 使用与隐私说明、`AndroidManifest.xml` 清理不再需要的 MANAGE_EXTERNAL_STORAGE。

- [ ] **RED：** FinalAcceptanceTest 建立一份含旧 memo、未来/过期/完成/归档/重复项的数据库，依次跑通知、文字、docx、PDF、Excel、OCR、音频；每路 fake transport 捕获完整有效集与画像，且结果可编辑/提醒/撤销；整理取消/确认/回滚、生成工具批准、第三方关闭均断言。
- [ ] **GREEN：** 只修集成缺陷；README 写 NotificationListener/日历可选/麦克风/相机/云端与本地隐私、Termux 工具风险；CHANGELOG 保留 GPL 原作者并说明本次重大修改，不暗示上游背书。
- [ ] **VERIFY：** 运行 `./gradlew clean :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest`；再运行 `./gradlew :app:assembleRelease`（若签名未配置只验证 release 构建任务而不伪称可发布）。记录 API 26 和一台较新真机结果、冷启动两次、reboot、备份恢复、40 条整理、60 条批过滤、四类文档/音频真实样例。
- [ ] **规格审查：** 按 DESIGN.md:2529-2575 的 ①–㉞ 逐项映射任务 1–47；确认无 due=null、无 top-N 有效日程、无 link 决策、无 10 轮上限、无 Room/Root/GUI 自动化、无未审生成代码执行、无正式 memo 文本写回。
- [ ] **质量审查与 COMMIT：** 审查数据丢失/迁移中断/权限撤销/并发 SQLite/进程回收/提醒重启/敏感日志/第三方源码/资源释放；所有失败真实修复后重跑。提交 `docs: document verified ai schedule assistant delivery`，附 APK、测试报告和未决歧义，不掩盖无设备或未测供应商。

---

## 文件结构与职责索引

- `data/`：Models、ScheduleDbHelper、迁移、Item/Event/Profile/Rule/Stats/Search/Draft/备份维护；唯一有效 SQL 和正式写库入口。
- `ai/`：传输、严格 JSON、统一协调器、决策应用；三输入不可绕过。
- `filter/`：三级过滤、10 条批处理、保守泛式判定。
- `agent/`：Eta 风格四边界、可逆 staging、工具实现和 Python runner；模型不能自定权限。
- `python/`、`tools/`、`src/main/python/tools/`：bootstrap/进程/包、工具状态/健康/学习、真实脚本。
- `ui/`、`reminder/`：四栏 Fragment、分组/编辑/搜索/整理/规则/画像/工具页面、提醒与撤销。
- `src/test/`：纯逻辑和 Robolectric；`src/androidTest/`：真实 SQLite、SAF、进程、Alarm、端到端。
- `docs/superpowers/plans/evidence/`：每批 RED/GREEN 输出、规格审查、质量审查和真机交付证据。

## 执行完成判定

47 个任务全部有独立 RED/GREEN/审查/提交证据，批 0–7 均有真实交付；任何“无设备”“bootstrap 未构建”“第三方模型未提供”都必须保持未验收，不允许以 fake 成功替代。最终只提交可复现源码、脚本、测试、许可证和文档，不把 API key、用户通知、私有样本或构建出的不明二进制提交到仓库。
