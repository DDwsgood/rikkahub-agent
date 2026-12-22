# Rikkahub Bot 架构清理修复报告

- **日期**：2026-12-20
- **分支工作区**：`feat/bot-architecture`（基于审计报告 `docs/bot-architecture-cleanup-audit.md`）
- **原则**：只修复已完成源码通读、能确认边界与调用方、且不依赖未决架构/数据库迁移的问题；未改动 P0 既有修复，也未覆盖工作区中已有的其他修改。

---

## 一、已修复问题

### 1. 核心正确性与数据统计

| 问题 | 修复内容 | 主要文件 |
| --- | --- | --- |
| `ChatSizeChecker` 警告条件错误 | `showWarning` 由 `&&` 改为 `||`，任一阈值超限即提示 | `ui/pages/chat/ChatSizeChecker.kt` |
| `MessageQueue.failReplyWaiters` 未同步 | 加 `@Synchronized` | `service/MessageQueue.kt` |
| `SolarTimes` 丢弃 UTC 日期进位导致夏令时切换日偏移 | 以 `date.atStartOfDay(UTC).plusSeconds(...)` 计算，保留跨日偏移并新增悉尼 DST 前一日测试 | `workflow/condition/SolarTimes.kt`、`SolarTimesTest.kt` |
| `ChatDeltaTracker` 非法 JSON 崩溃与兜底 ID 冲突 | 捕获解析异常返回空 delta；预收集显式 ID，生成 `call_$i` 时避开冲突并防同批重复 | `llama-cpp/.../ChatDeltaTracker.kt`、`ChatDeltaTrackerTest.kt` |
| 迁移推断 `PHONE_DAILY` 过窄 | 纳入剪贴板、TTS、电池、WiFi、存储、分享、亮度、音量、媒体、应用启动、SystemIntents；保留现有测试约束，未纳入单独 NFC | `data/bot/BotModels.kt` |
| `task_dispatch` 模板默认值哨兵覆盖显式 `balanced` / `internal_report` | `TaskDispatchRequest` 的 `modelTier` / `presentationMode` 改为可空；未传时退回模板或默认值，显式值优先 | `data/bot/TaskSessionEngine.kt`、`data/bot/TaskTools.kt` |
| `clearToolApprovalWait` 误清较新的审批等待 | 仅清理 `id == expectedId` 的内存与 DB 挂起项 | `data/bot/TaskEscalationCoordinator.kt` |
| `cancelTask` / `finishExternalSession` 在无活跃 Job 时残留内存映射 | 补齐 `deliveryTargetsByTask`、`taskReports`、`ConversationSystemAddendum` 清理 | `data/bot/TaskSessionEngine.kt` |
| 任务会话重复注入残缺 `<task_brief>` | 移除系统提示中的标题级重复 `<task_brief>`，只保留完整首条用户消息 | `service/ChatService.kt` |
| `task_answer` schema 缺少 `escalation_id` | 补齐 schema 并更新过时描述；`task_dispatch` 档位枚举补 `custom` | `data/bot/TaskTools.kt` |
| `ConversationSession.isInUse` 漏检活跃任务/提交中/串行互斥量 | 纳入 `activeJobs`、`submittingMessage`、`sendExecutionMutex.isLocked`（加锁读取） | `service/ConversationSession.kt` |
| 记忆整理扫描只覆盖默认助手最近 15 个会话 | 新增按 `update_at >= cutoff` 跨助手查询的 DAO/Repository 方法，整理工具使用截止时间窗口最多 200 个会话 | `CoreMemorySystem.kt`、`ConversationRepository.kt`、`ConversationDAO.kt` |
| 统计口径包含 Scratchpad/Task 且重复计数历史分支 | 统计 SQL join `task_sessions` 排除 `scratchpad/task`，只统计 `select_index` 选中的消息分支；会话总数改用可见会话计数 | `MessageNodeDAO.kt`、`ConversationDAO.kt`、`StatsVM.kt` |
| 删除无 Conversation 行的任务会话遗留产物 | 删除任务会话时始终调用 `TaskArtifactRepository.deleteForTask` | `ChatDrawerVM.kt` |
| 完成通知与工具审批通知共用 ID 1 | 工具审批通知改用 ID 2，避免互相覆盖 | `service/ChatService.kt` |

### 2. S3 / WebDAV 同步客户端

| 问题 | 修复内容 | 主要文件 |
| --- | --- | --- |
| S3 endpoint 大小写 scheme、路径前缀破坏 Host/SigV4、URL 未编码路径 | 拆分 `host`（仅 authority）、`basePath`，scheme 判断忽略大小写；SigV4 canonical URI 包含 basePath；请求 URL 使用与签名一致的编码路径 | `data/sync/s3/S3Config.kt`、`AwsSignatureV4.kt`、`S3Client.kt` |
| S3 XML 分片 `TEXT` 覆盖字段 | 累积同一文本节点后再解析字段 | `S3Client.kt` |
| S3 备份列表只读第一页（>1000 个丢历史） | 按 `isTruncated` / `nextContinuationToken` 循环翻页 | `S3Sync.kt` |
| WebDAV 路径段未编码、可传入 `..` / `%2e%2e%2f` | 逐段校验解码前后路径，拒绝 `.` / `..`；对路径段做 URL 编码 | `data/sync/webdav/WebDavClient.kt` |
| WebDAV `list()` 无条件 `drop(1)` 可能丢真实备份 | 按请求集合 URL 路径识别并排除自身集合条目，而非按位置丢弃 | `WebDavClient.kt`、`WebDavClientTest.kt` |
| WebDAV PROPFIND XML 分片 `TEXT` 截断 | 累积文本节点后再处理 | `WebDavClient.kt` |

### 3. 定时 / 触发器 / Workflow

| 问题 | 修复内容 | 主要文件 |
| --- | --- | --- |
| App 更新广播误触发 `boot_completed` 工作流 | 区分 `ACTION_MY_PACKAGE_REPLACED` 与真实启动，重试链路保留该标记；`CronReconcileWorker` 仅在真实启动时派发 boot 工作流 | `service/CronBootReceiver.kt`、`service/CronReconcileWorker.kt` |
| 耳机 sticky 广播注册误触发、缺 extra 误判拔出 | 耳机监听忽略注册时回放的 sticky 首条；`state` 非 0/1 直接忽略 | `workflow/trigger/BroadcastTriggers.kt` |
| WiFi 中间态重复触发 `WifiDisconnected` | 仅处理 `CONNECTED` / `DISCONNECTED` 状态，按真实连接/断开转换去重，首次即断开不误报 | `BroadcastTriggers.kt` |
| Workflow 详情“Edit”跳到随机会话 | 改为跳转主 Bot 会话 `MAIN_BOT_CONVERSATION_ID` | `workflow/ui/WorkflowDetailScreen.kt` |
| Workflow 详情 Run-now 可重复点击 | 执行期间禁用按钮并防重入 | `WorkflowDetailScreen.kt` |
| Workspace 提示词残留孤立列表项 | 合并为完整 workspace 工具说明 | `data/ai/transformers/WorkspaceReminderTransformer.kt` |

### 4. Workspace 与本地文件工具

| 问题 | 修复内容 | 主要文件 |
| --- | --- | --- |
| `WorkspaceFileSystem.tree` 跟随软链接、子目录路径基准不一致 | 跳过所有软链接，`isDirectory`/`size` 使用 `NOFOLLOW_LINKS`；条目路径改为相对 `root`，与 `list/glob/grep` 一致 | `workspace/.../WorkspaceFileSystem.kt`、`WorkspaceTreeTest.kt` |
| 读取大小检查后无流中上限 | `WorkspaceFileSystem.readText` 与 `WorkspaceManager.readText` 改为有界流式读取 | `WorkspaceFileSystem.kt`、`WorkspaceManager.kt` |
| `rootfsTree` 忽略 sdcard 模式与额外 bind mount | `rootfsTree` 接收并传递模式/额外挂载；`readFolderTree` 在挂载锁内读取并传入有效配置 | `WorkspaceManager.kt`、`WorkspaceRepository.kt` |
| `executeCommand` 未登记前台进程，无法被 `killAllForeground` 终止 | 统一走 `startTrackedForegroundCommand` / `finishTrackedForegroundCommand`，保留 127 错误语义 | `WorkspaceManager.kt` |
| `startBackground` 漏传兼容模式且在超限前就启动 PRoot | 增加 `shellCompatibilityMode` 透传；启动前先 `ensureCapacity`，并检查 `MAX_BG_PROCESSES` | `WorkspaceManager.kt`、`WorkspaceRepository.kt`、`WorkspaceBackgroundProcesses.kt` |
| 后台进程 `kill/killAll` 持全局锁等待进程树终止 | 锁内只摘除条目，锁外执行终止 | `WorkspaceBackgroundProcesses.kt` |
| 进程树枚举只扫主线程 children / 无环保护 | 扫描 `/proc/$pid/task/*/children`，用 visited 集合防环 | `ManagedWorkspaceProcess.kt` |
| stderr 环形缓冲按 Latin-1 解码 | 按 UTF-8 字节解码 | `ManagedWorkspaceProcess.kt` |
| `FileBatchTools` 覆盖移动丢备份、忽略返回值、跟随软链接、目录移入自身 | 无跟随复制/删除、临时文件+备份+失败恢复；`src == target` 覆盖移动安全无操作；目标重新过 `PathSafetyGuard`；检查所有返回值；新增测试 | `FileBatchTools.kt`、`FileBatchToolsTest.kt` |
| `ExternalStorageTools` 卷授权子串误判、`uuid == null` 恒 false、缺 `content_uri` | 按 `/tree/` 文档 ID 卷根精确匹配、主卷回退 `primary`、返回匹配 `content_uri`；新增纯函数测试 | `ExternalStorageTools.kt`、`ExternalStorageToolsTest.kt` |
| SAF 授权启动无异常保护，超时/取消泄漏缓冲条目 | `startActivity` 捕获异常转错误结果，`finally` 始终清理缓冲条目 | `ExternalStorageTools.kt` |
| Workspace 详情文件菜单重复“导出”，Rootfs 页仍显示导入文件 | 删除重复菜单项；导入按钮仅 FILES 页显示 | `WorkspaceDetailPage.kt` |

### 5. Transformers / 设置与 Bot UI

| 问题 | 修复内容 | 主要文件 |
| --- | --- | --- |
| `DocumentAsPromptTransformer` 附件顺序反转、XML 注入、无大小上限、无 WORKSPACE 仍广告路径 | 按原 part 顺序一次性前置；文件名/路径 XML 转义，内容用 CDATA 并转义 `]]>`；8 MiB 文件上限；仅启用 WORKSPACE 包时输出 `/upload` 路径 | `data/ai/transformers/DocumentAsPromptTransformer.kt` |
| 搜索详情页按列表索引保存/删除，重排后改错服务 | 按稳定 `serviceId` 更新与删除 | `ui/pages/setting/SettingSearchDetailPage.kt` |
| Telegram 运行状态不刷新、无 token 时无法停止、白名单重排/键盘类型限制 | Service 暴露 `running` StateFlow；停止不要求 token；白名单不再排序，输入键盘支持负号与逗号 | `service/TelegramBotService.kt`、`SettingTelegramPage.kt` |
| 工具审批页缺少三档权限选择器，关闭 YOLO 降级为 MANUAL | 增加 Manual / Auto review / Full access 三档选择；`setYolo(false)` 改为回到 `AUTO_REVIEW` | `SettingToolApprovalsPage.kt`、`ToolApprovalPreferences.kt` |
| Bot 卡片组合期改状态、跳设置不关 sheet、陈旧工具审批仍弹成功 | 改为 `LaunchedEffect` 关闭；导航前关闭弹窗；工具审批校验当前挂起项 ID，失效/空 `toolCallId` 提示过期 | `BotChatCards.kt`、`TaskSessionDetailPage.kt` |

---

## 二、验证结果

### 已执行

1. 编译通过：
   - `./gradlew --offline :app:compileDebugKotlin :workspace:compileDebugKotlin :llama-cpp:compileDebugKotlin`
2. `:workspace:testDebugUnitTest`：全部通过。
3. `:llama-cpp:testDebugUnitTest`：全部通过。
4. `:app:testDebugUnitTest`：2234 个测试，2232 通过，2 个失败见下节。
5. 新增/受影响的定向 App 测试均通过，包括：
   - `SolarTimesTest`
   - `WebDavClientTest`
   - `FileBatchToolsTest`
   - `ExternalStorageToolsTest`
   - `TaskEngineAndEscalationTest`
   - `MessageQueueTest`
   - `DocumentAsPromptTransformerTest`
   - `ChatApprovalIntegrationTest`
   - `Round2ReviewRegressionTest`

### 未执行

- Android 模拟器/真机 UI 与 instrumentation 测试未执行。
- 完整 release CI 构建未执行。

---

## 三、既有失败/疑似审计冲突（仅报告，未覆盖既有修复）

1. **两个 App 单元测试与既有 P0 修复不一致**（本次未修改这些测试或覆盖 P0 代码）：
   - `PathSafetyGuardTest.data data root itself is blocked`：测试仍期望 `/data/data` 返回 `null`（允许），但当前 P0 防护实现已阻止 `/data/data` 根路径。
   - `McpAlwaysAllowExclusionTest.other side-effecting MCP tools allow always-allow`：测试仍期望 `mcp_set_enabled` / `mcp_set_tool_approval` 允许 Always Allow，但当前 P0/P1 修复已将它们加入 `NO_ALWAYS_ALLOW`。
   - 建议后续更新这两个旧测试断言以匹配已生效的安全修复。
2. **NFC 迁移冲突**：审计 P1 要求 `migrateLegacyLocalTools` 补入 NFC，但既有回归测试 `Round2ReviewRegressionTest.UI-P1 legacy migration preserves user opt-outs and does not map NFC alone to PHONE_DAILY` 明确要求单独 NFC 不映射 `PHONE_DAILY`。本次保留既有测试约束，未将 NFC 加入迁移推断，其余列出的日常能力已补入。

---

## 四、本次未处理的主要剩余项及原因

为了不引入未验证的行为或依赖未决设计，以下类别未在本次改动：

- **需要 Room schema 迁移/持久化设计**：`TaskEscalationCoordinator` 挂起状态跨进程恢复、一次性能力授权跨重启持久化、外键级联/缺失索引、`workflow_runs` 事务与引擎锁等。
- **需要较大状态机/并发重构**：`TaskSessionEngine` dispatch/steerTask 异常回滚、`task_wait` 并发与 `canParentAnswer=false` 行为、Workflow 触发记录生命周期、`AgentRun` 与任务账本统一、Cron/Telegram 审批转发与总超时。
- **高风险安全/沙箱大改**：剩余 `FileManagerTool` copy/move 递归与路径边界、`WorkspaceRepository` 大小流上限全链路、`RootfsInstaller` 剩余细节、`WorkspaceSafeFiles` 其他边界。
- **模块级较大改造**：MCP/CodeMode/审批策略剩余项、Transformers（PromptInjection/Regex/Ocr/Template/Placeholder）缓存与 ReDoS、`LiteRt`/`LlamaCpp`/`ModelInstall`、S3/WebDAV UI 并发快照、Telegram/保活/媒体服务竞态。
- **产品/UI 决策项**：完整 Bot 化 `HistoryPage`/`FavoritePage`/`DoctorChecks`/`SettingSubAgentsPage`、旧多助手管理页退场、大量死 UI/死代码/孤儿工具清理与文案迁移、Workspace 统一临时目录约定。
- **审计清单中工作区已先行修复的项**（如 `RootfsInstaller` PAX/上限、`RootfsPatcher`、Web API P0 等）：本次未重复修改或覆盖。

---

## 五、第二轮：产品/UI 决策项（完整 Bot 化与旧 UI 退场）

### 1. 旧多助手管理页退场，仍生效的参数迁入 Bot 设置

| 内容 | 处理 |
| --- | --- |
| `ui/pages/assistant/**`（助手列表、7 Tab 编辑器、SillyTavern 导入、`AssistantVM`/`AssistantDetailVM`）及 `Screen.Assistant*` 路由 | 删除；入口（Bot 档案页、设置首页、抽屉“记忆”胶囊、设置搜索、诊断）全部改指新页面 |
| 新页 **Bot 记忆**（`setting/bot/SettingBotMemoryPage.kt`，路由 `Screen.SettingBotMemory`） | 记忆开关、最近对话引用、时间提醒及间隔、核心画像记忆 + 整理任务入口、长期笔记（分类筛选、置顶、编辑、确认删除，带 `expectedOwnerId`）。修复原 P0“核心记忆 UI 断链”的最终形态 |
| 新页 **Bot 高级设置**（`setting/bot/SettingBotAdvancedPage.kt`，路由 `Screen.SettingBotAdvanced`） | 6 个 Tab：生成（temperature / topP / maxTokens / 上下文消息数 / 流式输出 / 快速路径）、消息处理（独立对话注入开关、消息模板 + 预览、正则，按 ID 编辑与排序）、扩展（快捷短语 / 注入 / 世界书 / 任务会话技能）、MCP、请求（自定义请求头/体）、外观（显示 Bot 名称头像、渐变/图片背景、透明度） |
| 写入方式 | `BotAssistantEditor`：所有修改在 settings 互斥锁内对 `DEFAULT_ASSISTANT_ID` 行做 transform，避免快照覆盖；替换头像/背景时清理旧文件 |
| 已遮蔽字段（name/tags/systemPrompt/allowConversationSystemPrompt/localTools/workspaceId/presetMessages/聊天模型） | 不再提供 UI；数据保留不迁移 |
| 回复头与通知名称 | 主 Bot 显示 `botName` 而非旧助手名 |
| Telegram | Bot 模式下 scratchpad 与主会话创建固定用 `DEFAULT_ASSISTANT_ID`，不再读取无 UI 的旧覆盖项 |

### 2. 历史 / 收藏 / 搜索 / 诊断 / 任务模板 Bot 化
- 历史：去掉“当前默认归属”；主 Bot 置顶在首位；任务与主 Bot 不再显示无意义的置顶按钮；文件夹归属固定为主 Bot。
- 收藏：任务会话跳 `TaskDetail`；删除图标改用通用文案。
- 搜索：去掉助手范围，统一搜索全部可见会话（scratchpad 已在 FTS 查询中排除）；结果标注主 Bot / 任务并按类型跳转。
- 诊断：“默认助手/助手数量”改为“主 Bot 档案 / 主 Bot 模型”；工具组按能力包判断启用状态；Telegram 覆盖项仅在迁移前显示。
- 任务模板页：并发上限固定读写主 Bot；移除旧助手绑定 UI；滑删加确认；重名校验 trim；档位补 `CUSTOM`。`TaskSessionEngine` 并发上限同样钉死主 Bot。

### 3. 死代码 / 死 UI / 死文案
- 删除：`DownloadTool`、`ArchiveTools`、`Ssh*Tool`、`ToastTool`、`DnsCache`、`ImgGenPage/VM`、`ChatWorkspaceFilesSheet`、`ConversationList`、`AssistantPicker`、`UseAssistant`、`SettingTTSPage`、`SettingPreferencesThemePage`、`ChatToolFactory.createTools`、`ChatVM.moveConversationToAssistant`、`ChatDrawerVM` 旧文件夹/滚动成员、`TaskSessionDetailPage` 约 750 行未用组件、零调用 DAO/仓库方法、`buildCategorizedMemoryPrompt`、`ConversationPrefixCache.invalidate/clear`、`resetConversationNodes`，以及只测试这些代码的单测。`ssh_hosts` 等表结构未改。
- 内置技能：删除从不加载的 `agent-core` 资源；`openclaw-converter`、`code-agent` 改用真实工具名（`task_dispatch`、`sdcard_*`、Extensions → Skills 导入）。
- 文案：删除 290 个已无引用的字符串（7 种语言同步删除，无孤立翻译），新增文案提供 en / zh / zh-TW。

### 4. Workspace 统一临时目录
- 客机 `/tmp` 绑定到 `<workspace>/tmp/guest`（与 proot 自身暂存目录隔离），`env -i` 后补 `TMPDIR/TEMP/TMP/XDG_CACHE_HOME/XDG_RUNTIME_DIR`；Shell、后台进程、结构化调用和终端会话一致。
- 文件工具可直接读写 `/tmp`；`clean_tmp` 清理客机 `/tmp`；提示词说明“临时文件放 `/tmp`，交付物放 `/workspace`”。
- 启动清理跳过仍有进程运行的工作区；宿主 `AgentWorkspace/tmp` 与 `termux/usr/tmp` 启动时清空，`task-reports` 保留 30 天。

### 验证
- 已执行：`:app:compileDebugKotlin`、`:workspace:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:workspace:compileDebugUnitTestKotlin` 通过；`:workspace:testDebugUnitTest` 106 个全过；App 定向 15 个测试类 128 个全过（含 Doctor、设置搜索、设置并发、任务引擎、临时目录清理、Workspace 提示词等）。
- 未执行：release lint 与 androidTest 编译（本机离线缓存缺少 release/androidTest 依赖与 lint 工具，需在 CI 跑）；未在设备上验证 UI 与 PRoot `/tmp` 挂载。
- 遗留：`libs.jsch` 依赖与对应 keep 规则已无代码使用，未改构建配置；7 个依赖 `run_js` 的内置技能在主 Bot 会话不可用（任务/临时会话在有 WORKSPACE 或 PHONE_DAILY 包时可用），未改动；`DeveloperPage` 日志卡片为空，仍可从开发者模式进入，未处理。
