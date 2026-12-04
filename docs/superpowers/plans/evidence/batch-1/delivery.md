# 批 1（任务 8–15）交付汇总

**基线 HEAD：** `363f338`（fix: harden decision guardrails from quality review）
**工作树：** `.agents/worktrees/ai-schedule-rework`
**交付时间：** 2026-11-29

---

## 任务完成状态总览

| 任务 | 标题 | 状态 | 提交 SHA | 备注 |
|------|------|------|----------|------|
| 8 | 四栏 XML 导航壳 + DayNight 主题 | ✅ 完成 | `fb071a2` + `c20482a` | 7 个 Robolectric 测试，全量 77 通过 |
| 9 | 严格决策解析 + OpenAI 兼容 LLM 客户端 | ✅ 完成 | `2f630f5` + `d8f81ff` | 27+11 测试，全量 130 通过；审查修复 1M+2L |
| 10 | 统一分析入口（全量有效集 + 画像 Top30） | ✅ 完成 | `ec998bf` + `83a4981` | 6+1 仪器测试，全量 47+115 通过 |
| 11 | DecisionApplier 代码侧判定 + 冲突检测 | ✅ 完成 | `d81fb55` + `363f338` | 16+6 仪器测试；审查修复 1 Major + 3 Minor |
| 12 | 文字录入端到端 + 通知接真实协调器 | ✅ 完成 | `66aaeb4` | lead 接手收尾：DeferredLlmClient 推迟解析 + Ignored 终态；4 instrumented 测试 |
| 13 | 事件分组日程页 + 今日审计 + 搜索入口 | ✅ 完成 | `bb0dba9` | lead 修复 DateFormat import；7 JVM 测试 |
| 14 | AlarmManager 本地提醒 + AI 一键撤销 | ✅ 完成 | `5d9971f` + `953358a` + 最终修复 | 最终 JVM 131 + 设备 94；真实勾选/撤销、事务提醒与降级提示已覆盖 |
| 15 | 应用选择四 bug + 批 1 交付汇总 | ✅ 本次完成 | 见末尾 | 8 个 Robolectric 测试覆盖 4 个 P0 bug |

---

## 各任务测试汇总

### 任务 8 — HomeNavigationTest（Robolectric JVM）
- 测试数：7
- 关键断言：4 栏顺序、zh/en 标签、默认选中 schedule、按 tag 替换无回栈、重建保留选中、DayNight 主题解析不同 colorPrimary
- 证据：`docs/superpowers/plans/evidence/batch-1/task8.txt`
- 双审查：规格 ✅ + 质量 APPROVED（3 LOW + 1 INFO 已登记）

### 任务 9 — DecisionParserTest + OpenAiCompatibleClientTest（Robolectric JVM）
- 测试数：27 + 11 = 38
- 关键断言：白名单 key、严格类型校验、JS 注释尾拒绝；HTTP 401/500、超时、空 choices、网络失败、密钥回显已脱敏
- 证据：`docs/superpowers/plans/evidence/batch-1/task9.txt`
- 审查修复：401 错误体脱敏、JS 注释尾拦截

### 任务 10 — AnalysisCoordinatorTest（instrumented）
- 测试数：6 + 1 = 7
- 关键断言：铁律——每次 analyze 注入全量有效集（8/8、120/120、[]、跨 source 同步），profile Top30 + markUsed 排序
- 证据：`docs/superpowers/plans/evidence/batch-1/task10.txt`
- 审查修复：withContext(Dispatchers.IO)、ProfileRepository.insert 收 epoch

### 任务 11 — DecisionApplierTest（instrumented）
- 测试数：16 + 6 = 22
- 关键断言：conf<0.7 进 draft、update 降级、过去拒绝、冲突检测、ignore 仅 audit、ai_created 恒写、归档 target 不挂载不复活、ISO 往返校验
- 证据：`docs/superpowers/plans/evidence/batch-1/task11.txt` + `task11-review.txt`
- 审查修复：SMART resolver 非法日期回退、跨事件冲突、blank 字段归一

### 任务 12 — TextInputIntegrationTest（instrumented）
- 测试数：4，全部通过（API35 emulator-5554）
- 关键断言：fragment/ViewModel 分析→真实 SQLite 落 item；ignore → Ignored 终态；conf<0.7 → Draft；空文本拒绝
- lead 收尾修复（真实缺陷）：①未配置 API 时构造崩溃 → DeferredLlmClient 推迟解析；②ignore 无终态 → AnalysisState.Ignored；③测试夹具缺 reason 字段（测试缺陷）
- 证据：`docs/superpowers/plans/evidence/batch-1/task12.txt`

### 任务 13 — ScheduleViewModelTest（Robolectric JVM）
- 测试数：7，全部通过
- 关键断言：事件分组、task_done 切换、今日审计（新增/忽略/修改）、空态、搜索过滤
- 证据：`docs/superpowers/plans/evidence/batch-1/task13.txt`

### 任务 14 — 提醒与撤销集成测试
- 最终全量：JVM 131 + 设备 94，全部通过（API35 emulator-5554；`bash-f4ccc4f465774bc2`）。
- 新增真实 checkbox 完成、生产撤销按钮、task/memo 类型切换、软删除、过去时间提醒过滤和事务记录测试；具体类数不代表本任务总覆盖范围。
- 关键断言：调度/取消、future-only、重启重建、同事务写 reminder、批量软删幂等、无 audit 行幂等边界
- 审查加固：真实 `DecisionApplier → change_transaction/audit → reminderSync → AiUndoRepository` 生产链端到端用例；日程页撤销按钮与 Snackbar；AI 创建后同步 AlarmManager。
- 证据：`docs/superpowers/plans/evidence/batch-1/task14.txt`

### 任务 15 — AppPickerDialogTest（Robolectric JVM）
- 测试数：8
- 关键断言：
  1. `sameNameAppsShowLabelAndPackageOnTwoRows` — QQ/QQ HD 同名两行显示
  2. `searchFiltersByLabelOrPackage` — EditText 实时过滤
  3. `checkedStateSurvivesFilterChanges` — 过滤后勾选状态保留
  4. `systemAppsHiddenByDefault` — 默认隐藏系统应用
  5. `togglingSwitchShowsSystemApps` — 开关后显示厂商预装（小米/华为）
  6. `filterRuleCandidatesShowPackageName` — 过滤规则候选两行显示
  7. `excludesSelfPackage` — 排除本应用
  8. `saveProducesSortedDeduplicatedPackages` — 去重排序逗号分隔

---

## 四个 UI P0 bug 修复对照（DESIGN.md 批 1 ⑤）

| Bug | 旧实现 | 新实现 | 测试 |
|-----|--------|--------|------|
| 不可搜索 | 多选 dialog 无搜索框 | EditText + TextWatcher 实时过滤 label/package | `searchFiltersByLabelOrPackage` |
| 不显示包名 | 仅显示应用名 | 每项两行 label + package | `sameNameAppsShowLabelAndPackageOnTwoRows` |
| 过滤规则候选无包名 | `AlertDialog.setItems(appNames)` | Mode.FILTER_RULE_CANDIDATES 复用同一 adapter | `filterRuleCandidatesShowPackageName` |
| FLAG_SYSTEM 硬过滤漏厂商预装 | `filter { (flags and FLAG_SYSTEM) == 0 }` | 移除硬过滤；默认隐藏 + Switch 显示 | `systemAppsHiddenByDefault` + `togglingSwitchShowsSystemApps` |

---

## 已知遗留问题

1. 最终全量回归：JVM 131 项、API 35 设备 96 项，均无失败和跳过。`assembleDebug` 和 `lintDebug` 通过。日志为 `.tooling/batch1-final.log`。
2. ~~AppGraph 缺字段~~ — 已补齐 analysisCoordinator/decisionApplier（lazy + DeferredLlmClient）。
3. ~~ReminderScheduler PendingIntent 可空性~~ — 已修复（requireNotNull + 重试）。
4. **过滤规则对话框行点击行为。** 当前 MainActivity 通过 `onCheckedChange` 触发规则编辑器（行点击切换勾选触发回调），未来任务可改为 adapter 支持纯点击模式（无 checkbox）。
5. **任务 8 双审查登记的 3 LOW + 1 INFO。** 详见 `task8.txt` 末尾；非阻塞，留给任务 13 落地真实 fragment 时统一处理。
6. **NotificationListenerService instrumented 覆盖。** 通知监听路径的设备级自动化（真实投递通知→监听→分析）无法在 headless emulator 稳定投递通知， TextInputIntegrationTest 覆盖同一协调器+applier 端到端链路；通知入口的 UI 级验证留待真机手工验收。

---

## 验证命令

```bash
# 仅本任务
bash ./gradlew :app:testDebugUnitTest --tests "com.example.qqaihelper.ui.AppPickerDialogTest" \
  --console=plain -Dkotlin.compiler.execution.strategy=in-process

# 批 1 全量回归
bash ./gradlew :app:testDebugUnitTest :app:connectedDebugAndroidTest \
  --console=plain -Dkotlin.compiler.execution.strategy=in-process

# 装配 + lint
bash ./gradlew :app:assembleDebug :app:lintDebug \
  --console=plain -Dkotlin.compiler.execution.strategy=in-process
```

所有 Gradle 命令必带环境导出：JAVA_HOME=temurin-17、HOME/TMPDIR/XDG_CACHE_HOME/ANDROID_HOME/ANDROID_USER_HOME/ANDROID_AVD_HOME/GRADLE_USER_HOME 全部指向 `$PWD/.tooling/...`、JAVA_TOOL_OPTIONS=-Duser.home=$PWD/.tooling/home。

---

## 提交记录

- 任务 12：`66aaeb4` feat: wire text input and notifications to analysis coordinator
- 任务 13：`bb0dba9` feat: group schedule page by event with audit and search
- 任务 14：`5d9971f` feat: add alarm reminders and one-tap AI undo
- 任务 15：`6e519f3` feat: complete searchable app picker and batch one delivery
