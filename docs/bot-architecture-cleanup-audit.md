# Rikkahub Bot 架构遗留项与设计缺陷清理审计报告

- **分支 / 提交**：`feat/bot-architecture`（HEAD `308219a9c`，分叉基准 `c772e9958`）
- **审计方式**：三轮只读源码审查（覆盖 Bot 编排、工具/能力包、定时/Workflow、Telegram/服务、Web API、同步/备份、数据库/DAO、UI/设置/Extensions、`workspace/`、CodeMode/MCP/审批、`GenerationLoop`/Transformers、本地 LLM 包装层；未改动任何业务代码，未执行构建或测试）
- **用途**：后续按优先级逐项清理时的唯一排查清单

> 说明：工作区中既有的 `llama-cpp/native/llama.cpp` 修改不属于本报告范围，全程未触碰。

---

## 目录

1. [优先级总览](#一优先级总览)
2. [P0：高危问题（安全 / 丢数据 / 阻断核心能力 / 破坏单 Bot 不变量）](#二p0高危问题)
3. [P1：用户点名问题的完整根因](#三p1用户点名问题的完整根因)
4. [P1：Bot 编排、能力包、任务引擎与记忆](#四p1bot-编排能力包任务引擎与记忆)
5. [P1：定时任务、Workflow、Telegram、保活与服务](#五p1定时任务workflowtelegram保活与服务)
6. [P1：Web API、备份恢复、数据库与启动回收](#六p1web-api备份恢复数据库与启动回收)
7. [P1：UI、设置、导航、上下文压缩、搜索与工作区](#七p1ui设置导航上下文压缩搜索与工作区)
8. [P2：遗留死代码、文档/技能漂移、文案与边界加固](#八p2遗留死代码文档技能漂移文案与边界加固)
9. [已核对无问题与仍未覆盖的范围](#九已核对无问题与仍未覆盖的范围)
10. [建议清理批次](#十建议清理批次)

---

## 一、优先级总览

| 级别 | 范围 | 数量概览 |
| --- | --- | --- |
| **P0** | Web API 越权读取敏感文件 / 删除主会话 / 篡改多助手、备份丢 `core_memory` 与 workspace、**默认 `AUTO_REVIEW` 绕过 `code_mode` 审批与 `NO_ALWAYS_ALLOW`**、**递归删文件/PRoot 修补跟随软链接越界**、**`browser_new_tab` 绕过 `allowCookies=false` 隔离**、**`ProotOnboardingSheet` 关包不撤回活跃任务**、**编辑器自动预览执行 HTML/SVG JS**、**陈旧澄清兜底误置 `RUNNING`**、核心记忆 UI 断链、通知/定时/Workflow 三层断裂、主 Bot 不知子会话工具、外部入口篡改 `settings.assistantId`、任务通知深链错误、返回栈清空 | 20 组 |
| **P1** | 编排与工具目录漂移、遗留 `SubAgentEngine` 并行、任务引擎与 Workflow/`AgentRun` 缺陷、Telegram/保活/服务竞态、Web API/备份/S3/WebDAV/触发器缺陷、压缩/搜索/工作区临时目录不一致、UI 双源分裂、`workspace/` 安装/后台进程/文件系统、`FileManager`/`FileBatch`/`WorkspaceTools`/`Browser`/`ExternalStorage`、MCP OAuth SSRF/`$ref` DoS/stdio 漏 `workspaceId`、QuickJS 无中断处理器、`GenerationLoop`/10 个转换器/`LiteRt`/`LlamaCpp`/`ModelInstall`、Bot UI 与设置页（MCP/审批/Telegram/网络/无障碍/Extensions） | 100+ 项 |
| **P2** | 未注册的孤儿工具文件（SSH/归档/下载/Toast）、7 个内置 `run_js` 技能不可用、死 UI/DAO/提示词/死设置页、文案漂移、通知 ID 冲突、索引缺失、边界校验 | 70+ 项 |

---

## 二、P0：高危问题

### 安全与数据完整性
- [ ] **Web API 可直接读取 `filesDir` 下任意敏感文件（含明文 API Key）**
  - `app/src/main/java/me/rerere/rikkahub/web/routes/FilesRoutes.kt:118-174`（`GET /path/{path...}`）
  - 不仅限于 `upload/`，可读取 `datastore/settings.preferences_pb`、`datastore/core_memory.preferences_pb`、`datastore/workflow_timecron_slot_checkpoints.preferences_pb`，完全绕过 `WebSettingsDto` 脱敏。
  - 第 `131` 行 `file.canonicalPath.startsWith(filesDir.canonicalPath)` 缺少末尾 `File.separator`，存在路径前缀绕过风险。
- [ ] **备份/恢复静默丢失核心记忆与工作区文件**
  - `app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt:43-68, 164-175`
  - `CoreMemoryStore` 存储在独立 DataStore `datastore/core_memory.preferences_pb`（`data/bot/CoreMemorySystem.kt:39`），既不在 `rikka_hub.db` 也不在 `settings.json`，也不在 `BACKUP_FILE_FOLDERS`（仅含 `upload`、`skills`、`fonts`、`images`、`task_artifacts`）中；`workflow_timecron_slot_checkpoints`、`filesDir/workspace/`（`AgentWorkspace`）、PRoot 的 `filesDir/workspaces/<root>/files/`、`filesDir/chat_drafts/` 同样全部遗漏。
  - Android Auto Backup（`app/src/main/res/xml/backup_rules.xml:13-42`、`data_extraction_rules.xml:24-52`）仅包含 `upload/` 且排除了 `datastore/`，与 `AgentWorkspace.kt:20-22` 注释自相矛盾。
- [ ] **Web API 允许直接删除 `MAIN_BOT_CONVERSATION_ID` 且不停止在飞生成**
  - `app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt:156-163`（`DELETE /{id}`）
  - 直接调 `conversationRepo.deleteConversation(conversation)`，未检查 `MAIN_BOT_CONVERSATION_ID`（对比 `ChatService.kt:865`），也不暂停 `messageQueue`、不取消任务、不调用 `dropSession(id)`。
- [ ] **Web Settings API 完全基于旧多助手模型，且可写入任意 UUID 劫持全局 `SELECT_ASSISTANT`**
  - `app/src/main/java/me/rerere/rikkahub/web/routes/SettingsRoutes.kt:30-139`、`web/dto/WebSettingsDto.kt:33-51`
  - `POST /api/settings/assistant` 不校验助手是否存在或 Bot 模式限制；`WebSettingsDto` 缺失 `botModeMigrated`、`enabledCapabilityPacks`、`fastModelId`、`deepModelId`，也没有 `CapabilityPack`/`TaskSession`/`TaskArtifact`/`CoreMemory` 路由。

### 单 Bot 不变量与核心功能断链
- [ ] **核心画像记忆 UI 与整理调度按钮在实机完全失效**
  - `app/src/main/java/me/rerere/rikkahub/RouteActivity.kt:400-426` 将所有 `Screen.Assistant*` 全部路由到 `AssistantDetailPage(key.id, initialTab)`，导致注入了 `CoreMemoryStore` 的独立 `AssistantMemoryPage.kt:67-118` 成为孤儿代码。
  - `ui/pages/assistant/detail/AssistantDetailPage.kt:172-180` 调用 `AssistantMemoryContent(...)` 时**未传 `coreMemory` 与 `onOpenCurationJob`**，永远显示 `0 / 2000 tokens` 且按钮点击无反应。
- [ ] **主 Bot 无法获知子会话的工具类型与运行时就绪状态**
  - `data/bot/BotPrompts.kt:145-149` 仅给了 5 个能力包的一句话摘要：漏写了空包也默认挂载的基础工具（含 19 个只读 `browser_*`、`search_web`、`code_mode`、`search_tools`、`memory_recall`、`conversation_history` 等）；`workspace` 未列出 7 个工具也未说明 PRoot 未就绪时为零；`phone_daily` 漏写通知/Whisper/剪贴板/媒体/TTS/NFC/系统 Intent；`privacy_external` 笼统写 `"media"` 与前者冲突；未说明哪些工具在任何 Bot 包下都不存在。
  - `data/bot/TaskTools.kt:158-162, 269-271, 437-439` 只传/只回包名，无已挂载工具与依赖状态。
  - `service/ChatService.kt:2336-2366, 2504-2518, 2850-2852` 在主会话剥离了 `agent-core`、`code_mode`、`search_tools`，也没有任何自省工具。
- [ ] **主会话无通知工具，`direct` 定时任务与 Workflow 在三层同时断裂**
  - **工具暴露**：`post_notification` 存在（`data/ai/tools/local/NotificationTool.kt:47-133`），但主会话白名单（`ChatService.kt:2357-2366`）仅有 `[TimeInfo, AskUser, CronJobs, Workflows]`；反过来子会话有 `Notification` 却没有 `CronJobs` 和 `Workflows`（`BotModels.kt:438-499`）。
  - **创建校验**：`LocalTools.kt:663-665, 790-809` 用调用者自己的 `tools` 列表做 `knownToolNamesProvider`，导致 `schedule_job(mode="direct")`（`CronJobTool.kt:101-102`）和 `workflow_create/update`（`WorkflowJson.kt:133-136`）对一切外部工具都报 `unknown_tool`。
  - **执行层**：`CronJobWorker.runDirectWithSummaries`（`CronJobWorker.kt:1167-1194`）和 `WorkflowEngine.fireLocked`（`workflow/execution/WorkflowEngine.kt:259-290`）都读旧字段 `assistant.localTools`（新装默认仅 `[TimeInfo]`，见 `PreferencesStore.kt:1345-1353`），而 Bot 能力包开关从不写该字段，且执行时绕过 `enabledCapabilityPacks` 回收与 `ChatPermissionMode.MANUAL`。
- [ ] **`CronJobWorker.runLlm` 依赖遗留 `assistant.localTools`，永久剥离 `PRIVACY_EXTERNAL` 和 `SCREEN_AUTO`**
  - `service/CronJobWorker.kt:948-953`、`data/bot/BotModels.kt:519-533`
  - `migrateLegacyLocalTools` 从不授予 `SCREEN_AUTO` 或 `PRIVACY_EXTERNAL`（含 `telegram_send_message`、MCP）；新装默认 `[TimeInfo]` 时甚至只能得到 `WORKSPACE`，与 Telegram 系统提示词（`TelegramBotService.kt:1358`）矛盾。
- [ ] **`ShareHandlerPage`（含桌面相机快捷方式）会篡改全局 `settings.assistantId`**
  - `AndroidManifest.xml:186-200`、`res/xml/shortcuts.xml:3-14`、`ui/activity/ShortcutHandlerActivity.kt:28-33`、`ui/pages/share/handler/ShareHandlerPage.kt:83-109`
  - `ACTION_SEND`、`PROCESS_TEXT` 与相机快捷方式均进入旧多助手列表，选中后调 `vm.updateAssistant(assistant.id)` 覆盖全局 `settings.assistantId`，再新建一个无 `SessionKind` 标签的会话并清空返回栈。
- [ ] **`SafeModeActivity` 崩溃恢复仍只提供旧“切换助手”**
  - `ui/activity/SafeModeActivity.kt:75, 98-110, 164-268`
  - 改写 `settings.assistantId` 并清零 `RouteActivity.kt:300-304` 早已不读的 `lastConversationId`，无任何 Bot 恢复手段。
- [ ] **通知点击深链对 `SessionKind.TASK` 仍强行打开 `Screen.Chat`**
  - `service/ChatService.kt:4510-4515`、`RouteActivity.kt:270, 299-310`
  - 不检查 `SessionKind.TASK` 就压入 `Screen.Chat(conversationId)`，打开裸聊天页且被顶栏误标为“临时”（`ChatPage.kt:926-938`）。
- [ ] **`navigateToChatPage` 无条件清空返回栈**
  - `utils/ChatUtil.kt:27-43`、`ui/context/NavContext.kt:28-31`
  - 使用 `clearAndNavigate`（`backStack.clear()`），从历史、搜索、收藏、消息分叉、抽屉、分享页跳转后按返回直接退出 App。

### 第三轮新增 P0：沙箱、审批绕过与状态损坏
- [ ] **默认 `AUTO_REVIEW` 模式完全绕过 `DecisionModelClient`、用户审批与 `NO_ALWAYS_ALLOW`（`code_mode` 内部工具及 `fetch`）**
  - `data/preferences/ToolApprovalPreferences.kt:31`、`data/ai/approval/AutoApprovalPolicy.kt:46-48, 103-106`、`data/ai/GenerationLoop.kt:1398-1405`、`data/ai/tools/CodeModeTool.kt:207, 408-413, 493-500, 565-572`、`data/ai/tools/InitialToolExposure.kt:14-52`
  - 普通聊天默认 `AUTO_REVIEW`，`AutoApprovalPolicy.review()` 对 `code_mode` 直接放行（不调 `DecisionModelClient`）；`GenerationLoop` 在 `AUTO_REVIEW`/`FULL_ACCESS` 下设 `allowCodeModeInnerTools = true`，导致 `CodeModeTool.kt:408` 短路跳过 `NO_ALWAYS_ALLOW`、内部授权和 `fetch()` 审批。模型在 `code_mode` 内调 `tools.mcp_add`、`tools.skill_install_from_url`、`tools.browser_eval_js`、`tools.browser_get_cookies`、`tools.share_file`、`tools.nfc_write_tag`、`tools.grant_directory_access`、`tools.send_sms`、`tools.mcp__*` 或 `fetch(POST)` 均零审查、零弹窗直接执行。
- [ ] **`FileManagerTool.deleteFileTool` 递归删除跟随软链接，可清空目标目录外数据**
  - `data/ai/tools/local/FileManagerTool.kt:524, 529-532`
  - `deleteRecursive(f)` 用 `f.isDirectory`（会跟随软链接）递归进入并删除软链接指向的目标目录（如 `/sdcard/DCIM` 或应用数据）。
- [ ] **宿主机侧 `RootfsPatcher` 跟随 PRoot 客户机种植的软链接，且固定 `.tmp` 文件名存在竞态**
  - `workspace/src/main/java/me/rerere/workspace/RootfsPatcher.kt:126-243`
  - PRoot 客户机以 `--root-id` 运行，可删掉 `etc/.rikkahub-patched` 并把 `etc/hosts`/`etc/hostname`/`etc/default/locale`/`etc/group`/`etc/.resolv.conf.tmp`/`tmp`/`var/tmp` 换成指向宿主机外部文件的软链接；下次 `patch()` 在宿主机侧执行 `appendText`/`writeText`/`setWritable`（且 `writeAtomically:128` 在 `Files.move` 之前写 `.${target.name}.tmp`）会直接穿透修改宿主机文件；并发 shell 调用无锁竞态，失败被吞（`:144`）仍写 `.rikkahub-patched`（`:40`）。
- [ ] **`browser_new_tab` 绕过 `allowCookies=false` 隔离并销毁现有标签页**
  - `data/ai/tools/local/BrowserDevTools.kt:125-129`、`browser/HeadlessBrowserSession.kt:189-206`
  - 不检查 `isToolAuthorized("browser_click")`/`allowBrowserInteract`，且调用 `session.start(callerConvId)` 未传 `allowCookies`（默认 `true`）；在匿名会话上调用会触发 `modeChanged = true`，清空已有标签页并静默开启 Cookie。
- [ ] **`ProotOnboardingSheet` 关闭能力包不撤回活跃任务权限**
  - `ui/pages/bot/ProotOnboardingSheet.kt:472-484`
  - 仅更新 `settings.enabledCapabilityPacks`，漏调 `taskSessionEngine.revokePackForAllActiveTasks(pack)`（对比 `SettingCapabilitiesPage.kt:396-399`），导致活跃任务（含一次性授权）继续保留已关闭能力包。
- [ ] **`WorkspaceFileEditorPage` 自动预览 `.html`/`.htm`/`.svg` 时默认执行不可信 JS**
  - `ui/pages/extensions/workspace/WorkspaceFileEditorPage.kt:79-80, 289-293, 314-333`、`ui/components/webview/WebView.kt:125, 162, 261`
  - `html`/`htm`/`svg` 默认开启 `showPreview = true`，`WorkspaceWebPreview` 未设 `javaScriptEnabled = false`（底层默认 `true`），打开工作区 HTML/SVG 即刻执行内嵌脚本。
- [ ] **`BotChatCards` 与 `TaskSessionDetailPage` 陈旧澄清兜底会破坏任务状态并伪造成功**
  - `ui/pages/bot/BotChatCards.kt:326-346`、`ui/pages/bot/TaskSessionDetailPage.kt:442-462`
  - 当 `escalationCoordinator.resolveAnswer(...)` 返回 `false`（过期/已终态）时，盲目将状态改为 `RUNNING` 并清空挂起项，忽略 `steerTask(...)` 返回值并无条件弹 `ToastType.Success`（对比 `onResolveCapability` 已正确拒绝陈旧卡片）。

---

## 三、P1：用户点名问题的完整根因

> （“主 Bot 未知子会话工具”和“主会话无通知工具 / direct 定时任务”已归入第二章 P0。）

- [ ] **“底层助手兼容配置（高级）”仍是完整多助手 CRUD 管理页，且因缺项暂无法移除**
  - 入口：`SettingBotProfilePage.kt:436-450`、`SettingsSearchIndex.kt:61-67`、`DoctorChecks.kt:795-823`（`DoctorScreen.kt:288`）；另外 `SettingPage.kt:224-226`、`SettingBotProfilePage.kt:387-389`、`ChatDrawer.kt:320-322` 的“记忆”入口也全部跳进这个 7 Tab 编辑器（`RouteActivity.kt:400-426`）。
  - 现有能力：`AssistantPage.kt:123-552` 保留新建、SillyTavern 角色卡导入（`AssistantImporter.kt`）、复制、删除、标签筛选和拖拽排序。
  - **生效 vs 被遮蔽清单**（决定哪些参数迁入 Bot 设置页后即可下线旧页）：
    - **仍生效但 Bot 设置页缺失（迁移目标）**：`temperature`、`topP`、`maxTokens`、`contextMessageLimit`、`streamOutput`、`fastPathRouterEnabled`、`customHeaders`、`customBodies`、`enableMemory`、`useGlobalMemory`、`enableRecentChatsReference`、`enableTimeReminder`/`timeReminderIntervalMinutes`、`messageTemplate`、`regexes`、`modeInjectionIds`/`lorebookIds`/`allowConversationPromptInjection`、`useGradientBackground`/`background`/`backgroundOpacity`、`enabledSkills`（仅子会话，无 Bot 级开关）、`mcpServers`（与 `PRIVACY_EXTERNAL` 双重门控，在旧页关闭会静默弄坏任务）。
    - **已遮蔽 / 忽略**：`name`/`tags`（主 Bot 用 `botName`）、`systemPrompt`/`allowConversationSystemPrompt`（被 `BotPrompts` 覆盖，但仍参与 `prefixConfigKey` 计算 `ChatService.kt:2630`）、`localTools`（主会话与任务会话均已接管，仅 legacy/cron/workflow/scratchpad 兜底仍在读）、主 Bot 的 `mcpServers`（`allowMcpTools=false`）与 `workspaceId`（`allowWorkspaceDirect=false`）。
- [ ] **Workspace 没有统一、可挂载、可清理的临时目录**
  - PRoot 侧：`workspace/src/main/java/me/rerere/workspace/WorkspaceManager.kt:59-91, 801-821` 创建了与 `files/` 平级的 `tmp/`，但 `ProotShellRunner.kt:138-231` 从未 bind-mount 它，且用 `env -i` 清空了容器内 `TMPDIR`（未设置 `TMPDIR`/`TEMP`/`TMP`/`XDG_CACHE_HOME`/`XDG_RUNTIME_DIR`）；`WorkspaceTerminalSession.kt:174-191` 同样问题。
  - 路径矛盾：`TaskTools.kt:769-789` 的 `clean_tmp` 删 `/workspace/.tmp`，`ensureWorkspace` 从未创建它；`cleanupAllTempDirs()` 只清 `workspaces/<root>/tmp`、`linux/tmp`、`linux/var/tmp`，不清 `/workspace/.tmp` 或 `/workspace/tmp`；`WorkspaceTools.kt:515-527` 与 `WorkspaceReminderTransformer.kt:144-166` 也未约定临时目录。
  - 宿主机侧：`AgentWorkspace.kt:29-58`（`filesDir/workspace/`）无 `tmp/` 也无启动清理；`RikkaHubApp.kt:500-563` 不清 `AgentWorkspace` 也不清 `filesDir/termux/usr/tmp`；`TaskSessionEngine.kt:1326-1337` 往 `AgentWorkspace/task-reports/` 写入无保留策略；`context.cacheDir` 下散落了 15+ 个 ad-hoc 子目录。
- [ ] **`+` →“压缩历史”与右上角“立即整理上下文”参数/交互/状态完全分裂**
  - **事实澄清**：两者底层调用的是**同一个旧版散文压缩管线**（`ChatVM.handleCompressContext` → `ChatService.compressConversation` → `generateAndStoreCompaction`），都**未**触发 `MicroCompact` 或 `ShadowCompactor` 的 5 段式结构化检查点。
  - 差异：`FilesPicker.kt:225-252, 304-315` 打开 `CompressContextDialog`（基于模型窗口计算目标 token、`keepRecentMessages = 32`、用 `settings.getCurrentChatModel()` 而非 `conversation.chatModelId`、等待 `Deferred<Result<Unit>>` 并支持取消和报错）；而 `ChatPage.kt:702-706` + `MainSessionInspectorSheet.kt:369-391` 硬编码 `("", 1200, 12)`，丢弃 `Deferred`，立即 toast 成功，再盲等 `delay(1_500L)` 刷新一次。
- [ ] **全局搜索记录仍是原多助手范式**
  - `ui/pages/search/SearchPage.kt:150-175, 235-241`、`SearchVM.kt:27-152` 仍默认 `CURRENT_ASSISTANT` / `ALL_ASSISTANTS`。
  - `data/db/fts/MessageFtsManager.kt:36-46, 106-168` 与 `ConversationRepository.kt:451-468` 未 join `task_sessions`，把 `SCRATCHPAD` 索引并泄露到全局搜索和 Web API（`ConversationRoutes.kt:132`）；使用 `LEFT JOIN` 而非 `INNER JOIN`；点击结果不区分 `SessionKind.TASK` 直接跳 `Screen.Chat` 且清返回栈。
  - 仅索引 `UIMessagePart.Text`（截断 `10_000` 字符），不搜索 `task_sessions.title/summary`、`task_artifacts`、`MemoryEntity` 笔记或工具输出。

---

## 四、P1：Bot 编排、能力包、任务引擎与记忆

- [ ] **并行的遗留子代理栈 `SubAgentEngine` 仍在线**：`data/ai/tools/LocalTools.kt:751-769`、`data/ai/tools/local/SubAgentEngine.kt:323, 469, 569-596`、`SubAgentRun.kt:169`；走 `HeadlessConversations.mark()`（全自动审批）、忽略 `CapabilityPack` 与 `request.tools`、状态仅存内存 `SubAgentRegistry`，并与 `TaskSessionEngine` 共用 `settings.subAgents`。
- [ ] **`AppConfigSession` 重定向断链且只编辑旧字段**：`data/ai/config/AppConfigSession.kt:61-85` 重定向到 `MAIN_BOT_CONVERSATION_ID`，但 `ChatService.kt:2706` 仅给 `SETUP_CONVERSATION_ID` 挂载配置工具；`AppConfigTools.kt` 与 `SubAgentProfileTools.kt:150-172` 不支持 `enabledCapabilityPacks`、`botName`、`botSoulPrompt`、`deepModelId`、`modelTier`、`presentationMode`。
- [ ] **`buildToolsForRerun` 绕过能力包与 `assistantId` 过滤**：`service/ChatService.kt:2053-2095` 重跑工具调用时直接读取 `assistant.localTools` 和无过滤的 `mcpManager.getAllAvailableTools()`。
- [ ] **旧 `Assistant` 字段仍暗中驱动 Bot 运行时**：`resolveModelId` 优先取 `DEFAULT_ASSISTANT_ID.chatModelId`（`BotModels.kt:559-563`）；并发上限读 `settings.getCurrentAssistant().maxConcurrentSubAgents`（`TaskSessionEngine.kt:607-609, 787-789`）；`McpControlTools.kt:146, 948` 与 `McpManager.kt:141-160` 在 `assistantId == null` 时回退 `getCurrentAssistant()`。
- [ ] **能力包目录与多处白名单漂移**：
  - `list_app_activities` 被 `PHONE_DAILY_EXACT_TOOLS` 漏列而静默丢弃（`BotModels.kt:358-360` vs `LocalTools.kt:688`）。
  - `run_js` 被 `isToolAllowedForPacks` 放行，但 `localToolOptionsFor` 从未加入 `LocalToolOption.JsSkills`（`BotModels.kt:438-499`）。
  - `CapabilityPackCatalog` 含幻影/旧名：`list_files`/`read_file` 等（实际是 `sdcard_*`）、不存在的 `read_screen`/`take_screenshot`（`BotModels.kt:364-405`；`AutoApprovalPolicy.kt:149, 154-155` 同病，另含 `get_telephony_info`）。
  - `ChatService.kt:2258-2274` 硬编码不存在的 `web_search`/`get_skill`/`load_skill`/`read_skill`（实际为 `search_web`/`use_skill`/`skill_get_content`）。
  - `InitialToolExposure.kt:29-34` 漏列 `task_wait`（导致 `isCodeModeTool("task_wait")` 误判为 `true`）。
- [ ] **任务会话重复注入残缺 `<task_brief>`**：`TaskSessionEngine.kt:1026-1031` 将完整简报放入首条用户消息，而 `ChatService.kt:2878-2883` 又在系统提示词注入了第二份仅含 `title` 且 `contextSlice = null` 的 `<task_brief>`。
- [ ] **`TaskSessionEngine` 状态机与并发缺陷**：
  - 模板默认值哨兵 bug（`TaskSessionEngine.kt:626-630, 650-654`）：显式传 `balanced` 或 `internal_report` 无法覆盖模板默认值。
  - `task_wait` 挂起与并发覆盖（`TaskSessionEngine.kt:382-386, 404-410, 485-486`）：遇到 `canParentAnswer == false`、能力申请或工具审批时不提前返回（且 `canParentAnswer == false` 不发通知）；同父会话并发 `task_wait` 会互相覆写 `stateFlow`。
  - 一次性能力授权在 `steerTask` 恢复或重启时被 `intersect settings.enabledCapabilityPacks` 洗掉（`TaskSessionEngine.kt:796-800, 953-960`）。
  - `dispatch`/`steerTask` 中途异常不回滚内存 Map/`ledgerIds`/`queued` 行；`cancelTask` 在 `job == null` 时漏清 `deliveryTargetsByTask` 等（`TaskSessionEngine.kt:698-743, 799-815, 860-865`）。
- [ ] **`TaskEscalationCoordinator` 持久化与清理缺陷**：
  - `deferreds` 仅存内存（`TaskEscalationCoordinator.kt:200, 249, 373`），进程重启后 DB 中仍处于 `AWAITING_USER`/`AWAITING_APPROVAL` 的任务永远无法解决，只能取消。
  - `clearToolApprovalWait`（`339, 348`）匹配 `active.kind == KIND_TOOL_APPROVAL`，可能误清更新的一条审批等待。
- [ ] **`TaskTools.taskReportTool` fail-open 与状态失真**：
  - `TaskTools.kt:956-960` 获取 `enabledCapabilityPacks` 异常时回退为全部包开启，而非 fail-closed `emptySet()`。
  - `TaskTools.kt:975-994` 产物被拒绝（`ok: false`）时仍以 `SUCCEEDED` 记录任务报告。
- [ ] **`BotLegacyMigrator` 迁移推断过窄**：`BotModels.kt:519-533`、`BotLegacyMigrator.kt:228-231, 254-257` 忽略 `hasMcp`，推断 `PHONE_DAILY` 时只看 5 个选项（漏掉剪贴板/应用启动/媒体/电池/WiFi/亮度/音量/分享/TTS/NFC/SystemIntents）。
- [ ] **`CoreMemorySystem` 记忆整理扫描范围过窄**：`data/bot/CoreMemorySystem.kt:584` 硬编码 `getRecentConversations(DEFAULT_ASSISTANT_ID, limit = 15)`，漏掉更早活跃会话及其他旧助手下的会话。

---

## 五、P1：定时任务、Workflow、Telegram、保活与服务

### 定时任务与 Workflow
- [ ] **`WorkflowDetailScreen` “Edit” 按钮跳到无工作流工具的随机会话**：`workflow/ui/WorkflowDetailScreen.kt:153-161` 跳 `Screen.Chat(Uuid.random())`，因非 `MAIN_BOT_CONVERSATION_ID` 而落入默认 `[TimeInfo]`，用户根本无法编辑工作流。
- [ ] **`WorkflowEngine.fireLocked` 异常与非用户取消导致记录卡死 `running`**：
  - `workflow/execution/WorkflowEngine.kt:293-325`：`beforeActions?.invoke()` 在 `try/catch/finally` 外执行，抛错会卡死 `agent_runs` 与 `task_sessions`。
  - 第 `302-319` 行：仅手动取消时更新为 `CANCELLED`，WorkManager/进程取消直接重抛，永远留着 `running`。
- [ ] **Workflow 每次触发（含跳过/禁用）都污染 `agent_runs` 与 `task_sessions`**：`WorkflowEngine.kt:192-252, 404-434, 538-567`；前置检查之前就插行，跳过映射成 `cancelled`，且不插 `ConversationEntity`，点进去打不开真实记录。
- [ ] **`WorkflowApprovalRenderer.actionArgsHint` 只对顶层敏感键脱敏**：`workflow/tools/WorkflowApprovalRenderer.kt:181-193`，嵌套对象（如 `headers.Authorization`）会明文出现在 App 审批卡片和 Telegram 审批消息中。
- [ ] **`workflow_runs` 无外键级联，`deleteCascading` 与 `recordFire` 无事务/无引擎锁**：`workflow/db/WorkflowEntity.kt:43-54`、`WorkflowRepository.kt:100-111, 128-163`，并发删除与写入会留孤儿行。
- [ ] **Cron 简报推不到 Telegram 且存在 10s 后无锁抢写风险**：`CronJobWorker.kt:1118-1157` 不走 `startMessageTurn`、不发 `generationCompletionEvents`、等待 10s 超时后直接改 `messageNodes`；`runDirectWithSummaries` 从不发简报；`runLlm`（`997-1001`）没传 `telegramChatId`，Telegram 转发条件（`TelegramBotService.kt:581-612`）永不成立。
- [ ] **`MANUAL` 模式无头 Cron 永久挂起且无 Telegram 审批转发**：`CronJobWorker.kt:973-1009` 无总超时等待审批，`service/` 下无模块将 `TaskEscalationCoordinator` 转发到 Telegram，挂起期间还占用并发槽；而 `TelegramBotService.kt:2061-2065` 仍提示“定时任务拥有完整工具权限且无需逐次审批”。

### Telegram、保活与系统服务
- [ ] **Telegram 上下文提示词引导主 Bot 调用不存在的工具**：`TelegramBotService.kt:1358-1391` 要求调 `telegram_send_message`、`post_notification`、语音先调 `whisper_status()`/`transcribe_audio_file()`、无视觉图片建议 `termux_run_command`，主会话均未挂载。
- [ ] **Telegram 给共享 `MAIN_BOT_CONVERSATION_ID` 打 `markBrowserHeadless` 导致交互审批失效**：`TelegramBotService.kt:924, 1184` + `ChatService.kt:3002-3009`；判断条件误用了 `isHeadless` 而非 `shouldAutoApprove`，使 `currentPermissionMode()` 返回 `null` 并与手机端并发回合竞态。
- [ ] **Telegram `SCRATCHPAD` 绕过 `CapabilityPack`**：`ChatService.kt:2243-2244, 2367-2441` 仅把 `SessionKind.TASK` 视为 `activeTaskSession`，`SCRATCHPAD` 落入 `else` 分支使用旧 `assistant.localTools` 并开放 Termux/Workspace/MCP 直连。
- [ ] **Telegram `/status`、`/model`、`/stop` 与会话初始化仍绑定旧模型 / `SubAgentRegistry`**：`TelegramCommandHandlers.kt:213-393`、`TelegramBotService.kt:1490-1492, 1633`；`/stop` 在主会话跳过 `stopGeneration`，且只取消旧 `SubAgentRegistry` 不取消 `TaskSession`；`ensureMainBotConversationAndSession` 未钉死 `DEFAULT_ASSISTANT_ID`。
- [ ] **保活 WakeLock 交接空窗**：`AgentKeepaliveService.kt:204-207` 在 `TelegramBotService.isRunning` 时释放常驻锁，但 `TelegramBotService.kt:391-399, 478` 仅在单次息屏 `getUpdates` 内持锁，退避重试间隙无保护。
- [ ] **`AgentOverlay` 未按并发会话引用计数**：`service/AgentOverlay.kt:34-60, 130-141`、`GenerationLoop.kt:1523-1532`；并发时先结束的回合会直接关掉仍在操作屏幕的悬浮窗。
- [ ] **`MediaPlaybackService` 后台调用 `startService()` 易崩溃且异步回调无代际校验**：`service/MediaPlaybackService.kt:125-160, 218-246`、`MediaPlayerTool.kt:96, 120, 148, 212`。
- [ ] **`ChatGenerationForegroundService` 通知无会话深链且持无超时 WakeLock**：`service/ChatGenerationForegroundService.kt:70-122`（`lock.acquire()` 无 timeout）。
- [ ] **`RikkaNotificationListenerService` 并发去重状态无锁 & 断连未清**：`service/RikkaNotificationListenerService.kt:68-86, 163-186`。
- [ ] **`ConversationSession.isInUse` 漏检 `activeJobs`/`submittingMessage`/`sendExecutionMutex`**：`service/ConversationSession.kt:124-130, 167-180`。

---

## 六、P1：Web API、备份恢复、数据库与启动回收

### Web API（`web/**`）
- [ ] **`Entry.kt` CORS 全放开 + JWT 通过 Query 传递 + 密码直接作密钥**：`web/src/main/java/me/rerere/rikkahub/web/Entry.kt:25-31`（`anyHost()`、`anyMethod()`）；`web/WebApiModule.kt:96-177`（`?access_token=`、HS256 直接用用户明文密码签名、30 天不可单独吊销、`/api/auth/token` 无速率限制）。
- [ ] **`WebServerManager.restart()` 静默把服务停死且无并发锁**：`web/WebServerManager.kt:62-175`；`stop()` 异步置空 `server`，紧接的 `start()` 立即看到非空直接返回 `"Server already running"`；`isPortAvailable` 存在 TOCTOU。
- [ ] **Web 会话路由普遍缺乏 `SessionKind` 隔离、存在性校验与 SSE 实时鉴权**：
  - `ConversationRoutes.kt:57-143`、`EventsRoutes.kt:57-82` 返回 `SCRATCHPAD` 与 `TASK` 会话。
  - `ConversationRoutes.kt:233-251`（`POST /{id}/move`）允许移动 `MAIN_BOT` 且忘清 `folderId`。
  - `ConversationRoutes.kt:202-230, 275-290, 355-391` 对任意 UUID 调用 `initializeConversation`/`getOrCreateSession`，凭空造出空会话；`POST /{id}/regenerate`（`340-352`）反而忘调 `initializeConversation` 导致重启后返回 404。
  - `ConversationRoutes.kt:425-427`、`EventsRoutes.kt:113-115` 的 `takeWhile` 仅在数据事件发射时重查权限，改密码后空闲 SSE 不会断开。

### 备份、导入与恢复（`data/sync/**`、`ui/pages/backup/**`）
- [ ] **`restoreFromCherryStudio` 异步未完成即弹不可取消重启框（`exitProcess(0)`）**：`ui/pages/backup/BackupVM.kt:184-200`、`tabs/ImportExportTab.kt:145-169`；可能在写入完成前杀死进程；Chatbox 导入后也误弹重启框。
- [ ] **导入临时 ZIP 未在 `finally` 中删除，且 `openInputStream` 返回 `null` 会静默留 0 字节文件**：`ui/pages/backup/tabs/ImportExportTab.kt:109-161`。
- [ ] **`restoreFromChatBox` 不感知 Bot 模式**：`ui/pages/backup/BackupVM.kt:122-163` 导入到可漂移的 `currentSettings.assistantId`，并可能静默打开 `allowConversationSystemPrompt = true`。
- [ ] **仅恢复 `DATABASE` 时不重基 `task_artifacts.uri_or_path`**：`BackupManager.kt:127-132`、`DatabaseBackup.kt:54-100`。
- [ ] **`settings.json` 被无条件备份/恢复，UI 无提示开关**：`BackupManager.kt:43-52, 94-103`、`ImportExportTab.kt:197-225`，只选恢复“文件”也会覆写全部 API Key、`enabledCapabilityPacks` 和云凭据。

### `AgentRun`、启动回收与数据库层
- [ ] **`agent_runs` 与 `task_sessions` 双套账本失步，启动回收无序且无心跳**：`data/agentrun/AgentRun.kt`、`AgentRunBootRecovery.kt:48-83`、`RikkaHubApp.kt:175-187, 254, 368-376`；两套恢复协程阈值不同（启动时刻 vs 30 分钟前），且没有心跳机制；`TaskSessionEngine.kt:686-690` 往 `parent_run_id` 写了会话 UUID 而非 `agent_runs.id`；`AgentRunBootRecovery` 通知无点击跳转且硬编码英文混中文原因。
- [ ] **启动时 `BotLegacyMigrator` 与 `startWorkflowRegistry`/`CronJobScheduler` 并发，且 `sweepOrphanHeadlessConversations` 调用 `clearAll()` 竞态**：`RikkaHubApp.kt:90-93, 132-210, 411-433`（异步 `HeadlessConversations.clearAll()` 会清掉刚启动任务的标记）。
- [ ] **`PendingRestore.apply` 在 Application 主线程 `runBlocking(Dispatchers.IO)`**：`RikkaHubApp.kt:63-73`（大备份有 ANR 风险）。
- [ ] **孤儿 `task_artifacts` / 文件 / `telegram_chats` / `favorites` 清理漏洞**：
  - `ChatDrawerVM.kt:242-250`（`deleteTaskSession`）当 `ConversationEntity` 不存在时跳过 `TaskArtifactRepository.deleteForTask`。
  - `task_artifacts`、`task_sessions`、`telegram_chats`、`favorites`、`workflow_runs` 均无 Room 外键级联；`ConversationRepository.deleteConversation`（`422-449`）不删 `telegram_chats` 与 `favorites`，且靠 `GlobalContext.getOrNull()` 静默删任务产物。
  - `ConversationDAO.kt:20-71, 103-104` 除一个专用方法外，其余列表/分页/搜索 SQL 均未排除 `scratchpad` / `task`。

---

## 七、P1：UI、设置、导航、上下文压缩、搜索与工作区

### UI / 设置 / 导航
- [ ] **主会话 `+` 菜单（`FilesPicker`）保留无效旧控件**：`ui/components/ai/FilesPicker.kt:153-287` 在主会话仍显示 MCP、Extensions（Skills/Lorebooks/Injections）、Workspace 目录选择（主会话已硬编码关闭）。
- [ ] **`DEFAULT_ASSISTANT_ID` 与 `settings.getCurrentAssistant()` 双源分裂**：`SettingBotProfilePage`、`ChatPage` 顶栏、`ProotOnboardingSheet`、`WorkspaceHubSheet` 钉死 `DEFAULT_ASSISTANT_ID`；而 `SettingPage:225`、`SettingModelPage:131,192`、`ChatDrawer:163,234,321`、`ChatPage:347,453,535`、`MainSessionInspectorSheet:557`、`SearchVM:75`、`HistoryVM:53`、`DoctorChecks:792` 仍读 `settings.assistantId`。
- [ ] **模型与推理档位双源分裂**：`SettingModelPage.kt:188-203` 写 `settings.chatModelId` + `assistant.chatModelId` + `settings.defaultChatReasoning`；而 `ChatVM.setChatModel`（`PreferencesStore.kt:910-923`）只写 `assistant.chatModelId`，`ChatPage.kt:540` 写 `settings.modelReasoningLevels[model.id]`。
- [ ] **`HistoryPage` / `FavoritePage` / `DoctorChecks` / `SettingSubAgentsPage` 未完成 Bot 化**：
  - `HistoryPage.kt:151-509`、`HistoryVM.kt:33-168` 保留“当前默认归属”，混杂主/任务/临时/headless/cron 会话，并允许无效置顶。
  - `FavoritePage.kt:105` 不区分 `SessionKind.TASK` 直接跳 `Screen.Chat`。
  - `DoctorChecks.kt:788-851` 审计旧默认助手与助手数量，跳转旧 `Screen.Assistant`。
  - `SettingSubAgentsPage.kt:130, 241, 597-639` 仍允许给任务模板绑定旧 `assistantId`。
- [ ] **主会话分叉丢失 `SessionKind` + 顶栏误标所有非主会话为“临时”**：`ChatService.kt:4836-4892` 仅在源会话已是 `SCRATCHPAD` 时打标；`ChatPage.kt:920-938`（及 `MainSessionInspectorSheet.kt:209,222`）把所有 `!isMainBot` 全标成“临时”。
- [ ] **统计页与日志页泄露 / 安全缺陷**：
  - `ui/pages/stats/StatsVM.kt:56-69` 统计口径混入了 `SCRATCHPAD` 和 `TASK` 的会话数、消息数和 token 数。
  - `data/ai/RequestLoggingInterceptor.kt:18-60`、`ui/pages/log/LogPage.kt:279-368` 记录并明文展示完整 URL 和未脱敏请求体（含 `core_memory`、提示词、工具输出和可能出现的密钥）。
- [ ] **`VoiceMode` 读取旧助手模型且 TTS 等待易引发回声循环**：`ui/pages/chat/VoiceMode.kt:71, 99-102`、`VoiceSessionController.kt:107-115`（未做 `SessionKind` 检查）。
- [ ] **`SettingInitialToolsPage` 展示 Bot 模式不可用/被屏蔽的工具**：`ui/pages/setting/SettingInitialToolsPage.kt:60-70` 不标明所属能力包，也未提示主会话完全忽略 `initialExposedTools`（`codemodeTools = emptyList()`）。
- [ ] **`DebugVM`/`DebugPage` 仍硬编码遗留状态**：`DebugVM.kt:97, 123`、`DebugPage.kt:131`（空 Tab）、`194-204`（将 `chatModelId` 重置为不存在的随机 UUID）。

### 上下文压缩
- [ ] **仅含 `pendingSummary` 的 shadow checkpoint 会污染压缩输入**：`data/ai/ContextCompactionView.kt:42-70` 在 `summary` 为空时保留 `compaction` 对象，`ChatService.kt:3847, 3940` 未检查 `hasActiveSummary`，把空 `[CompactedHistory ...]` 注入摘要器。
- [ ] **手动压缩与 `shadowCompactionJobs` 竞态且不清理 `MicroCompact` 内存水位**：`ChatService.kt:564-587, 3902-3963, 4207-4223` 未取消在飞 shadow 任务，也未调用 `clearMicroCompactState`。
- [ ] **context-limit 重试分支向主会话泄露内联压缩卡片**：`ChatService.kt:3230-3240` 漏写了 `!isMainBotSession` 判断（对比 `3049` 行）。

### 第三轮新增 P1：Workspace 底层与本地工具
- [ ] **`RootfsInstaller` tar 解析与恢复备份缺陷**：
  - `workspace/src/main/java/me/rerere/workspace/RootfsInstaller.kt:445-461`：`parsePax` 不拒绝 `length <= 0`（`"0 "` 或负值死循环）。
  - `:288-304`：`PAX` 缺少 `path`/`linkpath` 时仍覆盖之前的 `LONG_NAME`/`LONG_LINK`。
  - `:621-627, 483-491`：`octal` 接受负值绕过 `MAX_META_ENTRY_BYTES`，引起 `NegativeArraySizeException` 或流失步。
  - `:191-265, 267-371`：下载与解包均无总字节数/条目数上限（tar 炸弹/撑爆磁盘）。
  - `:59-157` vs `WorkspaceManager.kt:812`：回滚失败保留的 `rootfs-old-$nonce` 放在 `workspaces/<root>/tmp`，会被启动时的 `cleanupAllTempDirs()` 无条件清掉。
- [ ] **`WorkspaceFileSystem.tree` 跟随软链接逃逸且路径基准不一致**：`workspace/src/main/java/me/rerere/workspace/WorkspaceFileSystem.kt:89-125`（不同于 `list`/`glob`/`grep`，未过滤软链接；`relativePath(start)` 与其他方法基于 `root` 不一致）。
- [ ] **`WorkspaceBackgroundProcesses` 锁与进程树清理缺陷**：
  - `WorkspaceBackgroundProcesses.kt:78-100, 120-137`：`kill`/`killAll` 持有全局 `synchronized(entries)` 锁等待最多 5s×5 的进程终止；`start` 在同一锁内等 `join(1_000)`。
  - `ManagedWorkspaceProcess.kt:105-121`：`collectDescendantPids` 仅扫主线程 `/proc/$pid/task/$pid/children`，漏掉子线程 fork 的进程，且无环保护。
  - `WorkspaceManager.kt:594-619`、`WorkspaceRepository.kt:968-986`：`startBackground` 漏传 `shellCompatibilityMode`（`PROOT_NO_SECCOMP=1`），且在检查 `MAX_BG_PROCESSES` 之前就启动 PRoot 并执行 `patcher.patch`。
  - `WorkspaceManager.kt:343-346`：`rootfsTree` 忽略 `sdcardMode` 和 `extraBindMounts`。
  - `WorkspaceManager.kt:558-586`：`executeCommand` 未登记到 `foregroundProcesses`（直接调用者无法被 `killAllForeground` 停止；App 层工具已走 `startTrackedForegroundCommand`）。
- [ ] **大小检查后无流中上限（TOCTOU OOM）**：`WorkspaceFileSystem.kt:31-39`、`WorkspaceManager.kt:132-144`、`WorkspaceTools.kt:634-643`（`readRootfsBuffer` 甚至连事后检查都没有）。
- [ ] **`FileManagerTool.kt` 源码含原始 `0x00` NUL 字节**：`data/ai/tools/local/FileManagerTool.kt:137`（字节偏移 `5053`），导致文本工具将其判为二进制。
- [ ] **`PathSafetyGuard` 漏洞与文件工具竞态/无限制**：
  - `FileManagerTool.kt:121-124, 158-168`：只拦 `/data/data/`，漏拦 `/data/user/0/<other-pkg>`、`/data/user/<n>/` 和 `/data/user_de/`。
  - `FileManagerTool.kt:337, 908`：递归 `list`/`find` 跟随软链接无 visited/depth 上限（死循环 + 绕过 `PathSafetyGuard`）。
  - `FileManagerTool.kt:596-720`、`FileBatchTools.kt:138-200`：复制/移动缺少“目录移入自身”检查、跟随软链接、未在 `target` 上重跑 `PathSafetyGuard`。
  - `FileManagerTool.kt:439-491`、`FileManagerContentOps.kt:118-141`：`base64_content` 解码无大小上限；多个写/删/移/复/建目录工具漏调 `allFilesAccessGuard`。
- [ ] **`batchMoveTool` 破坏性覆盖丢失与忽略返回值**：
  - `data/ai/tools/local/FileBatchTools.kt:194-252`：`src == target` 且 `overwrite = true` 或 `copyRecursively` 抛错时，从不恢复 `.rkmv-old-<nanotime>` 备份。
  - `FileBatchTools.kt:199-215`、`FileManagerTool.kt:596-647`、`FileManagerContentOps.kt:336-345`：忽略 `copyRecursively`/`deleteRecursively` 布尔返回值却报告 `success: true`，复制出错残留半成品 `dst`。
- [ ] **`workspace_create_folder` 经 shell 调 `mkdir -p` 绕过路径守卫**：`data/ai/tools/WorkspaceTools.kt:473, 680-698`，不像 `writeTextInRootfs` 使用 FD 级 `O_NOFOLLOW`，软链接可穿透 `READ_ONLY` `/sdcard` 创建目录。
- [ ] **`/skills` 在 `WRITABLE_ROOT_PREFIXES` 中可免审写入**：`WorkspaceTools.kt:951`、`RepositoryModule.kt:74-79`、`SkillsTools.kt:53-76`，修改 `auto_load: true` 技能可静默持久化篡改后续每回合系统提示词。
- [ ] **多会话浏览器池泄漏与全局 Controller 串台**：
  - `BrowserDevTools.kt:118-133`：`browser_new_tab` 默认 `"app-direct"`（与 `resolveSession` 回退逻辑不一致），在主线程外查 `listTabs()` 竞态，`bindHeadless` 失败不调 `release(callerConvId)` 泄漏 WebView。
  - `BrowserTools.kt:1448-1483`、`BrowserDevTools.kt:343`：19 个交互工具（含 `browser_eval_js`、`browser_get_cookies`）忽略 `invocationContext` 访问全局 `BrowserControllerHandle`；`browserGetCookiesTool`（`:828`）读全局 `CookieManager`。
- [ ] **`ExternalStorageTools` 误判与泄漏**：`ExternalStorageTools.kt:53, 88-89, 152-177`；`grantedAuthorities.any { it.contains(uuid) }` 子串误判且 `uuid == null` 恒 `false`，漏回传 `content_uri`；丢弃 `request_label`；`startActivity` 无 `try/catch` 且 `withTimeoutOrNull` 无 `try/finally` 泄漏 `SafPickerResultBuffer`。

### 第三轮新增 P1：CodeMode、MCP 与工具搜索
- [ ] **MCP OAuth 发现 SSRF、缺 HTTPS/issuer/S256 校验、无上限读取与 POST 重定向泄密**：
  - `data/ai/mcp/McpOAuthDiscoveryClient.kt:34-95, 141, 165`、`McpOAuthCoordinator.kt:125-137`、`McpManager.kt:52-58`、`oauth/src/main/java/me/rerere/oauth/OAuthHttpClient.kt:97-189`
  - `probeResourceMetadataUrl()` 直接抓取不可信 `WWW-Authenticate` 中的 `resource_metadata` URL（无 scheme/origin/SSRF 守卫且跟随重定向）；`needsAuthorization()` 在任意非 stdio 错误下都会触发探测；未验证 `https://`、`resource`/`issuer` 一致性与 `"S256"`；`execute()` 调无上限 `body.string()`；DCR/换 token/刷新 token 的 POST 均跟随重定向（可能泄露 `client_secret`/`code`/`code_verifier`/`refresh_token`）。
- [ ] **OAuth 凭据在授权/令牌端点变更后仍被复用**：`McpOAuthCoordinator.kt:164-167, 217-227`（仅校验 `redirectUri` 与非空 `clientId`，更换授权服务器后仍把旧 `clientSecret` POST 给新端点）。
- [ ] **`McpConnectionKey` 遗漏 stdio 服务器的 `workspaceId`**：`McpSessionRegistry.kt:162, 289, 324, 627-657`，切换 workspace 后不触发重连，进程仍挂旧 rootfs。
- [ ] **`mcp_list_tools` 无条件忽略 `callerId`**：`McpControlTools.kt:912, 948` 直接读 `settings.getCurrentAssistant().mcpServers`（报告错误的 `enabled_for_assistant`）。
- [ ] **QuickJS `code_mode` 缺少中断处理器**：`CodeModeTool.kt:597-600, 764, 775-792`，`while (true) {}` 纯 JS 死循环超时后线程永不退出、`qjs.destroy()` 不执行（每次泄露最多 64 MiB 原生堆 + 1 个 CPU 核）。
- [ ] **`McpToolSchema.inlineSchema` 指数 `$ref` 展开 DoS**：`McpToolSchema.kt:50-75`，无记忆化、深度或节点预算。
- [ ] **`McpUrlGuard` 无头模式 SSRF 缺口**：`McpUrlGuard.kt:85-109`、`McpManager.kt:56-57`；漏拦 `169.254.169.254`、RFC 1918、`100.64/10`、`fc00::/7`、非十进制 IPv4（`0x7f000001`）、解析失败的 IPv6 zone-ID（fail-open），且仅在 `mcp_add`/`mcp_update` 校验而不拦连接期 302 重定向。
- [ ] **`code_mode` 内 `ToolSearchTool` 使用静态 `toolMap.keys`**：`CodeModeTool.kt:426-430, 528-558`，回合中途撤权仍泄露工具描述，中途新授动态工具不可发现。
- [ ] **`mcp_set_tool_approval` 与 `mcp_set_enabled` 缺少 `NO_ALWAYS_ALLOW`**：`ToolApprovalDefaults.kt:231-246`、`McpControlTools.kt:818-872, 977-1037`，一旦“始终允许”即可静默关闭任意 MCP 工具审批或重启已禁用服务。
- [ ] **`McpSessionRegistry` 无锁写 `session.config` 与陈旧重连拆掉健康连接**：`McpSessionRegistry.kt:255-265, 471-477, 509-526`；`forceResync` 另缺 `enable && name.isNotBlank()` 校验。
- [ ] **`ChatToolFactory` 丢失 server slug 且默认绕过 `ToolApprovalDefaults`**：`ChatToolFactory.kt:84, 87, 107`（用 `tool.needsApproval` 默认 `false` 而非 `requiresApproval(mcpToolName)`，无 `assistant.id` 过滤）。

### 第三轮新增 P1：`GenerationLoop`、Transformers 与本地 LLM 包装层
- [ ] **`GenerationLoop.maybeTruncateToolOutput` 未清洗 `toolCallId`**：`data/ai/GenerationLoop.kt:1832-1834` 直接拼接 `"${toolCallId}.txt"`（路径穿越/非法文件名崩溃、无 `IOException` 兜底、不清理 `tool_outputs/`）。
- [ ] **`GenerationLoop.generateInternal` 重试复用 `StreamChunkHandler`**：`GenerationLoop.kt:1707-1774`，处理器建在 `.retryWhen` 之外，仅重置 `receivedAnyChunk`，非语义 chunk 后重试会混入上次尝试的部分片段与 `Usage`。
- [ ] **`GenerationLoop` 硬编码 `effectiveMaxSteps = 0` 且终局无工具回合漏报步数与 token**：`GenerationLoop.kt:819, 1507-1519`（完全禁用每回合步数上限；`:1082` 提前 `break` 跳过 `reportStepProgress`）。
- [ ] **Transformers 破坏缓存、ReDoS 与泄密**：
  - `PromptInjectionTransformer.kt:158-165`：`BEFORE_SYSTEM_PROMPT` 改写 **stable** 系统提示块（单段时 `AFTER` 也改），破坏前缀缓存；`105-112` + `Assistant.kt:242-263` 忽略缓存逐次编译无超时正则；未对主 Bot/任务/记忆整理门控。
  - `RegexOutputTransformer.kt:10-38`：硬编码 `visual = false`，`visualOnly = true` 永不生效，非 visual 正则每 ~50ms 流式 tick 跑遍全部历史消息并落盘，无 ReDoS 超时。
  - `DocumentAsPromptTransformer.kt:21-49, 78-95`：无上限 `readText()` 且每步重解析 PDF/DOCX/EPUB；文件名/内容未转义存在 `<UploadFile>` XML 注入；无 `WORKSPACE` 包也输出 `/upload/${file.name}`；`add(0, ...)` 反转附件顺序。
  - `OcrTransformer.kt:53-170`：`ocr_cache.json` 键漏 `ocrModelId`/`ocrPrompt`；`Log.i` 明文打印用户图片全部 OCR 文本；`<image_file_ocr>` 未转义；吞 JVM `Error` 并写入不稳定报错串破坏缓存；仅处理 `file:` URL。
  - `TemplateTransformer.kt:25, 31`：无语法错误捕获（坏模板中断生成）；用系统默认时区破坏缓存；Pebble 无沙箱/循环限制。
  - `PlaceholderTransformer.kt:127-162`：替换所有 `Text`（破坏代码/JSON 字面量）；顺序 `.replace()` 触发二次展开；未钉死时每段重复触发电池 IPC；时区/locale 未钉死破坏缓存。
- [ ] **`local-llm/` 与 `llama-cpp/` 包装层高危与可靠性问题**：
  - `LiteRtRuntime.kt:1038-1040`：`stop()` 无锁调 `cancelProcess()`，与关闭/空闲回收/重载竞态。
  - `LiteRtRuntime.kt:395` + `LiteRtProvider.kt:90-129`：任意含 `"FAILED_PRECONDITION"` 的错误即被判损坏并**永久删除磁盘模型文件**（无路径限制）。
  - `LiteRtRuntime.kt:212-225, 544-646, 945`：GPU 失败回退 CPU 后，CPU 首 token 会清除 GPU 的崩溃标记。
  - `LiteRtRuntime.kt:336-342, 504-515`：`ConversationKey` 遗漏 `tools`，工具清单变化仍复用旧会话。
  - `LiteRtRuntime.kt:947-954, 1017-1022` & `LiteRtProvider.kt:502-507`：未传 `onThinking` 丢弃思考内容；取消后不等原生回调即改 `processed`；`listModels` 未过滤 `hiddenModels`。
  - `LiteRtProvider.kt:603-634, 785-788`：`renderTurnRawText` 未转义 `toolName` 且丢非文本内容；`toolDeclarationCharBudget` 在 `contextTokens <= 1750` 时为负值（如 1280 窗口直接丢光所有工具）。
  - `LiteRtRuntime.kt:1045` & `LlamaCppRuntime.kt:197` + `SettingLocalLlmViewModel.kt:631-658`：`closeIfLoaded()`/`unload()` 零调用，删模型仍驻留数 GB 原生权重。
  - `ModelInstall.kt:79-90, 184-233, 336`：文件名未防 `..`/编码分隔符；0 字节文件跳过魔数校验；断点续传未验 `ETag`/`If-Range`/`Content-Range`；取消时漏删 `.partial`。
  - `LlamaCppProvider.kt:129-132, 339-363`：`awaitClose` 未 join `worker`，下个请求撞 `"this model is busy"`；`worker` `finally` 无 `cause` 调用 `close()` 竞态吞异常。
  - `LlamaCppProvider.kt:290-293` + `ContextPlanner.kt:141-179`：算出的 `droppedToolNames` 从未从 `params.tools` 过滤，仍会溢出提示词。
  - `LlamaCppProvider.kt:55-66`：`ChannelWatermark` 重置时返回空或全量文本，造成残留或重复输出。
  - `LlamaCppRuntime.kt:142, 164, 180`：`MemoryGuard.decide` 在 `native.loadModel` **之后**才调用，未判 `model == 0L`/`ctx == 0L`（`LiteRt` 完全没调 `MemoryGuard`）。
  - `ChatRequestMapper.kt:41-60, 91-164`：`trimToBudget` 逐条裁切破坏 `tool_calls` ↔ `TOOL` 配对（O(N²)），并静默丢弃全部非文本 part。
  - `ChatDeltaTracker.kt:52, 65, 71`：未捕 `JSONException`，兜底 `"call_$i"` 可能与显式 ID 冲突。
  - `BotModels.kt:541-569`：`resolveModelId` 无任何本地模型窗口/工具兼容校验。

### 第三轮新增 P1：Bot UI、设置页、Extensions、触发器、同步与 DAO
- [ ] **Bot UI 页交互与状态缺陷**：
  - `BotChatCards.kt:384-404` & `TaskSessionDetailPage.kt:495-522`：`onResolveToolApproval` 忽略过期/无效状态仍无条件弹成功/拒绝 toast；`toolCallId` 为空时静默无响应。
  - `BotChatCards.kt:149-151, 422-424`：组合期间直接改 `showSheet = false`；跳 `Screen.SettingCapabilities` 不关弹窗。
  - `TaskSessionDetailPage.kt:183-184`：`activeEscalation` 不检查 `status.isTerminal`，终态任务仍显示陈旧审批卡片。
  - `WorkspaceHubSheet.kt:288-365`：长耗时安装跑在 `appScope` 却改本地 Compose 状态并捕获 Activity `context`/`toaster`，关窗/重建会泄漏并允许并发重入。
  - `ProotOnboardingSheet.kt:98, 130, 276-336`：安装跑在 `rememberCoroutineScope()` 旋转即中断，且未禁用下滑关闭；两处硬编码中文文案与 `startsWith("部分完成")`。
  - `WorkspaceHubSheet.kt:453-458`：仍暴露多工作区 `Screen.Workspaces`。
- [ ] **设置页功能/安全缺陷**：
  - `SettingMcpPage.kt:254-261, 630-636, 1405-1469`：JSON 导入不校 `isValidMcpName`、缺 `"type"` 时误默认 `streamable_http` 拒收标准 stdio 配置、外层未捕类型转换崩溃、重复/空名静默丢弃、单条错误阻断整批导入、`canSave` 不校 URL 非空/scheme、无导出 UI。
  - `SettingMcpPage.kt:349-375, 401, 901-995, 1046-1217`：滑动删除无确认；`WaitingForWorkspace` 无说明文字；Headers/env 编辑器每次按键 `remember` 重置/`.trim()`/覆盖空键或冲突键，显隐开关未按 key 绑定；stdio `workspaceId` 是纯文本 UUID（无选择器且未默认 Bot workspace）。
  - `SettingToolApprovalsPage.kt:73, 141-192` + `ToolApprovalPreferences.kt:107-130`：无三档权限选择器，仅保留旧 YOLO 开关；关闭 YOLO 会强制设为 `MANUAL`，把 `AUTO_REVIEW` 用户静默降级。
  - `SettingSubAgentsPage.kt:130-134, 161, 195-247, 314-319, 439-441, 518-524`：读写未钉死的 `settings.getCurrentAssistant().maxConcurrentSubAgents`；滑删无确认；重名校验漏 `.trim()`；分段器隐藏 `CUSTOM`。
  - `SettingCapabilitiesPage.kt:190, 436`：`hasReadyWorkspace` 用 `workspaces.any { READY }`（无关残留工作区误报就绪）；仍链向旧 `SettingTermux`（`SettingsSearchIndex.kt:62-67, 150-155` 亦索引 `Screen.Assistant`/`SettingTermux`）。
  - `SettingPreferencesNetworkPage.kt:123-172, 271-282, 307` & `SettingPreferencesGeneralPage.kt:297-299`：`testProxy()` 忽略代理账号密码（407）；非原子快照覆盖写；代理弹窗缺取消按钮。
  - `SettingTelegramPage.kt:84-89, 98, 126-130, 206-241`：静态读 `TelegramBotService.isRunning` 状态不刷新；token 为空时阻断 Stop；白名单 `.sorted()` 重排且 `KeyboardType.Number` 隐藏负号和逗号。
  - `SettingAccessibilityPage.kt:85-87, 149-229`：状态非响应式；主线程写截图 PNG 且永不清理/预览；多处 `startActivity` 无保护（`SettingNotificationsPage:147`、`SettingPermissionsPage:124`、`SettingReliabilityPage:228` 等）。
  - `SettingSearchDetailPage.kt:82-115`：按索引而非 `serviceId` 修改，重排并发易改错服务。
  - `SettingWebPage.kt:109-119, 211-233`：`startForegroundService` 无异常保护，绑定失败仍持久化启用；端口非法时不禁用启动按钮。
  - `SettingBrowserPage.kt:66, 169-172, 216-226` & `SettingBrowserViewModel.kt:52-79`：搜索引擎行无反应；`singleTaskTimeoutMs` 未渲染；`TimeoutInput` 仅失焦提交（`SettingTermuxPage`/`WorkspacePage` 同病）；清除浏览数据吞异常且总报成功。
  - `SettingModelPromptPage.kt:66`（标题提示词误复用推荐提示词变量文案）、`SettingRoutinesPage.kt:195-198, 268-271`（启停失败静默吞错）。
- [ ] **Extensions 页缺陷**：
  - `WorkspaceDetailPage.kt:1165-1177, 1205-1217`：非目录文件菜单渲染了**两次**“导出”；`:213-219, 374-383`：`LINUX` 区仍显示“导入文件”，自定义 URL 允 `http://`、无重建确认、不补齐工具链。
  - `WorkspaceDetailVM.kt:101-153, 404-424`：切换 `FILES`/`LINUX` 不取消 `toggleExpand` 写串缓存；`installRootfs` 绑 `viewModelScope` 返回即取消。
  - `WorkspacePage.kt:122-208`、`WorkspaceVM.kt:23-39`：删正在绑定的 Bot 工作区无警告；吞增改错误。
  - `WorkspaceFileEditorPage.kt:82-99, 211-242`：无脏标记与返回未保存确认。
  - `WorkspaceTerminalSessionManager.kt:102-165`：早退漏取消 `mountWatchers`；`creationJobs` 非线程安全 `mutableMapOf`。
  - `QuickMessagesVM.kt:19-42`：读写锁外快照易抹掉全部快捷短语（仍绑旧 `assistant.quickMessageIds`）。
  - `PromptPage.kt:176-1153`：快照覆写、删除无确认、数值无法退格清零且允负数、不校正则与重复关键词、允空名空内容。
  - `SkillsVM.kt:88-143, 196, 221-384`：GitHub 导入绕过代理设置；递归枚举无数量/深度/大小上限；ZIP/GitHub 全按 UTF-8 解码损坏二进制资产；忽略 `reinstallBundledSkill` 返回值；`SkillsPage.kt:179-219` 失败关窗丢输入。
  - `SkillDetailPage.kt:99-105, 156, 387-503`：主线程同步无保护读文件（二进制也给编辑按钮）；`derivedStateOf` 内改状态。
  - `ExtensionsPage.kt:59-83`：漏放 `SettingMcp`/`SettingSearch` 却放多工作区 `Screen.Workspaces`。
- [ ] **Workflow 剩余触发器、同步客户端与 DAO**：
  - `SolarTimes.kt:111-122`：UTC 日期进位被丢弃后再按本地日期转时区，夏令时切换日偏差 ±1 小时。
  - `BootTrigger.kt:40-67` + `CronBootReceiver.kt:52-62`：App 更新（`ACTION_MY_PACKAGE_REPLACED`）会误触发全部 `boot_completed` 工作流。
  - `BroadcastTriggers.kt:110-134, 201-211`：耳机插拔 sticky 广播注册即误触发且缺 extra 误判拔出；WiFi 连接中/断开中中间态反复误触发 `WifiDisconnected`。
  - `S3Config.kt:18-25` + `AwsSignatureV4.kt:41-55, 75, 118`：`host` 不剥路径前缀（如 `/minio` 破坏 SigV4）；`HTTPS://` 大写降级 `http://`；签名路径编码而请求 URL 未编码。
  - `S3Sync.kt:33-67` + `S3Client.kt:248-286, 357-385`：列对象忽略 `isTruncated`/`nextContinuationToken`（>1000 个备份丢历史）；XML 分片 `TEXT` 直接覆盖 `=` 截断字段；备份失败漏删临时 ZIP。
  - `WebDavClient.kt:38-50, 314-324, 360-370` + `WebDavSync.kt:33-49`：路径段未 URL 编码且未防 `..`/`%2e%2e%2f`；无条件 `drop(1)` 可能丢真实备份文件；XML 分片 `TEXT` 截断；备份失败漏删临时 ZIP。
  - `ReminderTab.kt:34-73`、`S3Tab.kt:128-203`、`WebDavTab.kt:127-185`：快速编辑/开关用旧快照覆盖并发更新（如抹掉刚写入的 `lastBackupTime`）。
  - `MessageNodeDAO.kt:69-91`（关联 `StatsVM`）：不仅未排除 `SCRATCHPAD`/`TASK`，还用 `json_each` 展开了全部历史分支而非 `select_index`，双倍统计重生成/编辑消息与 token。
  - `ScheduledJobRunEntity.kt:18-24` + `ScheduledJobRepository.kt:15-18`：缺外键级联且删除无事务，易留孤儿运行记录。

---

## 八、P2：遗留死代码、文档技能漂移、文案与边界加固

### 未注册/不可达的孤儿工具与默认技能
- [ ] **完全无调用方的遗留工具文件**：
  - `data/ai/tools/local/DownloadTool.kt`（无审批条目、未限制 URI scheme，0 调用）
  - `data/ai/tools/local/ArchiveTools.kt`（`zipFilesTool`/`unzipFileTool`，0 调用）
  - `data/ai/tools/local/SshTool.kt`、`SshHostsTool.kt`、`SshSftpTool.kt`（0 外部调用，但 Room 仍保留明文凭据表 `ssh_hosts` 与 `ImportedDatabaseReconciler.kt:105`）
  - `data/ai/tools/local/ToastTool.kt`（`toastTool`，残留引用在 `LocalTools.kt:214, 939`、`ToolDisplayNames.kt:153`）
- [ ] **7 个 `LocalToolOption` 在 Bot/Task 模式下完全不可达**：`CostGuards`、`ExternalAutomation`、`JsSkills`、`McpControl`、`Reliability`、`SkillImport`、`SubAgents`（仅出现在 `LocalTools.kt`、`AppConfigTools.kt`、`AssistantLocalToolPage.kt`，从未加入 `BotModels.kt`）。
- [ ] **内置默认技能引用了 Bot 模式不可挂载或已改名的工具**：
  - **7 个内置技能依赖 `run_js`（`JsSkills`）**：`calculate-hash`、`interactive-map`、`mood-tracker`、`qr-code`、`query-wikipedia`、`text-spinner`、`virtual-piano`。
  - `assets/default-skills/openclaw-converter/SKILL.md` 引用 `skill_install_from_text`/`skill_install_from_url`（`SkillImport`）、`subagent_dispatch` 与无前缀 `read_file`/`list_files`。
  - `assets/default-skills/code-agent/SKILL.md:28` 引用无前缀 `find_files`（实际为 `sdcard_find_files`）。
  - `assets/default-skills/agent-core/TOOLS.md:5-67` 仍描述旧单助手架构、已移除工具和 `subagent_dispatch`（主/任务/临时会话已剥离 `agent-core`，但仍存在于 assets）。

### 死 UI / 死代码 / 文档与提示词漂移
- [ ] **死页面/死组件**：`ImgGenPage.kt`（`Screen.ImageGen` 零跳转）、`DeveloperPage.kt:111-124`（空卡片列表）、`TranslatorPage.kt`（无应用内入口，仅外部 Intent 可达且不复用 `fastModelId`）、`ChatWorkspaceFilesSheet.kt`（零调用 + 未使用 `runBlocking` import）、7 个独立 `Assistant*Page` Composable、`AssistantPicker.kt`、`UseAssistant.kt`、`ChatVM.moveConversationToAssistant`、`ChatDrawerVM` 中遗留文件夹/滚动方法、`ChatToolFactory.createTools`（零调用且已漂移）。
- [ ] **提示词与 Schema 细部漂移**：
  - `WorkspaceReminderTransformer.kt:159-160` 残存两行孤立缩进列表项（`- workspace_create_folder` / `- workspace_read_folder`），`173-197` 仍指导用户去 `+` 按钮和 `Extensions > Workspace` 绑定多工作区。
  - 主会话未写入 `BotPrompts` 的实际工具：`web_fetch`/`web_extract`、`schedule_job`、`workflow_*`、`workspace_status`/`workspace_manage`、`task_list`/`task_cancel`。
  - `TaskTools.kt:498-524` `task_answer` schema 漏写 `escalation_id`，仍称 `"L1 Bot Notes"`；`task_dispatch` 枚举漏 `"custom"`，且含未文档化别名；`task_list`/`task_inspect` 仍暴露恒为 `0` 的 `max_trips`（而 `ImportedDatabaseReconciler.kt:115` DDL 默认 `15`）。
  - `TaskSessionDetailPage.kt:946` 存在空回调 `onClickCitation = {}`。
  - `BotPrompts.buildCategorizedMemoryPrompt`、`SystemPromptBuilder.memoryPrompt`、`ConversationEntity.nodes`（恒写 `"[]"`）、`resetConversationNodes`、`ConversationPrefixCache.invalidate/clear`（零调用）。
- [ ] **未使用 / 冗余 DAO 方法**：`SshHostDao.delete(host)`、`FavoriteDAO.deleteById`、`TaskArtifactDao.observeRecent`、`WorkflowDao.update`。
- [ ] **文案漂移**：`setting_legacy_assistant_title`、`setting_bot_profile_legacy_assistant_desc`、`setting_memory_knowledge_*`、`setting_bot_profile_unified_memory_title`、`history_filter_current_assistant`、`search_page_scope_*`、`share_handler_page_title`、`safe_mode_*`、`doctor_check_*`、`setting_sub_agents_bound_assistant_label`、`bot_scratchpad_badge`、`chat_bot_menu_context_*`、`setting_display_page_create_new_conversation_on_start_*`（死字符串）、`FavoritePage.kt:166` 复用 `assistant_page_remove`；多处硬编码英文/中文错误文案（如 `CronJobWorker.postFailureNotification`、`AgentRunBootRecovery`、`WorkflowEngine.kt:312`、`RikkaHubApp.kt:72`）。

### 其余边界、性能与可靠性问题
- [ ] **压缩与缓存**：`ShadowCompactor`/Tier 3/`scheduleShadowCompactionIfNeeded` 忽略真实 `usage` 与阈值配置且跳过任务会话；手动压缩 `rawTailStartIndex >= allMessages.size - keepRecentMessages` 时无意义重压或抛 `IllegalArgumentException`。
- [ ] **通知 ID 与点击**：`ChatService.kt:4384, 4405` 完成通知与审批通知共用 `notificationId = 1`；`CronJobWorker.postFailureNotification`（`1287-1303`）用 `hashCode()` 且无 `contentIntent`；`postWakeNotification` 共用单固定 ID；废弃常量 `CronJobWorker.kt:1393`（`rikkahub_cron_jobs`）。
- [ ] **定时任务与 Workflow UI/调度**：`ScheduledJobsViewModel.updateJobConfig` 在锁外改 DB/调度；`ScheduledJobDetailScreen` 不能编辑 `direct` 的 `actionsJson` 也无法跳到运行会话；`CronJobTool.kt:271` 写入被忽略的 `schedule_precision`；`CronJobWorker.runDirectWithSummaries` 不插入对应 `Conversation` 行；`WorkflowRepository.parseCache` 仅按 `(id, updatedAtMs)` 缓存；跨午夜每日限额计数偏差；`GeofenceTriggerFamily.sync` 失败也改状态；`NotificationTriggerFamily` 每次通知重编译正则；`WorkflowDetailScreen` 无 Run-now 防连点；`WorkflowsScreen` 空列表时隐藏 “How it works”。
- [ ] **Web / 同步 / 服务 / 聊天小工具**：
  - `FilesRoutes.kt:29, 113, 172, 214-233` 上传大小只按单文件限流（多份 20MB 可 OOM），响应未设 `nosniff`/`attachment`；`NsdServiceRegistrar.kt:43-52` `ip == null` 时泄漏 `multicastLock`。
  - `ChatboxImporter.kt:627` 拒收 `size == -1` 条目；`CherryStudioProviderImporter.kt:20-24` 无解压大小上限；`BackupVM.kt:191` 向 logcat 打印明文 `ProviderSetting`（含 API Key）；`WebDavSync.kt:49` 与 `S3Sync.kt:46` 失败时不删临时备份 ZIP。
  - `MessageQueue.kt:52-141` 无容量上限、`failReplyWaiters` 未同步、`pause()` 会把到达的 `TASK` 完成事件卡死在内存队列；`RikkaAccessibilityService.kt:215-255` 截图无超时且取消时未 `recycle()`；`MediaPlaybackService.kt:290-358` 完成/出错未释放播放器与音频焦点。
  - `Export.kt:143-380, 494-513` 先 toast 关窗再异步导出、UI 线程 Base64、吞异常、引用块漏换行、硬编码 `"rikka-ai.com"`；`TTSAutoPlay.kt` 无 `SessionKind` 检查；`ChatSizeChecker.kt:49` 用 `&&` 导致单维度超限永不报警。
- [ ] **任务引擎与记忆细节**：`TaskDispatchRequest` 的 `timeoutSeconds`/`maxTrips`/`runInBackground` 实际被忽略；`onStepProgress` 非串行写 DB；`TaskEscalationCoordinator` 替换竞争；`task_steer` 统一返回 `"unknown_task_id"`；`stageAndSanitizeArtifactsStrict` 在 `filesDir == null` 时跳过根路径限制；`CoreMemorySystem.memory_curation_manage_rag` 直接抛异常无回滚且 `sessionStats` 漏清；`MainSessionInspectorSheet` / `AssistantDetailVM` 修改删除记忆未传 `expectedOwnerId`；`McpUrlGuard.currentlyHeadless()` 全局判断污染前台调用；`TelegramBotHealthWorker.kt:25, 41-45` 文档称自取消但未调 `cancel`。
- [ ] **启动、数据库索引与文件管理**：`RikkaHubApp.kt:286-319` 同一旧 native 崩溃会反复触发 CPU 降级；`AgentRunStatus.fromName` 未知字符串静默回退 `running`；`ConversationEntity.folder_id`、`TelegramChatEntity.conversationId`、`GenMediaEntity.create_at` 缺索引；`FolderRepository.deleteFolder` 无事务；`FilesManager.syncFolder` 与 `trackManagedFile` 并发竞态；`ChatVM.deleteConversation` 与启动清理绕过 `ChatService.deleteHistoryConversation` 漏清缓存与压缩水位；`SettingPage.kt:356-360` 改配色模式重建自身路由。
- [ ] **其他**：`BotLegacyMigrator` 无条件开启 `WORKSPACE` 且留存不刷新的 `MAIN_BOT` 快照行；`ImportedDatabaseReconciler.kt:57` 注释仍写 `32.json`（实际常量已为 `33`）。

### 第三轮新增 P2（模块细项汇总）
- **`workspace/` 与本地工具**：`RootfsInstaller.kt`（`:53` 吞资源异常、`:175-189` 远程安装无 sha256、`:420-426` trim 文件名、`:670` 大小写敏感、`:696-699` 接受坏软链 `bin/sh`）；`ManagedWorkspaceProcess.kt:160-169`（stderr 按 Latin-1 解码破坏 UTF-8）；`ProotShellRunner.kt:216, 233-240`（`target == "/"` 前缀匹配与 cwd 归一化差异）；`WorkspaceSafeFiles.kt:385, 912-915`（`clearSecureDirectory` 跳过 stat 失败仍返回 `true`）；`workspace.cpp:219-221`（将 `EINVAL` 误映射 `-ENOSYS`）；`WorkspaceShellRunner.kt:112-120`（中断未清标记导致提前退出漏 join stderr）；`WorkspaceManager.kt:833`（多工作区 `root` 参数化遗留）；`WorkspaceTools.kt`（忽略 `overrides`、`/workspace2/foo` 被误裁为 `2/foo`、`timeout` 乘法溢出、`workspace_export_to_downloads` 漏入 `resolveWorkspaceToolTargetPaths`、批次一项失败中断整批）；`SkillsTools.kt`（无启用技能时隐藏 `skill_get_content`、XML 未转义、`autoLoad` 缺大小限制）；`BrowserTools.kt`（丢弃 `result_url`、`diff` 忽略 `max_chars`、未校 viewport 宽高、非法 dialog action 静默 `dismiss` 且报成功、`toolTimeoutMs - 1_000L` 可 `<= 0`）；`BrowserDevTools.kt:296-300`（截图取消卡死 `RUNNING`）；`TermuxTool.kt`（exit 127 误归类、解析参数错挑 flag 值、多参数被静默忽略）；`FileManagerTool.kt`（basename 通配不符文档、`include_hash` 无上限、吞异常）；`FileManagerContentOps.kt`（`deleted_count` 恒为 1、`truncated` 后继续遍历）；`ShareFileTool.kt`（忽略删除返回值、仅下次调用才清 256MiB 缓存、漏 `HeadlessConversations` 回退、`allFilesAccessGuard` 漏外置存储卷）。
- **CodeMode / MCP / Guard**：`CodeModeTool.kt`（`redactCodeModeTraceArgs` 漏嵌套对象/env、`onFetchRecorded` 存含 token 原 URL、无 `console.log` 单条上限与返回体积上限、静态分析器漏 `tools?.x`/别名且不带参数判断）；`CodeModeStandardLibrary.kt`（`fetchNative` 同步阻塞线程导致 `Promise.all` 串行且不可手动中止、64 次累计定时器上限永不扣减、`getSetCookie()` 合并损坏带逗号 Cookie、未知 `redirect` 静默按 `manual`）；`GuardedDns.kt:18-38`（漏拦 `0.0.0.0/8`、`198.18.0.0/15`、`240.0.0.0/4`）；`McpHeaderRedactor.kt`（漏 `api-key`/`x-goog-api-key`/`private-token` 等 9 种常见密钥头）；`McpApprovalRenderer.kt` 与 `McpConfig.kt`（未脱敏 URL/stdio 参数、默认 `toString()` 泄 `headers`/`env`）；`McpControlTools.kt`（`mcpUpdateTool` 丢 `oauth` 且重置缺省字段、`mcpDeleteTool` 两次非原子更新、`awaitTerminal` 对 `WaitingForWorkspace`/`NeedsAuthorization` 干等、`mcpTestTool` 漏 headless 守卫、`validateStdioFields`/`validateHeaders` 漏 `\u0000`/CTL 校验）；`McpSessionRegistry.kt`（连接/列工具无超时，`ToolRegistry.clear*` 零调用留脏计数）；`McpToolSchema.kt:78-89`（`#foo` 返回 `root`、缺 `%20` 解码）；`ToolRuntimeLimits.maxToolSteps`（DataStore 仍可写但运行时恒硬编码 `0`）；`McpOAuthCoordinator.kt`（取消误置状态、刷新失败返回过期配置、固定端口 `52134`）；`DecisionModelClient.kt:228-252`（脱敏正则漏 JSON `:` 格式密钥与 `Cookie:`/`X-API-Key:` 行）。
- **GenerationLoop / Transformers / 本地 LLM**：`GenerationLoop.kt`（未判 role 覆写 `finishedAt`、重复 `toolCallId` 直接 `check` 崩整回合、`LoopGuard` 每次重置且按原始字符串匹配、失败分支清掉 `executionStartedAt`、`isTaskWorker` 硬编码 `false`、`outputTransformers` 漏上下文参数、工具纯串行）；`AIRequestInterceptor.kt`（空透传拦截器仍注册在 DI）；`PromptInjectionTransformer.kt`（不保工具边界、映射角色）；`TimeReminderTransformer.kt`（默认时区/locale 破坏缓存、不跳过合成消息）；`ThinkTagTransformer.kt`（只匹配首段、有 `Reasoning` 即早退、留空 `Text("")`）；`Base64ImageToLocalFileTransformer.kt`（每次结束/取消扫全部历史）；`Transformer.kt`（重建 ctx 漏字段）；`LiteRtProvider.kt`/`LiteRtRuntime.kt`（每回合读元信息、硬编码 500/3000 预算、单条裁切拆工具对、视觉降级提示污染回复、未回收 Bitmap、PNG 无上限、丢原始视觉错误）；`ModelInstall.kt`（先删目标再 rename 失败全丢）；`LocalRuntimePreferences.kt` & `RikkaHubApp.kt`（JSON 失败静默置空、启动无条件清 `visionUnavailable`）；`LlamaCppProvider.kt`（`listModels` 不滤隐藏、丢 `usage`、`Finish()` 漏 `tool_calls`、每 token O(N²) 重解析、未透传 `temperature`/`topP`/`reasoningLevel`）；`ContextPlanner.kt`/`MemoryGuard.kt`（负预算、空串丢无参调用、舍入非上取整）。
- **Bot UI / 设置 / Extensions 死代码与细节**：孤儿/重复页 `SettingTTSPage.kt`、`SettingPreferencesThemePage.kt`、`SettingReliability/Permissions/Accessibility/NotificationsPage` 独立 wrapper；`SettingTermuxViewModel.kt` 多项未渲染配置与 `SettingTermuxPage` 不刷新/无防连点；`SettingFilesPage.kt` 硬编码仅 `UPLOAD` 芯片且非图片也画图片图标；`TaskSessionDetailPage.kt` 大段未用函数（`TimelineStepCard`/`TranscriptMessageBubble` 等）且两处 `onClickCitation = {}`；`WorkspaceDetailVM.kt` 残留终端旧状态；`SettingMcpPage.kt` 栈追踪未脱敏直接复制、`items` 缺 `key`、无单服重连；`SettingInitialToolsPage.kt:88` 排序漏 `shell`/`workspace`；`SettingTelegramPage` 与 `SettingRoutinesPage` 重复统一主线开关；`SettingPreferencesNotificationPage` 与 `SettingReliabilityPage` 重复电池白名单卡片；`SkillsVM` 主线程懒加载资产；`WorkspaceRepository.kt:757, 787` 异常早退可能漏关输入流。
- **Workflow 触发器 / 同步客户端 / 其余 DAO**：`SolarTimes.kt`（极昼误判、DST 偏移漂移）；`TriggerSpec.kt`/`ConditionSpec.kt`（未校时区/MAC/空白 SSID、`BatteryAbove(100)` 永假、SSID 大小写不一致、注释写 19 实为 20）；`AppForegroundTrigger.kt`（无工作流也常驻监听、缓存与过滤不一致）；`BatteryTrigger.kt`（sticky 初值竞态）；`BootTrigger.kt`（Worker 不等完成即 success、吞异常）；`BroadcastTriggers.kt`（无 `goAsync()`、废弃 API）；`GeofenceTrigger.kt`（失败仍记已注册、`removeAll` 未切 IO、热路径提前 finish）；`DataSourceModule.kt:395-408`（共享备份 HTTP 客户端允许 HTTPS→HTTP 重定向降级）；`S3Client.kt`/`WebDavClient.kt`（release 日志泄 URL/错误体、Basic Auth 未强制 https、存在死方法）；`ReminderTab`/`S3Tab`/`WebDavTab`（`onValueChange` 实时 `.trim()` 禁输空格、密码框缺禁联想、`runCatching` 吞取消、缺防连点与空态、`BackupVM.init` 未配置也发请求、`ReminderTab` 仅 5 档天数）；`ScheduledJobDao.kt`（`LIKE` 未转义 `%`/`_`）、`ScheduledJobRunDao.kt`（缺索引）、`ScheduledJobEntity.assistantId`（遗留无用列）、`MemoryDAO.kt`（无主校验默认 `null`）、死查询（`ScheduledJobDao.delete`、`ScheduledJobRunDao.observeRecent/getMostRecent`、`MemoryDAO.getAllMemoriesFlow`、`ConversationCompactionDAO.countAll`）。

---

## 九、已核对无问题与仍未覆盖的范围

### 已核对无问题
- Room schema v33 与 `33.json` 哈希 `cb02aade560fd2798b3aa912a4b3a4ee` 及 `task_sessions`/`task_artifacts`/`conversation_compaction` 列定义一致；`ImportedDatabaseReconciler.FORK_ONLY_DDL` 已包含全部 Bot 新增表。
- `GenerationLoop.kt:1642` 已停止往系统提示词注入旧 RAG 记忆（仅注入 `<core_memory>`）。
- `conversation_history` 召回工具已做 Scratchpad 隔离。
- `ScheduleWebhookNotifier`、`ScheduleWebhookWorker`、`CalendarReminderMirror`、`CatchupPlanner` 隔离/限流/重试实现完整。
- `ForegroundServiceReadiness`、`ForegroundWorkTracker`、`KeepaliveEligibilityChecker`、`AgentWidgetProvider` 未发现明显缺陷。
- PendingRestore 回滚逻辑正常；`web/routes/RouteUtils.kt`、`web/Exceptions.kt`、`AIIconRoutes.kt` 无高危问题；`POST /api/conversations/{id}/tool-approval` 正确走审批校验。
- 第三轮补充核对无问题：`ManualTrigger.kt`、`GeofenceTriggerReceiver.kt`（`exported="false"` + `goAsync()`）、`ConversationCompactionEntity` & `MessageNodeEntity` FK/索引、`MemoryTools.kt` owner 校验、`DecisionModelClient.kt` 核心 fail-closed/HTTPS/防重复键/脱敏、`OAuthHttpClient` PKCE/S256 与 `OAuthLoopbackCallbackServer`、`McpStatus.kt`、`McpControlValidation.kt`、`CodeModeStandardLibrary.kt` 原生桥清理与 DNS/重定向守卫、`ToolSearchTool.kt` 分类对齐、`HardlineCommandGuard`、`Workspace.kt`、`NativeSafeFiles.kt`、`WorkspaceSdcardMode.kt`、`WorkspaceSafeFiles.kt` 主干 `O_NOFOLLOW`、`AgentWorkspace.kt`、`SkillGetContentTool.kt`、`ShareFileTool.kt` workspace/termux 导出守卫、`LiteRtToolBridge`/`LiteRtModelFile`、`LlamaCppJni`、`backup_rules.xml`/`data_extraction_rules.xml` 拒绝默认策略（排除 `local-models/`、`datastore/` 等）、`PromptVM.kt`、`QuickMessagesPage.kt`、`SettingSystemHubPage.kt`、`SettingPreferencesPage.kt`。

### 仍未深入覆盖的范围（极少剩余，按需补查）
- 底层 C++ 原生实现：`llama-cpp/native/llama.cpp`（工作区既有改动，明确不碰）、`llama-cpp/src/main/cpp/llama_jni.cpp`、`workspace/src/main/cpp/termux_pty.cpp`。
- 个别守卫与纯 UI 辅助文件：`WorkspacePathGuard.kt`、`WorkspaceSdcardGuard.kt`、`SettingPage.kt`/`SettingModelPage.kt`/`SettingProvider*`/`SettingThemePage.kt`/`SettingAboutPage.kt`/`SettingDonatePage.kt`/`SettingsSearchPage.kt`/`SettingVM.kt`、`local-llm`/`llama-cpp` 测试集。
- `SettingsStore` 静态加密策略（是否需要加密存储 API Key/凭据，未在本审计范围断言）。

---

## 十、建议清理批次

1. **Batch 1 — 安全与数据止血（P0，最高优先）**
   - **审批与沙箱逃逸**：修复默认 `AUTO_REVIEW` 绕过 `code_mode` 内部工具/`fetch` 审批及 `NO_ALWAYS_ALLOW`；修复 `FileManagerTool.deleteFileTool` 软链接递归删除（及 `:137` NUL 字节）；修复 `RootfsPatcher` 宿主机软链接穿透与 `.tmp` 竞态；修复 `browser_new_tab` 绕过 `allowCookies=false`；禁止 `WorkspaceFileEditorPage` 默认对 HTML/SVG 启用 JS；为 `ProotOnboardingSheet` 补齐 `revokePackForAllActiveTasks`；封堵 `/skills` 免审写入与 `workspace_create_folder` shell 逃逸。
   - **Web / 备份 / 凭据安全**：封堵 `web/routes/FilesRoutes.kt` 任意文件读取 + `startsWith` 缺陷 + `CORS anyHost()` + `DELETE MAIN_BOT` + `SettingsRoutes` 劫持 `assistantId`；修 `BackupManager.kt`（纳入 `core_memory.preferences_pb`、`AgentWorkspace`、PRoot `files/`、`chat_drafts/`、`workflow_timecron_slot_checkpoints` 与 `settings.json` 可选性）、`BackupVM.kt:191` 日志泄露、S3/WebDAV 临时 ZIP 清理与 HTTPS 重定向降级；修复 `McpOAuthDiscoveryClient` SSRF 与 OAuth POST 重定向泄密、`McpUrlGuard`、`LiteRt` 误删模型文件。
   - **断链与单 Bot 不变量**：修 `AssistantDetailPage.kt:172-180` 传参恢复核心记忆 UI；修 `BotChatCards`/`TaskSessionDetailPage` 陈旧澄清误置 `RUNNING`；收口 `ShareHandlerPage`/`SafeModeActivity`；修 `RouteActivity`/`SearchPage`/`FavoritePage` 的 `SessionKind.TASK` 深链与 `navigateToChatPage` 返回栈。
2. **Batch 2 — 打通 Bot 主干契约与运行时可靠性（P0/P1）**
   - 重构 `schedule_job` 与 `workflow_create/update` 工具校验及 `CronJobWorker`/`WorkflowEngine` 统一走 `CapabilityPack` 与审批策略，补齐通知/投递能力。
   - 为主 Bot 建立权威能力包 + 工具清单 + 运行时就绪度自省源，一次性消除 `BotPrompts`/`CapabilityPackCatalog`/`ChatService`/`InitialToolExposure`/`AutoApprovalPolicy` 漂移，修复 `list_app_activities` 与 `run_js`。
   - 修复 Telegram 提示词、`markBrowserHeadless` 误伤主会话交互审批、`SCRATCHPAD` 绕过能力包、Cron 简报与 `MANUAL` 审批转发、`AgentKeepaliveService` WakeLock 交接。
   - 加固 `GenerationLoop`（清洗 `toolCallId`、重试重建 `StreamChunkHandler`、恢复/理清 `effectiveMaxSteps`、终局 `reportStepProgress`）、`CodeModeTool`（QuickJS 中断处理器、动态 `search_tools`）、`McpToolSchema`（`$ref` 防 DoS）、`McpSessionRegistry`（`workspaceId` 与锁）、`RootfsInstaller`（PAX/负值/上限/备份目录）。
3. **Batch 3 — 统一用户体验、转换器与基础架构（P1）**
   - 合并 `+` →“压缩历史”与 Inspector →“整理上下文”，修 `pendingSummary` 污染、`shadowCompactionJobs` 竞态、主会话压缩卡片泄露。
   - 按 Bot 会话类型重写 `SearchPage` / `MessageFtsManager`（隔离 `SCRATCHPAD`、join `task_sessions`、索引产物与记忆），同步清理 `HistoryPage` / `StatsVM` / `MessageNodeDAO`（只算 `select_index`） / `Web ConversationRoutes`。
   - 统一 PRoot `/workspace/.tmp`（或 bind-mount `tmp/` + 传入 `TMPDIR`/`TEMP`/`XDG_CACHE_HOME`）与宿主机 `AgentWorkspace/tmp/` 的创建、提示词约定与自动清理。
   - 修复 `TaskSessionEngine`/`TaskEscalationCoordinator`/`TaskTools`/`WorkflowEngine`/`AgentRunBootRecovery`、`SolarTimes`/`BootTrigger`/`BroadcastTriggers`、`S3Client`/`WebDavClient`、Transformers（保缓存、转义、ReDoS、限流）与 `LiteRt`/`LlamaCpp`/`ModelInstall` 缺陷。
4. **Batch 4 — 迁出旧参数并退场遗留资产（P1/P2）**
   - 将仍在生效的高级参数与 Bot 级技能/MCP/三档审批开关迁入 Bot 设置页；把所有 `settings.getCurrentAssistant()` 读取点钉死到 `DEFAULT_ASSISTANT_ID`；统一模型/推理档位写入源；完善 `SettingMcpPage`、`SettingTelegramPage`、`SettingAccessibilityPage`、`WorkspaceDetailPage` 等交互缺陷。
   - 下线或只读化多助手管理页、`SubAgentEngine`、`AppConfigSession` 旧入口、孤儿工具（`DownloadTool`/`ArchiveTools`/`Ssh*`/`ToastTool`）与死 UI/死设置页（`ImgGenPage`/`DeveloperPage`/`ChatWorkspaceFilesSheet`/`SettingTTSPage`/`SettingPreferencesThemePage` 等）。
   - 处理 7 个依赖 `run_js` 的内置技能与 `openclaw-converter`/`code-agent`/`agent-core` 文档漂移、补齐 DB 索引与 FK/级联删除、修正文案与通知 ID 冲突。
