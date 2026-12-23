# 测试质量检查：哪些回归仍会通过测试

基准提交：`91a196d4d6e7bb0e2d1c906239ee7c1442018050`。本轮检查测试可信度、条件覆盖和模块衔接。P1 表示应优先修复，P2 表示需要补强。优先级针对测试风险，不代表已确认线上故障。

**结论：已复现两类“实现失效，测试仍通过”的情况。** 工具参数错误测试可以脱离全部业务类通过；删除会话释放操作、只留下同文注释，测试也通过。还发现定时调度测试与实际执行路径脱节、旧库样本预装了新结构，以及后台任务出错但测试仍通过。现有证据足以判断这些测试的局限，无法据此判断作者是否故意编造。

## 范围与证据

- 扫描 14 个模块的 497 个 JVM 测试源文件和 35 个 Android 设备测试源文件，对照 CI 命令，抽查高风险用例、生产调用和跨模块依赖。未逐条人工审查全部用例，也未测量行或分支覆盖率。
- [该提交的 JVM 与 Web CI](https://github.com/DDwsgood/rikkahub-agent/actions/runs/51085348710)：汇总 JUnit XML，JVM 共 3,884 条，3,879 通过、5 失败、0 跳过。5 条均在 `app`。Web 默认测试和类型检查通过。两项 Android 模拟器任务均被取消，Bot 任务汇总时读到 0 条设备结果，无法确认设备端表现。
- **后续变更：** 检查期间新增提交 `a99cea17f`，仅改了 `PreferencesStore.kt` 和 `CoroutineUtils.kt`，未改测试。[新 JVM CI](https://github.com/DDwsgood/rikkahub-agent/actions/runs/51088243006) 和两项模拟器任务在核查时仍在运行。下文 5 条超时及异常次数仅对应基准提交。
- 本地隔离实验使用已有编译产物和临时源码副本，未重新构建应用。数据库对照使用仓库导出的 v34 建表语句和内存 SQLite。单独运行 Web 组件及 trace-cli 测试。未调用收费翻译服务，未在用户设备上运行测试。
- 下文 `T/`、`A/`、`P/` 分别表示 `app/src/test/java/me/rerere/rikkahub/`、`app/src/androidTest/java/me/rerere/rikkahub/`、`app/src/main/java/me/rerere/rikkahub/`。行号按基准提交。

## P1：测试通过仍会漏掉的回归

### 1. 工具参数错误：测试在验证自己生成的结果

`T/data/ai/InvalidToolArgsEnvelopeTest.kt:20–107` 自己拼出错误 JSON，包括 200 字符截断、重试提示和异常名，4 条用例都读取这个副本。实际解析和错误返回在 `P/data/ai/GenerationLoop.kt:1584–1603,1816–1850`。生产代码即使把超长输入原样返回给模型，这 4 条用例也不会感知。

**隔离实验：** 只保留该测试类及其匿名内部类、JUnit、Hamcrest、Kotlin 标准库和序列化依赖，用 JUnitCore 运行，未加载项目业务类，结果 **4/4 通过**。

**验收：** 从生产入口传入截断 JSON、非对象和合法输入，检查实际工具输出、错误时调用次数为零、后续合法调用可执行。对 200/201 字符做边界检查；临时去掉生产截断后，测试必须失败。

### 2. 会话和审批：源码顺序无法证明异步操作已完成

`T/service/TurnSessionPinTest.kt:21–47` 用字符串搜索检查会话引用。对照 `P/data/bot/TaskSessionEngine.kt:1730–1747`，测试专用执行器还可以提前返回，绕过引用管理。

**对照实验：** 只改变测试所读取的临时 `TaskSessionEngine.kt`，不编译变更后的业务源码。原文 **2/2 通过**；把 `chatService.removeConversationReference(convId)` 变成同文注释仍 **2/2 通过**；删去该文字后才有 **1 条失败**。这证明测试能检测文字消失，无法检测运行时泄漏。

`T/service/ToolApprovalSecurityTest.kt:149–180` 和 `T/service/ApprovalScopeGrantOrderingTest.kt:156–169` 同样按源码顺序检查保存、授权、等待和恢复。前者另有真实校验逻辑测试，但 `T/web/routes/WebToolApprovalRouteTest.kt:89–126` 截止于回调，`T/data/ai/ChatApprovalIntegrationTest.kt:35–64` 手动构造批准状态。这些用例合起来仍未贯通 `P/service/ChatService.kt:2196–2302`。

**验收：** 让授权写入暂停，确认完成前不恢复；写入失败、重复提交、过期审批不可扩大权限，尚有另一项待审时不可提前执行。正常结束、异常、取消后都检查引用回到初始值。去掉实际等待或释放调用应立刻触发失败。

### 3. 定时任务：测的是预先写好的步骤表

`T/service/CronJobSchedulerTest.kt:283–320` 验证 `P/service/CronJobScheduler.kt:50–68` 返回的步骤清单。该函数未使用 `exactArmSucceeded`，实际调度和重新设定闹钟的路径（263–330、696–744 行）也未调用它。即使真实调度先撤销旧闹钟再持久化新任务，清单仍然正确。第一条顺序断言还会放过缺失的持久化步骤：`indexOf` 返回的 `-1` 小于取消步骤的索引。

`A/service/CronJobWorkerInstrumentedTest.kt:29–41,91–130` 使用了真实数据库和执行组件，但由测试自己串联写记录、执行、计数和推进计划，未运行 `CronJobWorker.doWork`。它可验证组件，不能证明实际任务不会重复执行或越权。

**验收：** 让实际调度入口使用能记录调用的队列和闹钟替身，验证入队失败保留旧计划、精确闹钟权限被撤销时有可用后备路径。两个任务同时争抢同一执行时刻时，检查外部操作和成功计数都只有一次。

## P1：失败原因和测试环境

### 4. 设置初始化存在竞态，后台异常未传给测试

按 CI 失败栈定位，5 条都在等待设置状态。不能将这些超时直接算作 5 个业务功能故障。

| 用例位置（`T/` 下） | 实际停在何处 |
|---|---|
| `data/ai/mcp/McpAuthorizationConnectionTest.kt:126` | 等待初始化结束，5 秒超时 |
| `data/ai/mcp/McpOAuthCoordinatorTest.kt:674,687` | 等待初始空列表，尚未验证未过期令牌 |
| `data/ai/mcp/McpSessionRegistryConcurrencyTest.kt:76,120` | 等待初始设置，尚未验证连接中修改配置 |
| `data/ai/mcp/control/McpControlToolsRollbackTest.kt:78,256` | 等待旧服务配置可见，尚未执行回滚 |
| `data/datastore/SettingsMergeInterleaveTest.kt:148–174` | 原始存储四项检查已通过，界面订阅的状态未在 2 秒内同步 |

这 5 个类的错误日志均出现 `KoinApplication has not been started`。`P/data/datastore/PreferencesStore.kt:165–185,955–972` 构造期间启动设置收集，默认回调需从 Koin 获取模板引擎。测试在构造完成后才替换回调，例如 `McpOAuthCoordinatorTest.kt:660–669`。若首次更新先到，回调可能抛错，`P/utils/CoroutineUtils.kt:11–26` 中收集随之结束，错误日志又调用了 JVM 测试环境中未模拟的 `Log.e`。这是有栈和调用顺序支持的共同原因候选；日志按类汇总，尚未逐例锁定因果。

**通过的测试也有异常。** 另有 13 份无失败的测试类报告共出现 47 次 `Exception in thread`：44 次涉及 `Log.e`，部分发生在取消清理时；2 次是 `Wave1RuntimeFixTest` 报告中 `TaskSessionEngine.runTaskTurn` 获取 `ChatService` 时 Koin 未启动；1 次是 OAuth 回环端口占用，该类包含端口回退场景。47 是日志次数，不能当作失败用例数。特别应排查 `T/data/bot/Wave1RuntimeFixTest.kt:312–405,1004–1025`：派发断言通过时，后台执行仍可中断。

**新提交的剩余风险：** `a99cea17f` 已单独处理协程取消，默认设置回调也用 `runCatching` 包裹了模板引擎获取和缓存清理，但没有检查结果。即使超时消失，真实的缓存清理失败也可能静默发生。应补一例验证设置修改后模板确实更新，并验证清理异常可被观测。

**验收：** 在启动收集前注入依赖；让测试拥有并等待后台任务，区分正常取消和真实错误。故意让后台抛错，所属测试必须捕获并失败。重复并发运行上述用例，同时核查原始存储、订阅状态和后台异常，避免仅放宽超时或吞掉异常。

### 5. 截图数据违反外键，还会改写共享状态

`A/bot/BotUiScreenshotTest.kt:86–100,140–176,219–242,300–310` 在父会话创建前保存其产物。`P/data/repository/TaskArtifactRepository.kt:29–32` 直接写库；`app/schemas/me.rerere.rikkahub.data.db.AppDatabase/34.json:1647` 要求 `task_artifacts.task_conversation_id` 引用已有会话。

**数据库对照：** 在空库按 v34 建表并开启外键，先插入产物得到 `FOREIGN KEY constraint failed`；相同 ID 先插会话再插产物，成功写入 1 行。残留父记录可能掩盖顺序问题。测试还替换服务商列表、删除全局记忆，结束时只关闭界面。不要在保留真实数据的安装上运行。

**验收：** 每例使用独立数据库和设置，先建父记录，失败时也要清理。清空后单跑和反序连跑均应成功。英文截图（586–603 行）应检查界面标签的英文内容，区分用户文本；仅检查控件出现和 PNG 数量无法证明界面翻译完整。

### 6. 旧备份测试携带了本应由恢复逻辑补齐的新结构

`A/data/db/ImportedDatabaseReconcilerTest.kt:48–51,179–216,225–247` 用当前 v34 建库，删除 8 张表后改写版本与标识。对照导出的建表语句按清单删除后，`task_sessions`、`task_artifacts`、`MemoryEntity` 的 4 个新字段和 `ConversationEntity.chat_model_id` 仍在。即使 `P/data/db/ImportedDatabaseReconciler.kt:189–249` 漏掉部分补建操作，这份样本仍可通过。负对照（65–87 行）手动注册的迁移也只到 v32，与 `P/data/db/AppDatabaseFactory.kt:28–30` 有差异，可能先因迁移链不完整而失败。

**验收：** 固定一份脱敏旧库或经核对的历史建表脚本，恢复前先断言目标表、列确实缺失。负对照使用完整生产迁移链，核对具体异常和列名；恢复后检查原始数据、外键、补建结构及第二次打开。删掉任一必要补建操作，测试应失败。

## P2：覆盖缺口和重复计数

| 位置 | 漏检情形与建议 |
|---|---|
| `T/data/bot/CapabilityPackDirectoryConsistencyTest.kt:18–121`、`T/service/CoreToolExposureTest.kt:52–75` | 工具名表由测试手写，最后又用同一目录推导两边的选项；`selectDirectLocalToolNames` 没有生产调用。保留目录校验，另从 `P/data/ai/tools/LocalTools.kt:767–785,869–892` 和 `P/service/ChatService.kt:3161–3177,3323–3339` 的真实组装路径核对主助手、后台任务在启用、禁用、撤权时可见且可执行的工具。 |
| `T/data/ai/GenerationHandlerResumeToolSelectionTest.kt`、`GenerationLoopResumeToolSelectionTest.kt` | 两份用例仅类名和注释不同，14 条对应 7 个场景，调用相同函数。合并后把新增用例用于跨轮恢复、部分执行和重复回调。 |
| `T/service/CronJobSchedulerTest.kt:89–95,117–126,371–386` | 两个不同名称的用例输入相同，未传入所称旧配置；夏令时用例期望纽约 3 月 9 日 02:00，却允许 3 月 10 日。应加载旧配置，并断言精确时刻。 |
| `T/utils/GenerationNetworkRecoveryTest.kt:116–121`、`T/data/ai/tools/local/FileManagerToolTest.kt:88–96` | 重复注册只检查不崩溃；创建两个文件后，返回 `[]` 仍能通过。分别断言实际处理次数和文件名集合。 |
| `*/src/test/**/ExampleUnitTest.kt` | 8 个模块保留 `2 + 2 = 4`。`material3`、`web` 两个模块的 JVM 测试各仅此一条。应从业务覆盖统计中剔除；独立的 `web-ui` 另有测试。 |

### CI 实际选取范围

- `.github/workflows/unit-tests.yml:3–8,37–39,70–86` 在 PR 跑 JVM 和 Web。两个模拟器工作流按指定分支推送或手动触发：[Bot、Room 等](https://github.com/DDwsgood/rikkahub-agent/actions/runs/51085348059)、[QuickJS 与 WebView](https://github.com/DDwsgood/rikkahub-agent/actions/runs/51085348088)。按 `android-ui-screenshots.yml:74` 和 `verify-quickjs-webview.yml:54` 的类名单，常规设备任务选中 **124 条中的 63 条**，这是配置统计，不表示实际通过数。
- 其余 61 条中，最值得补入的是 **7 个旧迁移类的 23 条**，包括 `A/data/db/migrations/Migration_30_32_Test.kt:61,87` 的历史数据与重复列场景。另有 llama-cpp 27 条、示例包名 9 条、单独条件运行的设备冒烟测试 2 条。按模型和设备依赖分组；先纠正 `A/ExampleInstrumentedTest.kt:19–20` 与 `app/build.gradle.kts:22,169` 不符的包名。
- `web-ui/package.json:11` 只匹配 `tests/*.test.ts`，遗漏 `intelligent-ui/runtime.test.mjs`；现有工作流也未调用 `trace-cli` 测试。本地分别在对应目录运行 `node --test intelligent-ui/runtime.test.mjs` 和 `bun test test/providers.test.ts test/recorder.test.ts test/sse.test.ts`，结果 **6/6、15/15 通过**。可直接纳入常规检查。

## 建议修复顺序

1. 先让失败可信：隔离设置与截图环境，等待后台任务结束并上报真实异常，重跑五个超时用例及设备测试。
2. 再让通过可信：优先改工具参数、会话释放、审批、调度和恢复测试。每处用一次可逆的故障注入验收：故意破坏对应生产行为时失败，恢复后通过。
3. 补上旧迁移、Web 组件和命令行测试，再合并重复用例。可参考 `ai/src/test/java/me/rerere/ai/provider/stream/StreamTraceReplayTest.kt:163–210` 的真实解码和独立结果检查、`T/data/sync/PendingRestoreTest.kt:64–80,135–177` 的失败后磁盘状态检查，以及 `A/data/db/migrations/Migration_33_34_Test.kt:116–173` 对有效记录、孤儿记录和级联删除的分别验证。
