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
