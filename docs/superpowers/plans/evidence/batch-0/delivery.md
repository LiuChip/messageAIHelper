# Batch 0 交付记录（任务 1–7）

日期：2026-11-29 · 分支：`ai-schedule-rework` · 设备：emulator-5554（Android 15 / API 35, arm64-v8a）
工具链：Temurin JDK 17，worktree 隔离 SDK/Gradle（`.tooling/`），in-process Kotlin 编译器。

## DESIGN 批 0 四项逐项验收

| # | 要求 | 实现 | 验证 |
|---|---|---|---|
| ① | 纯文本 → SQLite（event+item+视图+索引） | `ScheduleDbHelper`：20 列 item 严格对齐 DESIGN:1217-1239，7 索引，v_joined_item / v_event_summary 原文，FK ON DELETE SET NULL，WAL，未知升级抛错 | ScheduleDbHelperTest 6/6 |
| ② | memo_list.txt 一次性迁移（.bak 不删） | `LegacyMemoMigrator`：字段映射按 DESIGN:1411-1449，due=now+180d 推断+due_raw 原文，单事务，失败清库可重试，跨实例锁 | LegacyMemoMigratorTest 10/10 + AppGraphMigrationTest 冷启动路径 |
| ③ | 有效集查询一处定义 | `ItemRepository.EffectiveSql`（唯一）+ `ValidityWhere` 共享常量；queryEffective(now:Long) 边界转 ISO；无时间窗/top-N | ItemRepositoryTest 11/11（含 DESIGN:1312-1322 九样本 {1,2,4,6}、120 条无截断） |
| ④ | 每日推进 next_occurrence + 自动归档 | `RecurrenceCalculator`（DAILY/WEEKLY;BYDAY;INTERVAL;UNTIL，DST 墙钟保持，非法规则 IAE）+ `MaintenanceRepository.maintain` 单事务推进/归档/复活 + `MaintenanceScheduler`（唯一 24h 周期、无充电约束）+ BootReceiver 重排 + `AppGraph.ensureColdStart` 幂等冷启动 | RecurrenceCalculatorTest 10/10（JVM）+ MaintenanceRepositoryTest 5/5 + MaintenanceSchedulerTest 3/3 + AppGraphMigrationTest 5/5 |

## 命令与结果（task7 最终回归，.tooling/task7-full.log）

```
bash ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest \
  --console=plain -Dkotlin.compiler.execution.strategy=in-process
```

- EXIT=0，BUILD SUCCESSFUL
- JVM：70 tests, 0 failures, 0 errors
- Connected：**41 tests, 0 failures, 0 errors**
  （AppGraphMigration 5 + ExampleInstrumented 1 + ItemRepository 11 + LegacyMemoMigrator 10 + MaintenanceRepository 5 + MaintenanceScheduler 3 + ScheduleDbHelper 6）
- APK：`app/build/outputs/apk/debug/app-debug.apk`；lint 报告 `app/build/reports/lint-results-debug.{html,sarif}`

## 提交序列

| SHA | 内容 |
|---|---|
| fe21b1e | 任务1 测试工具链（Robolectric/core-ktx/testOptions） |
| 1068215 + bf1e387 | 任务2 SQLite schema（修正：移除 calendar_event_id，item 严格 20 列） |
| ccba9dc + 496d067 | 任务3 旧 memo 迁移（修正：跨实例并发锁） |
| 647e4f1 + a5f77b4 | 任务4 Item/Event 仓库（修正：ValidityWhere 单一谓词、create/update 显式 now、update 保护 created_at） |
| 74dc62d | 任务5 重复推进与自动归档 |
| 9f158e9 | 任务6 WorkManager 每日维护 |
| （本提交） | 任务7 AppGraph 冷启动接线 + 批 0 交付记录 |

## TDD 过程记录（真实 RED 摘要）

- 任务7 RED：移除实现后 `unresolved reference 'AppGraph'`（.tooling/task7-red.log）。GREEN 阶段两次真实修复：AppLogger 无 i() 改用 d()；`cancelUniqueWork` 返回 Operation 需 `.result.get()`。
- 任务7 GREEN 首次 1 失败暴露真实测试隔离缺陷：真实 WorkManager 中上一用例登记的周期任务被真执行、重建 schedule.db，导致并发用例迁移误判 0 条。修复：`WorkManagerTestInitHelper.initializeTestWorkManager`（默认不执行 worker）+ setUp 先 cancel 再 deleteDatabase。修复后 5/5。
- 其余任务 RED/GREEN 见 task3.txt / task4.txt / task5.txt / task6.txt。

## 已知限制与后续归属（非批 0 阻塞）

1. 手动归档无 `archived_by_user` 标志：每日维护会把仍有有效子项的手动归档事件自动复活（MaintenanceRepository KDoc 已注明）。归属：批 2 事件手动操作（任务 18）时一并做 schema 决策。
2. MANAGE_EXTERNAL_STORAGE 仍在 manifest；迁移候选含外部 Download 路径。权限收敛（SAF/MediaStore）归属批 2 备份任务（任务 19）。
3. 「注入 N 条」日志属于 AnalysisCoordinator（任务 10，批 1）。
4. 本批在 API 35 模拟器验证；minSdk 26 真机验证在批 1 任务 8 起补充（模拟器矩阵）。
5. MaintenanceRepository 的归档/复活 SQL 按 DESIGN:1293-1305 原文内联（与 ValidityWhere 语义一致）；若未来谓词扩展需同步三处，已在质量审查记录为整合项。

## 批 0 质量审查结论（APPROVED，无 Critical/Important）

双审查通过：规格复审 ✅ compliant（4 项阻塞已解决，connected 41 / JVM 70 与磁盘 XML 一致）；质量审查 APPROVED。资源关闭、事务嵌套（savepoint）、锁顺序、SQL 绑定、无 epoch 时间契约、int↔bool 映射、线程模型均正确。

7 条 Minor（非阻塞，登记为后续跟进，不在批 0 修）：
1. MaintenanceRepository 归档/复活 SQL 内联了有效性谓词（与 ItemRepository.ValidityWhere 重复，3 处需同步）。跟进：改为拼接 ValidityWhere。
2. LegacyMemoMigrator 失败路径 close() 了它不拥有的 helper（AppGraph 路径下是共享单例）。当前自愈（下次访问重建空库、coldStartDone 仍 false 会重试），影响低。跟进：AppGraph 传一次性 helper 或按所有权 gate close。
3. MaintenanceWorker 自建 ScheduleDbHelper（第二连接）且用 System.currentTimeMillis() 而非注入 Clock（与"单一共享 helper"不变量及计划 maintain(clock.now()) 有出入）。WAL 下功能正常。跟进：加注释或改走 AppGraph/Clock 以便测试。
4. ScheduleTime.PATTERN 生产端无调用者，且 LegacyMemoMigratorTest 重复声明了同款 ISO 正则。跟进：两处测试统一引用 ScheduleTime.PATTERN。
5. RecurrenceCalculator.next 对极端 INTERVAL 可能抛 DateTimeException 而非约定的 IllegalArgumentException（仅 MaintenanceRepository 捕获了前者）。跟进：parse 限制 INTERVAL 上界，或调用方同等对待 DateTimeException。
6. 迁移 backup-rename 循环在 insert try/catch 之外：极端情况下 rename 中途失败会留下已提交 DB + 部分未改名源，DB-exists 闸门阻止对账。概率极低（同目录 ATOMIC_MOVE + FileLock）。跟进：记录为已知边界。
7. HomeActivity/MaintenanceWorker/AppGraph 错误日志只记 e.message，丢弃堆栈（AppLogger.e 支持 throwable 第二参）。跟进：传入异常对象保留堆栈。

批 0 交付判定：DESIGN ①②③④ 全部落地并验证，migration 已有生产调用点（AppGraph→HomeActivity 冷启动）。可进入批 1。
