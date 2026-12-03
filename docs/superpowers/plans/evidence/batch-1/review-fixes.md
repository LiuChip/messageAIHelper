# 批 1 双审查修复验证（2026-11-30）

## 修复范围
- C1：DecisionApplier 每个分析事务写 change_transaction，所有 audit 带 transaction_id；ScheduleFragment/ViewModel 接入一键撤销；新增生产链端到端仪器测试。
- I1：AppGraph 向 DecisionApplier 注入 ReminderScheduler.sync，数据库事务提交后同步已落 item。
- I2：HomeActivity 在 Android 13+ 未授权时请求 POST_NOTIFICATIONS，并创建提醒通知渠道。
- I3：QQNotificationListener 使用 SupervisorJob+IO scope，onDestroy 取消，CancellationException 重新抛出。
- M1：BootReceiver/ReminderReceiver 复用 HomeActivity.graphFor 的组合根。

## 失败与定位
1. 首次编译：ScheduleViewModel 缺 AiUndoRepository import，compileDebugKotlin 失败；已修复。
2. 设备回归首轮 84 tests / 25 failures：DecisionApplierTest 与 TextInputIntegrationTest 报旧构造函数 `NoSuchMethodError`。新增默认参数后增量 dex 混用旧签名；执行 `:app:clean` 干净重建后消失，非生产逻辑失败。

## 最终证据
- 最终完整干净回归：后台 `bash-8557c322dd9844df` exit 0；`:app:clean :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:connectedDebugAndroidTest`，`.tooling/batch1-final-clean.log` BUILD SUCCESSFUL。
- JVM 131 tests / 0 failures / 0 skipped；API35 emulator-5554 89 tests / 0 failures / 0 skipped。
- 新增 AiUndoRepository 7 个边界测试：空分析批不阻塞、固定时间严格逆序、create/update/downgrade 都按事务归属、旧批兼容、唯一条目撤销自动归档、生产链撤销与提醒同步。
- 端到端 TextInputIntegrationTest 5/5：生产组合根建 task 注册真实 Alarm，经当前 ScheduleFragment 按钮监听器撤销，轮询数据库软删、RecyclerView 空状态和 Alarm 取消；没有直接调用撤销实现代替按钮。
- 模拟器 Espresso 坐标注入未触发该 MaterialButton 监听器；对照 `performClick()` 后真实按钮链路完整通过。测试只替换输入分发方式，没有放松结果断言。
- 撤销顺序使用最大 audit id，而非相同 created_at 下不确定的 change_transaction rowid；DB 升 v2，无损新增事务与 item 时间索引。
- 提醒同步和撤销闹钟 IPC 都在 SQLite 事务后执行，异常记录日志且不回滚/伪装提交失败。
- 最后 schema 升级补测由 `bash-1264f5623f4c489f` 执行，结果见 `.tooling/batch1-delivery-final.log`。
