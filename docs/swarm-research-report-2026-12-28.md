# RikkaHub Bot Swarm 研究最终交付报告

- **代码基线**：本仓库根目录（`rikkahub-bot`），分支 `feat/bot-architecture`，HEAD `bd2b407e9f44e74d14995caa69b3724e67bf4b44`（2026-12-28 20:42 +08），Room v35，versionName 2.6.1
- **分支与工作区状态**：本地分支相对跟踪引用 `origin/feat/bot-architecture`（`a871dbcae`）**领先 58 个提交，未 push**；`git status --short` 仅显示既有的 ` m llama-cpp/native/llama.cpp` 子模块改动，无其他未提交源码或未跟踪文件。
- **报告更新时间**：2026-12-28 20:56 +08（最终定稿轮；已纳入截至该时刻的全部代码提交、复核、视觉验收与测试记录；仓库内副本见 `docs/swarm-research-report-2026-12-28.md`）
- **持续运行目标**：至少到 2026-12-29 12:08 +08（24 小时；原始开始时间 2026-12-28 12:08:18 +08）
- **编写方式**：严格只读源码、git 对象、测试 XML、模拟器 JSON 与持久报告，汇总已有证据；未运行 Gradle/构建/测试/高 I/O 操作。仓库内副本中的仓库文件以相对路径表示，外部报告/证据使用 `/home/ddwsgood/swarm-research/` 持久路径；全文不含任何真实密钥。
- **最新变更与验证提示**：最新已集成提交为 `43a2eb53f`（proot 5.1.107.105）、`3b3a398ac`（RikkaUI 可见性/Grid span/NaN）、`8ef67953a`（SVG 作用域渐变/命中变换/旧富块后缀）、`6f0749f1f`（Task 重启取消与孤儿恢复协调）、`84ccbcbed`（可见性复核回归修正）、`bd2b407e9`（SVG 时钟缓存/后缀空白/模拟器同步），以及 `e4dbb3d03`、`499a3bb03`、`d510129f6`、`3ee2cd9e6`、`c665339b4` 等复核修正。
- **最终验证快照**：
  - **模拟器 Node verify**（`rikkaui-sim-verify.json`，20:42）：`ok=true`，sanity **17/17**，samples **89/89**，coverage **60/60 components + 74/74 syntax**。
  - **模拟器浏览器最终验收**（`rikkaui-visual-reacceptance.md`，20:52，HEAD `bd2b407e9`）：全 89 例 `runAll` **89/89 通过**，**0 空白屏、0 控制台/运行时错误、0 布局问题、0 重复渲染一致性失败**；刷新 **89 张 `393×852` 主截图 + 104 张变体/展开截图**；画廊 `/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/index.html` 同步更新；最终结论 **PASS（无回归、无阻塞项）**，剩余 **8 项 P2** 打磨。此前“基于 `b135657d7` 未重跑”的缺口已闭合。
  - **RikkaUI 定向测试**：落盘 XML（20:43，9 个测试类）可核对 **109 tests / 0 failure / 0 error**；主代理记录最新统一 `:app:testDebugUnitTest` 定向运行（VisibilityLayout/SvgCanvas/RichContentParser/ArtifactRefParser/Engine/ReviewRegression/NumberRange/Diagrams/Ordering + Task 取消回归等）**BUILD SUCCESSFUL**，具体以主代理最终运行结果为准。
  - **其它定向验证**（主代理记录）：审批 **123 项 app + 2 项 ai 通过 + androidTest 编译通过**；SubAgent/MCP/取消/Settings/Input/DiffView 等定向测试通过；外部自动化、流式、DB、凭证、Web 隔离等早前定向通过。
  - **视觉/专项复验**：Claude 演示页最终定点复验 **PASS**（`claude-demo-visual-reacceptance-final.md`，HEAD `c665339b4`，0 P0/P1/P2，剩 2 项 P3）；Ollama/Exa 实验完成（5/5 格式合规、4/5 Checker 通过；Flow -57.4%、Sequence -39.5%、Media -11.2% 且 Media 组出错；损坏修复 4/4 语法通过但仅 1/4 保留原意）。
  - **未验证**：真机/仪器测试、真实 Android Keystore/断电、真实 provider API、Web TS 测试（`pnpm test/typecheck/build` 未运行）；模拟器为固定像素 CSS/DOM 近似。

---

## 1. 执行摘要

本次 swarm 围绕本地 Android Agent 的可靠性、安全性、RikkaUI 原生渲染、流式体验与产品演进，完成了源码审计、多轮独立复核、修复实施、离线模拟器与视觉验收、Claude 流式展示专项、Ollama/Exa 小规模实验和产品特性调研。核心产出是一条可追溯的“发现→修复→复核→验收→剩余指南”闭环：

- **交付物**：问题与根因修复指南（26 项）、25 项产品特性建议、RikkaUI 离线模拟器（89 样例 + 89 张主截图画廊 + 104 张变体/展开截图）、最终 `bd2b407e9` 视觉验收 PASS + 首轮验收/复验、Claude 流式展示研究博文 + 离线 HTML 演示页 + 多轮验收/最终定点复验、Ollama/Exa 实验数据、多份独立复核报告、最终完整性审计报告，以及本最终报告（含仓库内副本）。
- **已修复的核心问题**：数据库损坏保留与 FTS 恢复状态机、凭据原子存储/恢复/轮换、Web 会话 Main Bot 归属与搜索隔离、RikkaUI 原生 `Flow/Tree/Sequence/Plot/Media` 组件与数值/排序/预算/状态机加固、**RikkaUI 可见性/show/grid span/NaN 样式、SVG 作用域渐变/命中变换、旧富块后缀跨三端修复**、离线模拟器 P0/P1 视觉缺陷、审批 fail-closed/模式矩阵、外部自动化与子代理真实结果/取消驱动及有界清理、MCP 绑定版本化迁移、Task 取消/重启恢复与 scratch shell 生命周期加固、Settings 显式加载/fail-closed/恢复/取消安全、聊天流式批处理/持久化节流/稳定块/解析缓存/自动跟随、上游 DiffView 超长行、逗号小数输入与失焦回写、键盘残留、proot 5.1.107.105 升级，以及 Claude 演示页最终跳过顺序/底栏/ETA/移动布局修订等。
- **最值得立即立项的 5 个特性（详见特性报告 P0）**：
  1. **P0-1 “需要你” Today / 审批收件箱**：把审批、澄清、失败、建议、最近完成收拢为一个注意力入口。
  2. **P0-2 审批持久化与跨重启恢复**：当前审批是内存 `CompletableDeferred`，进程重启后挂起任务易失败；需持久审批并在结果未知时不自动重跑。
  3. **P0-3 常驻规则引擎**：自然语言规则 → 结构化草稿 → 确定性评估，不覆盖 HARDLINE/`NO_ALWAYS_ALLOW`/能力包边界。
  4. **P0-4 外发草稿箱与敏感信息闸门**：内置外发先入草稿，正文/收件人语义分级，审批卡展示命中原因。
  5. **P0-5 屏幕自动化敏感应用/字段护栏**：银行/支付/密码管理器等默认保护，读取/点击/输入前检查前台应用与密码节点。
- **关键验证结论**：RikkaUI 落盘定向 XML（20:43，9 类）**109 tests / 0 failure / 0 error**（`RikkaUiVisibilityLayoutTest` 11、`RikkaUiSvgCanvasTest` 10、`RikkaUiEngineTest` 37、`RikkaUiReviewRegressionTest` 12、`RikkaUiNumberRangeTest` 10、`RikkaUiOrderingTest` 7、`RikkaUiDiagramsTest` 7、`RichContentParserTest` 10、`ArtifactRefParserTest` 5）；主代理记录最新统一 `:app:testDebugUnitTest` 定向运行（含 Task 取消回归等）**BUILD SUCCESSFUL**；审批 123 项 app + 2 项 ai 通过、`androidTest` 编译通过；SubAgent/MCP/取消/Settings/Input/DiffView 等定向通过。模拟器 Node `verify.mjs` `ok=true`（sanity 17/17、samples 89/89、组件 60/60、语法 74/74）；浏览器最终验收（HEAD `bd2b407e9`）`runAll` 89/89、0 空白/控制台/布局/一致性失败、89 张主截图 + 104 张变体、视觉 **PASS**（剩 8 项 P2）；Claude 演示页最终复验 **PASS**（0 P0/P1/P2，剩 2 项 P3，基于 `c665339b4`）；Ollama/Exa 实验完成。
- **主要限制**：未运行全量 JVM 测试、`androidTest` 仪器测试、真机 Compose/SQLite/实际 Android Keystore/断电与进程异常/PRoot 验证、Web TS 测试（`pnpm test/typecheck/build` 未运行）与真实 provider 网络调用；模拟器是固定像素 CSS/DOM 近似，不代表 Android 真机渲染；Claude 演示页是静态 HTML，不代表 Android 实际渲染器；Ollama 实验为单模型小样本。问题指南 26 项中 **R-03–R-07、R-12–R-13 已完整落地，R-02 主缺陷已修（clip/mask/pattern/use 仍为残留），R-14 proot 升级已合入（真机冒烟与 `/tmp` 粘滞位差异保留）**；其余 17 项完整指南条目与 R-02 残留仍待处理，详见第 4 节。

---

## 2. 运行与治理方式

- **组织方式**：仅使用 mirror 子代理；并发上限 ≤3；任务拆分为源码审计、单一方向修复、无上下文独立复核、视觉验收、专项研究、实验等细粒度工作单元。`state.md` 已记录至少 67 个派发/续跑任务，后续波次仍在增加，**累计代理轮次远超 50**。
- **质量闭环**：每个风险方向通常经过“修复代理 → 无上下文复核代理 → 主代理集中测试/集成 → 必要时二次修复”。持久复核报告包括 `review_streaming_round2.md`、`review_db_round3.md`、`review_rikkaui_components_fix.md`、`review_runtime_p2_p3.md`、`review_upstream_demo_final.md`、`review_rikkaui_visibility_svg_merge.md`，另有两轮 RikkaUI 视觉验收/复验、Claude 演示页两轮复验及最终定点复验、proot 移植说明。
- **研究方法**：以第一性原理拆解问题根因链与模块关系；结合本地源码/git 上游引用核对；技术查证优先 Context7 与网络搜索/官方来源；对无法静态确定的效果（RikkaUI 生成合规与成本、Claude 流式参数）分别做小规模真实实验或官方视频逐帧测量。
- **小规模实验**：Ollama Cloud `gemma4:31b` 共 15 次 chat 调用（3 冒烟 + 5 生成 + 3 旧方案对照 + 4 修复），Exa 2 次摘要级检索；密钥只从 `~/.env` 运行时读取，未写入产物/日志。
- **资源治理**：WSL 重建后 `/tmp` 被清空且为 tmpfs，新报告/状态/工作树/实验产物统一迁到 `/home/ddwsgood/swarm-research/`；**禁止在 `/tmp` 运行 Gradle**；所有构建与测试集中在主工作目录（本仓库根目录），由主代理统一执行；子代理禁止运行构建/编译/测试，只做源码编辑或只读审计；高 I/O 操作收敛。
- **Git 纪律**：按方向本地 commit 到 `feat/bot-architecture`，未推送远程；保留既有子模块脏状态；复核发现的问题均由后续提交合入 HEAD，未把未提交工作树内容计入 HEAD。
- **持续运行**：目标至少持续到 2026-12-29 12:08 +08；截至本报告更新时间（2026-12-28 20:56 +08）仍在运行，后续新增提交、测试结果与实验可由主代理追加。

---

## 3. 已实施修复与提交索引

> 状态标签：**[复验 PASS]** 有独立持久验收报告；**[复核/代码核对]** 有独立复核报告或代码核对确认；**[定向测试记录]** `state.md`/测试 XML 记录通过；**[提交/待复验]** 提交含测试但无持久运行结果；**[仪器未跑]** 相关 `androidTest`/真机验证未执行。

### 3.1 集中修复波与后续提交（按主题）

| 提交 | 主题/方向 | 根因与修复摘要 | 关键文件 | 验证状态 |
| --- | --- | --- | --- | --- |
| `a7a6bda8a` | RikkaUI 数值 | 数值区间/控制写入缺少统一 clamp，NaN/反向区间/越界 step 可能写入非法值 | `RikkaUiNumberRange.kt`、`RikkaUiRenderer.kt`、`RikkaUiChecker.kt` | [定向测试记录] 最新 XML `RikkaUiNumberRangeTest` 10/10 |
| `f2ded0055` | RikkaUI 排序 | 表格与表达式排序规则不一致、缺少全序稳定回退 | `RikkaUiOrdering.kt`、`RikkaUiDataBridge.kt`、`RikkaUiExpr.kt`、`RikkaUiChecker.kt` | [定向测试记录] 最新 XML `RikkaUiOrderingTest` 7/7 |
| `6b979c7d6` | RikkaUI Checker | Checker 数值检查未对齐运行时属性解析/默认值/Stepper | `RikkaUiChecker.kt`、`RikkaUiExpr.kt` | [定向测试记录] 最新 XML `RikkaUiEngineTest` 37/37 |
| `bd4f91ad8` | RikkaUI 新组件 | 新增原生 Flow/Tree/Sequence/Plot/Media 与图片搜索升级 | `RikkaUiDiagrams.kt`、`RikkaUiPlot.kt`、`RikkaUiMedia.kt`、`RikkaUiParser.kt`、`SearchTools.kt` | 后续 `91bc0ff88`/`186074df7` 加固；最新 XML `RikkaUiDiagramsTest` 7/7、`RikkaUiReviewRegressionTest` 12/12 |
| `91bc0ff88` | RikkaUI 组件加固 | Plot 数值稳定/预算、Flow/Sequence 性能、Media 状态机、Checker 结构校验 | `RikkaUiPlot.kt`、`RikkaUiExpr.kt`、`RikkaUiDiagrams.kt`、`RikkaUiMedia.kt`、`RikkaUiChecker.kt` | [复核发现残留] 由 `186074df7` 修复 |
| `186074df7` | RikkaUI 组件复审修复 | 修复 `plotPropsKey` 活依赖、共享 step 预算、Plot functions 纯度、Media 回调代际/状态机、EachNode.empty、clock/query 冲突 | `RikkaUiPlot.kt`、`RikkaUiExpr.kt`、`RikkaUiChecker.kt`、`RikkaUiMedia.kt`、`RikkaUiSurface.kt`、`RikkaRichBlocks.kt` | [复核/代码核对]；[定向测试记录] `RikkaUiReviewRegressionTest` 12/12（20:43） |
| `0ef2692ec` / `22b4933bd` / `b135657d7` | RikkaUI 离线模拟器 | 新增 89 例移动端模拟器；修 Checker/Expansion 运行时与样例期望；修视觉 P0/P1 与 P2 打磨 | `tools/rikkaui-simulator/*` | **[复验 PASS]** Node `verify` ok；浏览器最终验收（HEAD `bd2b407e9`）89/89、PASS |
| `3b3a398ac` | RikkaUI 可见性/Grid/NaN | 统一 `show`/`bind:show`/spread/模板/slot 可见性（布局/编号/点击/SVG/纯文本）；Grid span 规划/列宽/过滤隐藏 cell；NaN/Infinity 样式有限值保护；新增 `RikkaUiVisibilityLayoutTest` | `RikkaUiVisibility.kt`、`RikkaUiLayoutPlanner.kt`、`RikkaUiRenderer.kt`、`RikkaUiStyle.kt`、`RikkaUiSvgCanvas.kt`、`RikkaUiComponentsV2.kt`、`RikkaUiVisibilityLayoutTest.kt` | 复核见 `review_rikkaui_visibility_svg_merge.md`（F1–F4/F8 由 `84ccbcbed` 修）；[定向测试记录] XML `RikkaUiVisibilityLayoutTest` 11/11；最终浏览器验收 PASS（HEAD `bd2b407e9`） |
| `8ef67953a` | RikkaUI SVG/旧富块 | `{#if}/{#each}/{@const}` 作用域内 SVG `<defs>`/渐变收集、渐变/描边、SVG 命中逆变换（rotate/scale/translate）、旧富块后缀保留（Android/模拟器/Web）；Web 解析器抽离为 `rich-content-parser.ts` 并补测试 | `RikkaUiSvgCanvas.kt`、`RichContentParser.kt`、`tools/rikkaui-simulator/rikkaui-*.js`、`web-ui/app/components/message/parts/rich-content-parser.ts`、tests | 复核见 `review_rikkaui_visibility_svg_merge.md`；[定向测试记录] XML `RikkaUiSvgCanvasTest` 10/10、`RichContentParserTest` 10/10、`ArtifactRefParserTest` 5/5；最终浏览器验收 PASS |
| `84ccbcbed` | RikkaUI 可见性复核修正 | 修 Grid 单元多 layout root 丢弃（包 Column）、全隐藏 `<Tab>` 回退 `options` 与本地选中失效、`collectPlainText` `{@const}` 作用域、`extractRikkaDocTitle` 过滤隐藏标题、`hasVisibleNodes` 空容器误判；补测试 | `RikkaUiRenderer.kt`、`RikkaUiVisibility.kt`、`RikkaUiComponentsV2.kt`、`RikkaUiVisibilityLayoutTest.kt` | [定向测试记录] XML `RikkaUiVisibilityLayoutTest` 11/11；[复核/代码核对] 覆盖 F1/F2/F3/F8；最终浏览器验收 PASS |
| `bd2b407e9` | RikkaUI SVG 缓存/模拟器修正 | SVG `defs`/命中区/动画快照 remember key 纳入 `clockRevision`；旧富块后缀去 `trim()` 保留 Markdown 缩进/硬换行；模拟器 SVG 可见性 walk/draw/stop 过滤与模板/slot `showAttrs`；补 verify/parser 测试 | `RikkaUiSurface.kt`、`RikkaUiSvgCanvas.kt`、`RichContentParser.kt`、`tools/rikkaui-simulator/*`、`web-ui/.../rich-content-parser.ts`、tests | [复核/代码核对] 覆盖 F4/F6/F5（模拟器 SVG 部分）；Node `verify` 17/17（20:42）；最终浏览器验收 89/89 PASS（20:52）；[定向测试记录] XML 通过 |
| `6a38be949` / `2599c72f2` / `6f22d1c7c` / `76616413f` | 凭据存储 | Codex/Gemini/Grok token 写入非原子、恢复/隔离/轮换不安全、备份候选 promotion 改写 mtime | `data/credential/*`、`EncryptedCredentialStoreTest.kt` | [主代理定向测试记录]；多轮复核；未跑真机 Keystore |
| `1966a3d25` | Web 会话安全 | Web 会话接口缺 Main Bot 归属与私有会话隔离，搜索可跨范围 | `WebConversationAccess.kt`、`ConversationRoutes.kt`、`ConversationDAO.kt`、`ConversationRepository.kt` | [提交/含测试]；相邻 FilesRoutes 缺口见 R-10 |
| `4fb915808` / `554f68065` / `306442368` / `7a0787bc3` / `54fb14ed5` | 数据库/FTS 恢复 | 损坏库不删库、FTS-only 只重建索引、状态机幂等/续跑/marker 提交失败/epoch 吞异常/手动重建 integrity 门控/坏会话索引 | `SQLiteConfiguration.kt`、`MessageFtsManager.kt`、`SearchIndexMaintenance.kt`、`DatabaseBackup.kt`、`BackupManager.kt`、`DoctorChecks.kt`、`SearchVM.kt` | [复核/代码核对] `review_db_round3.md` 三项已修；[主代理定向测试记录]；**仪器测试未跑** |
| `199494b4a` / `8e88e5e76` / `554695579` / `2e62edc3c` / `d7604847c` | AI 流式/翻译/重试 | 主/辅助 LLM 调用统一流式；SSE 错误体保留；Qwen-MT/累积去重；翻译累积器与 retry 预算；Retry-After 重复计数；测试期望笔误 | `GenerationLoop.kt`、`TranslationHandler.kt`、`ErrorParser.kt`、provider/stream decoder、相关测试 | [复核/代码核对] 复核主问题已修；[定向测试记录] `:ai`/`:app` 与 `TranslationHandlerTest` PASS |
| `90b41ebcf` / `bac10abe6` | 媒体/搜索安全 | MediaQuery 中英文分段、缩略图分页、DuckDuckGo 阻塞 Jsoup、图片直存重定向 SSRF/假成功、全局 Coil 绕过与 DNS rebinding | `MediaQueryResolver.kt`、`MediaCandidate.kt`、`SearchTools.kt`、`GuardedImageNetwork.kt`、`GuardedDns.kt`、`DuckDuckGoSearchService.kt`、`SearchEgressGuard.kt`、`ImageFileFormat.kt` | [定向测试记录] `:search`/`:app` 定向测试 PASS；无独立持久复核 |
| `93dfb19a5` / `6f813807c` | 审批/安全策略 | 未统一 fail-closed；AUTO_REVIEW 丢弃内置工具；MANUAL 遗漏 server tools/allowlist；Code Mode 审批边界 | `BuiltInToolSupport.kt`、`GenerationLoop.kt`、`ToolApprovalDecision.kt`、`AutoApprovalPolicy.kt`、`ChatToolFactory.kt`、`CodeModeTool.kt`、`ConversationTools.kt`、`TaskTools.kt` | [主代理定向测试记录] 审批 **123 项 app + 2 项 ai 通过**；`androidTest` 编译通过；`BuiltInToolSupportTest` XML 2/2 |
| `8b14cc575` | 外部自动化 | 只依据发送结果忽略真实执行结果；超时后未停止生成 | `ExternalAutomationDispatcher.kt`、`ExternalAutomationRun.kt`、`ChatService.kt` | [主代理定向测试记录] 外部自动化早前定向通过；新增 `ExternalAutomationRunTest` |
| `ae2384c7c` / `e4dbb3d03` | 子代理生命周期 | 子代理运行未以真实发送结果驱动；取消后仍生成/错误终态；复核 S1：清理 join 无超时会使超时/取消永久挂起、detach 时过早释放 headless | `SubAgentEngine.kt`、`SubAgentRunLifecycle.kt`、`SubAgentRegistry.kt`、`SubAgentRun.kt`、`SubAgentTools.kt`、`SubAgentRunLifecycleTest.kt` | [主代理定向测试记录] SubAgent 定向测试通过；`review_runtime_p2_p3.md` S1 代码已修（后续提交无独立持久复核报告）；S2/S3 低风险残留待补 |
| `8cf5517b8` | Bot 迁移 | 固定 Main Bot 助手缺版本化迁移，旧 MCP 绑定丢失且迁移不可重复 | `BotLegacyMigrator.kt`、`BotModels.kt`、`PreferencesStore.kt`、相关测试 | [复核/代码核对] PASS；[主代理定向测试记录] MCP/迁移测试通过 |
| `e2b12ab3a` / `24ffb306c` | 聊天/数据一致性 | 旧 aux/Web 快照覆盖实时会话状态；写入缺版本/守卫；测试编译修复 | `ConversationWriteGuard.kt`、`ConversationRepository.kt`、`ConversationDAO.kt`、`MessageNodeDAO.kt`、`ChatService.kt`、`ChatVM.kt`、`ConversationRoutes.kt` | [提交/含测试] 新增 `AuxTaskRaceWiringTest`、`ConversationWriteGuardTest`；未单独记录运行结果 |
| `db34dbab1` / `49378e345` / `37d4e42fa` / `7432bf001` | 聊天流式显示 | 逐 delta 刷新重组/落库过频；流式展示不稳定；缺自动跟随/解析缓存；ThinkTag 起始前缀回归 | `StreamChunkBatch.kt`、`StreamChunkHandler.kt`、`StreamUpdates.kt`、`StreamingPersistScheduler.kt`、`ChatAutoFollow.kt`、`Markdown.kt`、`RikkaRichBlocks.kt`、`ChatMessage.kt`、`ChatList.kt`、`ThinkTagTransformer.kt` | [主代理定向测试记录]（流式定向测试已知通过）；演示页 [复验 PASS]；新增隔离测试未单独记录 |
| `07a47b438` | UI DiffView | diff 含超长行导致布局/绘制崩溃 | `DiffView.kt`、`DiffViewTest.kt` | [复核/代码核对] PASS（`review_upstream_demo_final.md`）；[主代理定向测试记录] `DiffView` 通过（历史 XML 7/7，现已被后续运行覆盖） |
| `6e5ef665a` / `fc2f81b66` / `3ee2cd9e6` | 数值输入 | 逗号小数点语言下数值解析/设置、草稿回显/不完整输入；复核发现共享输入失焦假设调用方接受导致拒绝/钳制时文本与真实值不一致 → `3ee2cd9e6` 改为先同步外部值、仅提交候选值、拒绝时保持真实值、钳制/异步回显经 `syncExternal` 对账，并统一 ProviderConfigure/SettingBotAdvancedPage/DraftFields 调用方 | `Input.kt`、`DraftFields.kt`、`ProviderConfigure.kt`、`SettingBotAdvancedPage.kt`、`DecimalInputParsingTest.kt` 等 | [复核/代码核对] 复核 2.3 已由 `3ee2cd9e6` 修复；[主代理定向测试记录] Input/Decimal 相关定向测试通过（历史 XML `DecimalInputParsingTest` 8/8、`DraftFieldsTest` 7/7 已被覆盖） |
| `b505ca674` | UI 键盘 | 切换界面时键盘残留 | `RouteActivity.kt`、`NavContext.kt`、`ChatPage.kt` | [复核/代码核对] 核心路径 PASS；残余 `popUpTo`/`clearAndNavigate`/`onNewIntent` 与抽屉动画期 BackHandler 已在报告中列为低风险待补 |
| `719b3ac34` / `499a3bb03` / `6f0749f1f` | 任务取消/重启恢复 | `719b3ac34`：stop generation 先于 scratch 清理、per-task 生命周期锁、owner token；`499a3bb03`：复核 T1/T2→超时后 detached 延迟清理、scratch shell 关闭租约/门控、无 live job 也停生成；`6f0749f1f`：重启孤儿恢复关闭 AWAITING 行时同步清理会话持久 Pending tool/审批残留 | `TaskScratchShell.kt`、`TaskSessionEngine.kt`、`ChatService.kt`、`ConversationSession.kt`、`DeferredJobCloser.kt`、`TaskEscalationCoordinator.kt`、`TaskCoreWave14RegressionTest.kt`、`ScratchShellCloseGateTest.kt`、`DeferredJobCloserTest.kt` | [主代理定向测试记录] Task 取消/重启恢复定向测试通过（含统一 `:app:testDebugUnitTest` 中的 Task 取消回归）；`review_runtime_p2_p3.md` T1/T2 代码已修（后续提交无独立持久复核报告）；残余 T3 低风险项纳入后续 |
| `5eccd883e` / `d510129f6` | 设置加载状态 | `5eccd883e`：显式 Loading/Loaded/Retrying/Failed，失败不合成 dummy，服务/路由 fail-closed；`d510129f6`：复核 Set1/Set2/Set3→恢复后重启/同步 `settingsFlow`、`awaitLoadedSettingsResult`、UI 失败屏与 BackupVM/ExtensionSelector/SkillTestRunner 防崩溃、Corruption 恢复入口与 NonCancellable 文件替换、取消安全 helper | `PreferencesStore.kt`、`RikkaHubApp.kt`、`RouteActivity.kt`、`BackupVM.kt`、`ExtensionSelector.kt`、`SkillTestRunner.kt`、`SettingsLoadFailureScreen.kt`、`CoroutineUtils.kt`、`SettingsLoadStateTest.kt`、`CoroutineUtilsCancellationTest.kt` 等 | [主代理定向测试记录] Settings 定向测试通过；`review_runtime_p2_p3.md` Set1–Set3 代码已修（后续提交无独立持久复核报告）；残余 Set4 低风险项纳入后续 |
| `43a2eb53f` | Workspace PRoot | 升级 proot 至 5.1.107.105（arm64/x86_64 exec+loader 四个上游 blob）；修复跨实例 uid_map/socket、共享存储 link2symlink 回滚与信号退出码 128+N；适配共享存储提示词与注释；保留 fork `/tmp` 绑定与 RootfsPatcher 软链接防护，不重放宿主 chmod 1777 | `workspace/src/main/jniLibs/*/libproot_{exec,loader}.so`、`WorkspaceReminderTransformer.kt`、`ProotShellRunner.kt`、`RootfsPatcher.kt` | [复核/代码核对] blob/hash/版本串一致（`proot-upgrade-port.md` 记录 worktree 源提交 `28f61bcbc`，集成到分支的等价提交为 `43a2eb53f`）；**未构建/真机验证**；见第 4 节 R-14 残余 |
| `1a74f6025` / `790830090` / `5802650aa` / `cd8a273d0` / `c665339b4` | Claude 演示页 | 逐词浮现/代码整行/表格逐格、速度五档、长文懒挂载背压；修移动端/队列空壳/官方依据；修 `peakQueue` 污染与移动布局；复核发现跳结尾顺序回归与底栏文案/复选框不同步 → `c665339b4` 先 FIFO 落定旧队列再直写跳过事件、统一短文案/`btnBottom` 同步复选框 | `docs/claude-streaming-preview.html` | **[复验 PASS]** `claude-demo-visual-reacceptance-final.md`（HEAD `c665339b4`，0 P0/P1/P2，剩 2 项 P3） |
| `cd8a273d0` | Claude 演示页打磨 | 跳到结尾污染 `peakQueue`、收尾 ETA、移动端布局 | `docs/claude-streaming-preview.html` | 已由 `c665339b4` 修正顺序/底栏/复选框并经最终复验 PASS |

### 3.2 12-22 及此前基线（概要）

`a99cea17f`（设置流收集器存活/hook 竞态）、`8c437a024`（唯一 pending 审批分支隔离）、`8788876c2`（本地模型 resume 完整性）、`2df5da31f`/`331d2e1be`（仪器 fixture 与取消/resume/审批覆盖）、`91a196d4d`/`308219a9c`（2.5.22 架构/安全/CI，安全模式页能力删减见 R-11）、`8b43b0b66`/`47ec31e3a`（评审修复与 UI 检查）、`a871dbcae`/`8ab8a586e`/`a07e9c5c8`（2.5.24–2.6.1 RikkaUI/provider accounts/LaTeX/Task shells）。基线仪器测试未运行；`docs/test-quality-audit.md` 指出部分既有测试存在“实现失效仍通过”的风险。

### 3.3 验证状态分层

- **已独立复核/验收**：RikkaUI 模拟器最终视觉验收 PASS（`rikkaui-visual-reacceptance.md`，HEAD `bd2b407e9`，89/89、0 回归、剩 8 项 P2）；Claude 演示页最终定点复验 PASS（`c665339b4`，`claude-demo-visual-reacceptance-final.md`）；流式 `review_streaming_round2.md` 主问题已由 `2e62edc3c` 修复；DB `review_db_round3.md` 三项已由 `7a0787bc3` 修复；RikkaUI 组件 `review_rikkaui_components_fix.md` 主要项已由 `186074df7` 修复；运行时/设置/子代理/取消复核 `review_runtime_p2_p3.md` 的 S1/T1/T2/Set1–Set3 已由 `e4dbb3d03`/`499a3bb03`/`d510129f6`/`6f0749f1f` 代码修复（**尚无后续独立持久复核报告**，主代理定向测试通过）、MCP 迁移 PASS；上游移植与演示复核 `review_upstream_demo_final.md` 发现的演示顺序回归与共享数值输入失焦问题已由 `c665339b4`/`3ee2cd9e6` 修复；可见性/SVG 合并复核 `review_rikkaui_visibility_svg_merge.md` 的 F1–F4/F6/F8 已由 `84ccbcbed`/`bd2b407e9` 代码修复（F5 模拟器仅补 SVG 与部分可见性，F7 Web `<artifact>` 仍缺；后续无独立复核报告）。以上为报告/代码核对结论，不替代全量运行。
- **有定向测试通过记录**：最新落盘 XML（20:43，9 个测试类）**109 tests / 0 failure / 0 error**；主代理记录最新统一 `:app:testDebugUnitTest` 定向运行（VisibilityLayout/SvgCanvas/RichContentParser/ArtifactRefParser/Engine/ReviewRegression/NumberRange/Diagrams/Ordering + Task 取消回归等）**BUILD SUCCESSFUL**；审批 **123 项 app + 2 项 ai 通过**、`androidTest` 编译通过；SubAgent/MCP/取消/Settings/Input/DiffView 等定向测试通过；外部自动化、流式、DB、凭证、Web 隔离等早前定向通过。历史记录：`state.md`（17:20 已停止更新）记录 `:search`、`:app`（媒体/RikkaUI）、`:ai`、315 项定向测试中唯一测试期望笔误修正后 `TranslationHandlerTest` PASS；早期 XML（`DiffViewTest` 7/7、`DecimalInputParsingTest` 8/8、`DraftFieldsTest` 7/7、`BuiltInToolSupportTest` 2/2 等）部分已被后续测试运行覆盖，当前仅 `ai/.../BuiltInToolSupportTest.xml`（2/2）与上述 9 个 App XML 可核对。
- **仅提交/待独立复跑**：aux 快照竞态、流式隔离/批处理/自动跟随、Web 会话归属、Web `rich-content-parser.test.ts`、若干新增测试未逐项记录独立 XML；最新 `e4dbb3d03`/`499a3bb03`/`d510129f6`/`6f0749f1f` 等按主代理记录为通过，若后续有统一回归以最终运行结果为准。
- **仪器/真机未跑**：全部 `androidTest`（仅编译通过，未运行：DB 损坏/FTS 恢复/迁移/备份恢复/模拟器 UI 截图）、Compose 真机渲染、Keystore、真实 SQLite/FTS、PRoot 新二进制与 `/tmp` 权限、取消竞态真实时序、Web TS 测试（`pnpm test/typecheck/build`）。

---

## 4. 仍待修复问题与详细根因修复指南

详细根因链、第一性原理、模块关系、分步修复、测试清单与风险回滚见：
`/home/ddwsgood/swarm-research/reports/issues-and-remediation-final.md`

该报告审计基线为 HEAD `8cf5517b8`，共列 **26 项**（R-01–R-26）。**请务必对照本报告第 3 节：基线之后，R-03、R-04、R-05、R-06、R-07 已由 `3b3a398ac`/`8ef67953a`/`84ccbcbed`/`bd2b407e9` 修复；R-02 的作用域渐变主缺陷已修（残留 `clipPath/mask/pattern/use` 未实现；命中变换已修）；R-12 已由 `5eccd883e`+`d510129f6` 修复；R-13 已由 `719b3ac34`+`499a3bb03`+`6f0749f1f` 修复；R-14 proot 5.1.107.105 已由 `43a2eb53f` 合入（仅真机冒烟与 fork `/tmp` 粘滞位差异待确认）**。因此按当前 HEAD 仍待处理的是 **17 项完整指南条目（R-01、R-08–R-11、R-15–R-26）+ R-02 的 clip/mask/pattern/use 残留**。不要把已修项误列为待修。

### 4.1 待修重点（按优先级）

| 编号 | 级别 | 问题摘要 | 建议与备注 |
| --- | --- | --- | --- |
| R-01 | 高 | Web UI 不渲染声明式 RikkaUI，退化为 Markdown/旧 HTML iframe，缺 `<artifact>` 支持 | P0 功能；分阶段实现检测/解析/安全渲染与 artifact API/路由；Web 旧富块已有 `rich-content-parser.ts` 与测试，但仅 5 类旧块，`<artifact>` 明确未实现（保留 Markdown） |
| R-10 | 中高 | Web `FilesRoutes` 仅鉴权，无助手/会话归属校验 | P0 Web 安全；与 `WebConversationAccess` 对齐，补归属矩阵测试；相邻 `BotRoutes` 任务/产物范围见 R-26 |
| R-11 | 高 | 安全模式缺少数据库导出/导入与超大设置清理，DB 保留后缺恢复出口 | P0 数据恢复；移植上游导出/导入与只读快照、超大字段清理，补 i18n/仪器测试 |
| R-02（残留） | 中高 | SVG `<clipPath>/<mask>/<pattern>/<use>`/`<marker>/<symbol>/<filter>` 仍未实现（作非渲染子树跳过）；作用域渐变、命中逆变换、可见性过滤已修 | 实现或显式诊断；同步模拟器语义与测试 |
| R-08 | 中高 | 大表在 LazyColumn 内非惰性双遍组合，2000 行有卡顿/ANR/OOM 风险 | P1；行数上限/分页先护栏，惰性重构另估；CSV 导出保持完整 |
| R-09 | 低-中 | 模拟器最终视觉验收剩余 **8 项 P2**（S56/S58/S65/S82/S89/S69/S74/S49）与 `runAll().item.issueCodes` 字段 bug（`app.js` 仍传 `engine.issues` 数组给读取 `issues.issues` 的函数）；模拟器整体可见性/Grid/Tabs/Steps 模型未完全同步 Android | P2；修字段并在 `verify.mjs`/浏览器加断言；同步语义并做视觉回归 |
| R-15 | 中 | OpenRouter 429 admission control/`limit_source` 语义未移植；`sseFailure` 语义仍有残余 | P1；适配 `GenerationLoop` 与 SSE 测试；`8e88e5e76` 已保留 SSE 错误体主路径 |
| R-16 | 中 | FloatingX 在 Android 10 及以下 TTS 悬浮窗不显示 | P1；移植自研悬浮窗与 RTL 拖动；需设备手动验证 |
| R-17 | 中 | 收藏模型重复/旧值点击，重复 key 可能崩溃、连点重复追加、Web 写入不去重 | P2；规范化 + 最新值 toggle + Web 去重 |
| R-18 | 中 | `message_node(conversation_id,node_index)` 复合索引缺失（当前实体仅 `Index("conversation_id")`） | P2；建议随 v35→v36 迁移，补迁移/备份兼容 |
| R-19 | 低-中 | 翻译目标语言用 Locale 代码（`it` 被误当代词），应改英文语言名 | P2 小修 |
| R-20 | 中 | 发布版残留 logcat/println 泄漏对话内容 | P1；清理 `ResponseAPI` println、未门控 error body/grounding/图片日志，CI grep |
| R-21 | 中 | 大文本进入 Compose saved state 导致 `TransactionTooLargeException` 风险 | P1；提示词/文件/技能/快捷消息等编辑器改用非 saved-state 持有 |
| R-22 | 中 | Custom JS 编辑器使用旧 VisualTransformation，大脚本输入卡死/ANR | P2；移植 CodeTextField/长度阈值降级 |
| R-23 | 中 | OpenAI Realtime ASR 停止未 commit/等待最终转写，最后一段丢失 | P2；移植上游停止握手 |
| R-24 | 低-中 | Web 端忽略关闭 LaTeX 渲染的显示设置 | P2；DTO/类型/安全渲染管线适配 |
| R-25 | 低 | AI 图标匹配把 Inkling/spring/scoring 等误认成百灵（`ling|ring`） | P2 小修 |
| R-26 | 低-中 | 相邻加固：`BotRoutes` 任务/产物可见性、Settings 收藏写入去重、其他大文本 saved state、`DataTable` 其他调用方、模拟器与 Android 语义同步护栏、测试可信度、WebAuth 开放模式绑定范围说明；**Web TS 测试未运行**（`web-ui/tests/rich-content-parser.test.ts`、`pnpm test/typecheck/build`）；另含复核低风险残余（SubAgent S2 后台早期失败通知/S3 错误形态、Settings Set4 同步 `.value` 消费方与 single-flight、Task T3 取消边界、键盘残余导航路径、演示 2 项 P3） | 并入对应条目或 P2 评估；Web TS 测试需在 CI/本地补跑 |

> 已修且不再列为待修：R-03（show 统一过滤，含布局/编号/点击/SVG/纯文本）、R-04（grid span）、R-05（旧富块同行/自闭合后正文，Android/模拟器/Web）、R-06（SVG 命中 transform）、R-07（NaN/Infinity 样式有限回退）、R-12（设置加载 fail-closed/恢复/UI 失败态）、R-13（Task 取消/重启竞态与 scratch shell 生命周期）、R-14 proot 版本升级（`43a2eb53f`，残留仅为真机冒烟与 `/tmp` 粘滞位差异评估）。

### 4.2 建议迭代 Backlog（摘自问题报告第 5 节，已按 HEAD 更新）

| 优先级 | 工作项 | 关联 | 验收/依赖 |
| --- | --- | --- | --- |
| P0 | Web 文件归属校验 + BotRoutes 任务范围 | R-10、R-26 | 路由归属矩阵；历史文件回填策略 |
| P0 | 安全模式导出/导入 + DB 只读快照 + 超大设置清理 | R-11 | 损坏库/超大字段/导入 roundtrip 仪器测试 |
| P0 | Web 声明式 RikkaUI + `<artifact>` API/渲染 | R-01 | 代表样例渲染 + 安全测试；旧 HTML 继续 sandbox |
| P1 | RikkaUI 残留：SVG clip/mask/pattern/use、DataTable 行数护栏/分页与惰性重构、模拟器语义同步与 P2 打磨 | R-02 残留、R-08、R-09 | JVM/模拟器回归；组合次数/首帧/内存基准；CSV 导出完整 |
| P1 | 发布版日志清理 + CI grep | R-20 | 日志验证、无行为回归 |
| P1 | 大文本 saved state 修复 | R-21 | 大文本切后台/旋转测试 |
| P1 | OpenRouter 429 admission/limit_source/sseFailure 残余 | R-15 | 单元矩阵/回放测试 |
| P1 | 自研悬浮窗替换 FloatingX | R-16 | Android 10/11+/RTL 悬浮窗手动测试 |
| P1 | proot 5.1.107.105 真机冒烟与 `/tmp` 粘滞位确认 | R-14 残余 | 真机 uid_map/socket/ln/信号退出码、`stat /tmp` |
| P2 | 收藏去重/翻译语言名/图标匹配/Web LaTeX/Custom JS/Realtime 停止 commit | R-17、R-19、R-25、R-24、R-22、R-23 | 各单测/仪器测试 |
| P2 | message_node 复合索引 35→36 迁移 | R-18 | 迁移/EXPLAIN/备份恢复仪器 |
| P2 | 复核低风险残余（SubAgent S2/S3、Settings Set4、Task T3、键盘导航残余、演示 P3） | R-26、各复核报告 | 逐项补测试/决策记录 |
| P2 | 其余早期/上游项逐项核对（conversation_search 归属、图片 8000px、请求日志剪贴板、连接测试 override、备份 `#` 文件名、WebAuth 开放模式） | 3.3、R-26 | 核对/测试/决策记录 |
| P2 | Web TS 测试与端到端（`web-ui/tests/rich-content-parser.test.ts`、`pnpm test/typecheck/build`） | R-26、R-01、R-24 | 类型检查/单测/build 通过，Web 旧富块与后续声明式管线回归 |
| 持续 | 补全仪器/真机清单；替换自证式测试；CI 静态检查；保留模拟器 89 主图 + 104 变体视觉基线并自动回归 | 4、R-26 | 主代理集中执行归档 |

---

## 5. 上游 RikkaHub 近期修复适用性结论

上游引用：`rikkahub/master` = 3.4.0 快照（`077924ae2`，2026-12-12）；`rikkahub-upstream/master` = 后续至 2026-12-28（`a8857476b`）。逐提交完整表（含原始 43 个近期提交）见 `issues-and-remediation-final.md` §3.1–3.3。

| 类别 | 代表提交/主题 | 结论与行动 |
| --- | --- | --- |
| **已应用（含等价实现/已被 fork 超越）** | `a09e4dc54` DB 损坏不删库（`4fb915808` 等）；`ded60289b` DiffView 超长行（`07a47b438`）；`b9d502933` 逗号小数点（`6e5ef665a`/`fc2f81b66`/`3ee2cd9e6`）；`ec23f9c38` 键盘残留（`b505ca674`）；`7336c1857` proot 5.1.107.105（`43a2eb53f`）；`496c6311d` Google 模型列表缺字段；`716288868` 落单代理字符；`460ab5a9e` 音量键翻页；`8dd1d5824` Kimi 搜索；`360b8ea7e` Codex 版本已被 fork 0.180.0 超越；`a99cea17f` 设置流修复；`7f11a5f15` 手动压缩等价能力已存在 | 保持回归；`5ba269024` `/tmp` 1777 因 fork 客机 `/tmp` 绑定应用私有目录且 RootfsPatcher 已改为 FD 相对安全实现，未重放宿主 chmod，按 `proot-upgrade-port.md` 真机确认权限；日志泄漏仅部分应用（见 R-20） |
| **应移植** | `7f0a05043` Realtime 停止 commit（R-23）；`1faa51c3d` Inkling 图标误认（R-25）；`29d9dd13c` Web LaTeX 设置（R-24）；`836d04014` 系统提示词 saved state（R-21）；`92a2ca626` 翻译语言名（R-19）；`1af0dbdb4` Custom JS 编辑器卡死（R-22）；`3a6ee1224` OpenRouter 429（R-15）；`dd4325200`+`f635764d4` 自研悬浮窗/RTL（R-16）；`2d93676e4` 安全模式导出/导入（R-11）；`27976e4da` 安全模式超大设置清理（R-11）；`12d343db0` 安全模式提示（R-11）；`c1c3c4d12` message_node 复合索引（R-18）；`ed3569c70` 编辑器 saved state（R-21）；`dba9fa574` 收藏模型重复（R-17）；`3f9d0d1a7` 日志泄漏残留（R-20） | 按第 4 节 Backlog 排期；多数为小到中改动，R-11/R-16/R-18 需仪器或真机验证 |
| **不适用** | 版本 bump（3.3.x/3.4.0）、README/依赖升级、供应商目录增删（小力孩/钠/Sean/AiHubMix/随想/网关）、`3fd69c842` IM 模式首页（与单 Main Bot + 隔离 Task 架构冲突）、mcp4k 整体迁移（自研 MCP 成本收益不匹配）、云沙箱/公网端口（本地 PRoot 模型不同）、`3.4.0` 后续大部分 UI 结构迁移 | 不做；仅按产品决策个案复核 |
| **仅功能建议 / 待评估** | 自动滚动方式、模型列表两行/名称回退、Thinking Machines 图标、思考链样式、MIMO 余额、左滑对话地图（F7）、导出增强（F7）、记忆导出/导入（R7）、MCP 服务器头像/登出/技能 UI（R9）、AnySearch/DeepSeek 搜索、多工作区绑定（R10）、工作区文件页导入/云沙箱 UI 等 | 纳入特性报告或 §3.3 核对清单，不占 P0 资源 |
| **更早待核对项** | `562b9427d` conversation_search 助手归属、`a45e43674` 图片长边 8000px、`2d5c51bd5`/`620e38ccb` 请求日志剪贴板闪退、`1fb091529` 连接测试 provider override、`a8508e232` 备份 `#` 文件名、`463ac23c7` 会话草稿持久化 | 逐项源码核对/测试/产品确认（R-26、§3.3） |

---

## 6. 特性建议摘要

完整报告（含能力矩阵、逐项设计、来源与证据可信度、Backlog）：`/home/ddwsgood/swarm-research/reports/feature-suggestions-final.md`（25 项建议：F1–F7、U1–U3、T1–T5、R1–R10）。该报告基线为 `8cf5517b8`，其特性建议不受最新修复提交影响（P0-2 持久审批、P0-3 规则引擎、P0-4 外发闸门、P0-5 敏感应用护栏仍为未立项特性；P0-1 审批收件箱仍待实现）。

**25 项建议速览**

| 类别 | 条目（优先级/一句话） |
| --- | --- |
| 前端页面 F1–F7 | **F1**「需要你」Today 与审批收件箱（P0）；**F2** 全局 Activity 时间线 + `activity_events`（P1）；**F3** 发件箱/草稿箱（P1*，P0-4 配套）；**F4** 规则中心（P1*，P0-3 配套）；**F5** 隐私与数据访问中心（P1）；**F6** Web 只读 Bot 控制台（P1）；**F7** 长对话导航与成果导出（P2） |
| RikkaUI U1–U3 | **U1** RikkaUI 实时数据查询源（P1，tasks/approvals/artifacts/schedules/memory/activity 只读视图）；**U2** 任务/简报/审批语义组件 `Brief/TaskCard/ApprovalCard/Timeline/MemoryCard`（P1，只跳转不审批）；**U3** 可选段落分气泡（P2，RikkaUI/任务卡不拆） |
| 新工具 T1–T5 | **T1** `activity_query`（P1，主线程只读）；**T2** `proactive_suggest`（P1，worker 写建议）；**T3** 外发草稿工具 `outbound_draft_create/update/cancel`（P1*，P0-4 配套）；**T4** `rule_propose`/`rule_simulate`（P1*，P0-3 配套）；**T5** `task_retry`（P2） |
| 运行时/机制 R1–R10 | **R1** 审批持久化与跨重启恢复（P0）；**R2** 确定性策略/规则引擎（P0）；**R3** 外发敏感信息闸门与草稿执行（P0）；**R4** 屏幕自动化敏感应用/字段护栏（P0）；**R5** 只读主动巡检 + 定时任务 2.0 + 注意力/成本预算（P1）；**R6** 浏览器用户接管握手（P1）；**R7** 记忆溯源、整理审阅与导入导出（P1）；**R8** 反馈到偏好闭环（P1）；**R9** 上游小步移植 MCP 身份/技能 + 搜索服务（P2）；**R10** 多工作区绑定（P2） |

### 6.1 建议立即立项的 5 个 P0

| P0 | 包含条目 | 首版可交付 | 核心验收 |
| --- | --- | --- | --- |
| P0-1 “需要你”/审批收件箱 | F1（MVP） | 顶部/抽屉入口 + 审批/回答/失败/建议/最近完成分组，一键跳转；通知/Telegram 深链同页 | 审批解决时长下降、重复操作 0、5 场景可用性测试通过 |
| P0-2 持久审批与恢复 | R1（+F1 二期） | 审批与挂起任务落 Room；冷启动仍显示待批；结果未知标记而不自动重跑 | 杀进程矩阵无重复副作用；启动不把可恢复审批一律 FAILED |
| P0-3 常驻规则引擎 | R2 + F4/T4 最小版 | 自然语言→结构规则草稿→确认；确定性拒绝/需审批/允许 + 优先级/命中解释；不覆盖 HARDLINE/`NO_ALWAYS_ALLOW`/能力包边界 | 真值表/对抗测试、命中可解释、审批量下降 |
| P0-4 外发草稿与敏感闸门 | R3 + F3/T3 最小版 | Telegram/SMS/MCP 外发先入草稿；三级敏感策略；审批卡展示收件人/正文/附件/命中原因；编辑重扫 | 合成敏感语料召回 ≥99%、内置外发 100% 过闸、无重复发送 |
| P0-5 屏幕自动化敏感护栏 | R4 | 银行/支付/密码管理器/认证器默认保护；读树/点击/输入/键盘前查前台应用与密码节点，命中暂停且不泄露文本 | 受保护应用/密码节点 100% 拦截、日志零敏感文本、正常应用不误伤 |

排序理由：P0-1/P0-2 解决“信任与可追踪”，P0-3/P0-4 解决“边界与可控”，P0-5 以最低成本堵住 Android 无障碍自动化最高风险面。建议按 P0-5 → P0-2 → P0-4 → P0-1 → P0-3 拆迭代，P0-1 实时流 MVP 可与 P0-2 并行。

### 6.2 P1 / P2 重点

- **P1（下一到两个迭代）**：F2 全局 Activity 时间线 + `activity_events`；F3/F4 完整形态（草稿编辑历史、规则管理中心）；F5 隐私与数据访问中心；F6 Web 只读 Bot 控制台；U1 RikkaUI 实时数据查询源；U2 RikkaUI `Brief/TaskCard/ApprovalCard/Timeline/MemoryCard` 语义组件（只跳转不审批）；T1 `activity_query`；T2 `proactive_suggest`；T3/T4 完整草稿/规则工具；R5 只读主动巡检 + 定时任务 2.0 + 注意力/成本预算；R6 浏览器用户接管握手；R7 记忆溯源/整理 diff 撤销/导入导出；R8 反馈到偏好闭环。
- **P2（有条件/长期）**：F7 对话地图 + 报告/导出增强；U3 可选段落分气泡（RikkaUI/任务卡不拆）；T5 `task_retry`；R9 上游 MCP 身份/登出/技能 + AnySearch/DeepSeek 小步移植；R10 多工作区绑定。
- **三条产品判断**：不做云电脑缩小版，保留本地设备执行 + Workspace/屏幕自动化 + 离线 RikkaUI 差异化；先做“先问/可撤销/可解释”，再扩大主动执行；保持单 Bot + 任务隔离 + 稳定前缀缓存，新页面均为辅助入口，新工具区分主/子线程，新 RikkaUI 不破坏流式解析、89 样例与 Checker。
- **迭代波次**：Wave 1（约 4–6 周）P0 安全底座 R4→R1→R3/R2 最小配套，并行 F1 MVP；Wave 2 P0-1 完整 + F2/R5/U1/U2/R6；Wave 3 F5/R7/R8/F6；Wave 4 F7/R9/R10/U3。所有新路径需过安全不变量、RikkaUI 89 样例回归、Room 迁移/备份门与本地优先指标埋点。

---

## 7. RikkaUI 专项

### 7.1 升级与加固内容

- `bd4f91ad8`：新增原生 `Flow/Tree/Sequence/Plot/Media` 声明式组件与图片搜索升级，配合提示词、解析器、Checker、Surface、DataBridge 与搜索工具；此前已有数值区间/总序排序/Stepper 对齐修复（`a7a6bda8a`、`f2ded0055`、`6b979c7d6`）。
- 组件复核加固：`91bc0ff88` 首版加固被 `review_rikkaui_components_fix.md` 指出问题，由 `186074df7` 修复（PureArrow remember、共享 step 预算、Plot functions 纯度、Media 状态机/回调代际、EachNode.empty、clock/query 冲突），并新增 `RikkaUiReviewRegressionTest`。
- 可见性/布局/样式（`3b3a398ac`）：`show`/`bind:show`/spread 在展开、渲染、Flow、Grid、纯文本、SVG 渐变/绘制/命中/文本/动画快照统一生效；隐藏内容不参与编号/布局/选中/点击；Grid 支持 span 规划/列宽/过滤隐藏 cell；NaN/Infinity 样式有限值回退。`84ccbcbed` 修复复核回归：Grid 单元多根节点包 Column、全隐藏 `<Tab>` 不回退 `options`、本地选中有效性校正、`collectPlainText` 的 `{@const}` 作用域、`extractRikkaDocTitle` 过滤隐藏标题、`hasVisibleNodes` 空容器误判。
- SVG/旧富块（`8ef67953a` + `bd2b407e9`）：条件/循环/const 作用域内 `<defs>`/渐变收集、渐变/描边、`SvgAffine` 逆变换命中（rotate/scale/translate）、组/子点击顺序、clockRevision 纳入 `defs`/命中/动画 remember key、`RichContentParser` 后缀保留空白/缩进/硬换行（Android/模拟器/Web 三端）；模拟器 SVG 可见性过滤与模板/slot `showAttrs` 同步。
- 已知待修：R-01（Web 端声明式 RikkaUI 整体缺失、Web 旧富块无 `<artifact>` 为既有设计）、R-02 残留（SVG `clipPath/mask/pattern/use/marker/symbol/filter` 未实现）、R-08（大表非惰性双遍组合）、R-09（模拟器 **8 项 P2**、`issueCodes` 字段 bug、模拟器整体可见性/Grid/Tabs/Steps 语义未完全同步 Android）。

### 7.2 离线模拟器与验收

- 位置：`tools/rikkaui-simulator/`（`0ef2692ec` 引入，`22b4933bd`/`b135657d7` 修复；`8ef67953a`/`bd2b407e9` 同步解析/SVG 行为；**浏览器最终验收基于当前 HEAD `bd2b407e9`**）。
- 规模：**89 个真实样例**（最终验收口径：71 正常样例含 S82 展开预算保护、17 故意错误样例、1 告警样例 S86；manifest 标记故意错误/告警共 18 个），覆盖 7 类：基础与布局 10、表达式与状态 12、交互控件 10、数据与展示 12、图表与可视化 12、流程图与媒体 12、诊断与稳定性 21；组件覆盖 **60/60**，语法覆盖 **74/74**。
- **Node 验证**（`/home/ddwsgood/swarm-research/reports/rikkaui-sim-verify.json`，20:42）：`ok=true`，sanity **17/17**（新增旧富块后缀空白/artifact 尾文测试）、samples **89/89**、coverage **60/60 components + 74/74 syntax**；含解析、Checker、表达式、排序、数值、CSV/JSON、媒体守卫、图表/时序/Plot、状态/流式保持、预算与模板作用域、布局规划、repairMessage 等自检。
- **浏览器最终验收 PASS**（`rikkaui-visual-reacceptance.md`，20:52 刷新，HEAD `bd2b407e9`）：全 89 例 `runAll` **89/89 通过**、预期匹配 89/89、`runAll` 失败 0、**0 空白屏、0 控制台/运行时错误、0 布局溢出/NaN/挤压/非法约束、0 重复渲染一致性失败**；`maxRender 2.6ms`、`maxParse 2.2ms`。刷新 **89 张 `393×852` 主截图 + 104 张变体/展开截图**（含 28 个浅色展开、14 个深色、5 个 1.15×、5 个 360 窄屏，各含首屏/展开）。最终结论 **PASS（通过，无回归、无阻塞项）**，此前 P0/P1 修复全部保持有效，未发现最新提交引入新 P0/P1/P2 视觉缺陷。
- **历史验收**：首轮 `rikkaui-visual-acceptance.md` 为 Conditional Fail，发现 P0-1（`{#each}` 因 `Expr.literal`/`member` 未导出导致整个页面空白）与 8 项 P1（Media side 布局/缩略图、Grid KPI 不等高、Flow/Sequence 标签错位、深色主按钮对比度、图表字号不随缩放、空表无空态等）；均在后续复验中确认修复，0 P0/P1。
- **画廊与打开方式**：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/index.html`（**直接双击用浏览器打开**；零 CDN/零网络/零外部依赖，图片相对路径引用 `shots/`，可整目录分发；顶部汇总已更新为 `HEAD bd2b407e9 · 最终刷新`）。支持分类/状态/搜索筛选、详情弹窗（源码 + 大图）、浅色/展开全文/深色/360 窄屏变体切换；89 张主截图在 `shots/Sxx-名称.png`，104 张变体在 `shots/variants/`，逐例结构化结果 `summary.json`，原始浏览器报告 `browser-runall.json`，拼图与画廊截图在 `review/`（`gallery-verify.json` 验证 89 卡片、筛选/搜索/弹窗/变体切换、0 console error）。
- **剩余 P2（非阻塞，8 项）**：P2-1 S56 行内 citation 后中文句号孤行；P2-2 S58 循环回边标签“d · 回退”浮空/缺连接语义；P2-3 S65 SearchImage 就绪占位缺 `landmark/plant`/query/context 元信息；P2-4 S82 预算保护提示为英文；P2-5 S89 too-many 错误横幅被 64 个 Flow 节点推到 y≈3852.8px 首屏不可见；P2-6 S69 修复横幅说明 11.5px/“合。”换行；P2-7 S74 blocked-url 降级仍像蓝色链接；P2-8 S49 SVG 文本与弧线顶部轻微重叠。另有 P3：`runAll().item.issueCodes` 因 `app.js` 传参不匹配恒为空（`summarizeIssueCodes` 仍读取 `issues.issues`，报告用实时快照补全）；模拟器整体可见性/Grid/Tabs/Steps 语义仍未完整同步 Android（`review_rikkaui_visibility_svg_merge.md` F5 残留）；S89 扫描注记中 Plot 4 个圆点越界但被 SVG 视口裁剪、无可见溢出。模拟器为固定像素 CSS/DOM 近似，不代表真机渲染。

### 7.3 Ollama / Exa 实验结论

报告：`/home/ddwsgood/swarm-research/reports/experiments-ollama-rikkaui.md`；原始数据：`/home/ddwsgood/swarm-research/experiments/ollama-rikkaui/`（`artifacts/*.json|md`、`calls.jsonl`、`validation.json`、`analysis_summary.json`、`samples_diag.json`、`g5_diag.json`、`exa_search.json`、`rikkaui_system_prompt.txt` 与脚本）。

- **格式合规**（`gemma4:31b`，temperature 0.2，5 请求各 1 次采样）：5/5 输出声明式 `rikka-ui`，0 围栏/原生 HTML/CSS/JS/未知组件；4/5 Checker 通过，唯一错误是 `<Media ratio="3:4">` 枚举非法（`wrong-type`）；Flow 节点带未用 `x/y` 静默忽略。平均 810.8 tokens/请求。
- **成本节省**：原生 Flow 对手写 SVG 省 **57.4%** 输出 token（728 vs 1710，字符 -59.3%）；Sequence 省 **39.5%**（948 vs 1568，字符 -33.7%）；Media 相对旧 image+SVG 仅省 **11.2%**（634 vs 714）；三组合计 2310 vs 3992 tokens（**-42.1%**）。Flow+Sequence 两组 -48.9%。
- **损坏自愈**：4 个损坏样例 1 轮修复后 Checker 通过 **4/4**，平均 250.5 tokens；但内容保真仅 **1/4 高**（Media 枚举最小修复成功；S69/S76/S80 出现“语法修好但内容被删/泛化占位”）。项目当前只有手动“微修复药丸”，无自动 repair 循环、内容保真校验或结果回填；`repairMessage` 缺错误 code 与“最小 diff/保留内容”约束，`tags-in-expression` 未纳入 `REPAIR_FATAL_CODES`。
- **建议**：保留并强化 Flow/Sequence 等原生组件；提示词补齐 Media 枚举（竖图用 `2:3`，不支持 `3:4`/`9:16`）或 Checker 容错；提示 Flow/Sequence 字段白名单；将 `repairMessage` 改为带 error code + 最小化/保内容强约束 + 可附原 source；评估有界 1 轮自动修复（仅流式结束且存在 fatal code 时，限制 `num_predict`/timeout/轮数）并加文本/关键实体保留率门槛（如 ≥60%），不达标保留原消息并展示药丸；记录 code 分布/修复轮次/token/前後 Checker/保留率；扩大样本（≥20/场景、2–3 模型）再决定默认自动修复。
- **Exa 辅助**：2 次摘要级检索命中 RikkaHub Issue #2444（请求 A2UI 与 Compose 渲染器）、A2UI Elemental 规范、StructEval（arXiv 2505.20139）、声明式 UI 小模型成本论文等，仅作方向性背景，不构成因果证据。
- **限制**：单模型、单温度、每场景 1 次采样、共 12 实验请求 + 3 冒烟；仅 Node 静态 parse/check/expand，未做 Android/浏览器渲染布局验证；Media 组仅 1 对样本且新方案出错，成本优势置信度低；修复保真为人工判定 4 例；提示词为静态重建，未与 Kotlin 运行时逐字节核对。

---

## 8. Claude 流式展示专项

### 8.1 官方来源与参数结论（研究博文）

报告：`/home/ddwsgood/swarm-research/reports/anthropic-streaming-renderer-blog.md`。

- **时间线已核实**：官方公告为 ClaudeDevs 于 **2026-08-24** 在 X 发布（21:51 UTC；JST 8/25），附 16.2s 对比视频；深度工程文章为 **2026-09-23** claude.dev《How we made claude.ai 3x faster in two weeks》（Raymond Wang/Sam Attard/Issac G.；HN item 49821196）。
- **官方范围**：重构的是前端**流式渲染器**，不是模型/API 提速；“only touch what's still changing”：完成块 memoize、增长中代码围栏 tokenization 移入 Worker、表格逐格揭示；在 120Hz 的 8.33ms 帧预算下逐帧排查；长回复主线程总阻塞约 750ms→200ms、CPU 约 1/3、120Hz MacBook 全程 120fps；X 口径为长回复顺滑约 4 倍、慢笔记本卡顿少 9 倍、最坏冻结缩短 4.5 倍。官方自述逐词淡入约占 1/5 帧预算。
- **官方视频逐帧测量（“浮现式”）**：按空白分隔的**词/短语**纯透明度淡入，拟合 ease-out `cubic-bezier(0,0,0.58,1)` 约 **160–180ms**，相邻词起点错峰约 **20–30ms**，约 4–6 个词同时处于不同透明度；测量不到 blur/translate；代码按**整行**淡入（语法色随行），表格按**行/单元格**逐个淡入（官方文章确认 “revealed tables cell by cell”）。官方未公布具体 DOM/CSS/时长/缓动。
- **社区资料可信度**：open-claude-ui 的“字素级 120ms blur 6px”为单源、版本自相矛盾且其后续审计标 unknown，仅作“桌面 CSS 逆向变体”，不得当作 2026-08-24 官方参数；ai-streaming-ink 的 1.68s/14 字每秒是自选“淡墨”审美，非 Claude 参数；lumiagent 的 p99/CDN/绕过虚拟 DOM 等说法不在官方博文，不可采信。

### 8.2 产品代码改进（`db34dbab1` 及后续）

- **流式批处理**：新增 `StreamChunkBatch`/`StreamChunkHandler`/`StreamUpdates`，把逐 delta 更新合并为批次，减少高频重组与落库；`GenerationLoop`/`ChatService` 接入；`StreamChunkBatchTest`、`StreamUpdatesTest` 覆盖。
- **持久化节流**：新增 `StreamingPersistScheduler`，流帧只标记 dirty 并调度，实际 Room 写在 IO dispatcher 执行；同会话 in-flight 合并、成功写按 `intervalMs` 节流、失败不更新节流并允许下次/完成 flush 重试；`StreamingPersistSchedulerTest` 覆盖。
- **稳定块渲染**：`ChatMessage` 流式期间保持过程转录展开在原位，最终答案与完成后折叠后的最终答案使用同一 keyed slot，完成只折叠过程而不重挂最终 Markdown 子树；过程工具批处理展开结果记忆化，避免空壳/闪烁与重挂载。
- **解析缓存**：`MarkdownParseCache`（有界 LRU：16 条/100 万字符/单条 50 万字符）缓存最终 Markdown AST，避免完成态包 SelectionContainer 时主线程同步重解析造成空白帧；`MarkdownParseCacheTest` 覆盖。
- **自动跟随**：`ChatAutoFollowController` 纯状态机（`AUTO_FOLLOW_NEAR_BOTTOM_SLOP_PX=96`、最大 `ScrollBy=2000px`）；仅在底部启用跟随，用户主动拖动/甩动离开底部立即解除，流式增长不抢视口，回底或新 turn 在底部时重新启用；`ChatAutoFollowControllerTest` 覆盖。
- **RikkaUI 隔离**：`RikkaRichBlocks` 仅对无 `<citation`/富块语法的普通 Markdown 走快速路径（不逐 delta 解析/分配单元素块列表），含 RikkaUI/fence 的源仍走原 `RichContentParser`/RikkaUI 声明式解析与 Surface 路径；新增 `RikkaUiStreamingIsolationTest` 验证 widget 前后 Markdown 增长时检测器/解析器不被吞、流式更新不重置组件 state、fenced/unclosed RikkaUI 仍路由到富块。
- 辅助修复：`49378e345` 暴露状态转换访问器、`24ffb306c` 修复测试编译、`37d4e42fa`/`7432bf001` 修复起始 `thinking` 快速路径与 fixture。

### 8.3 离线 HTML 演示页

- 文件与打开方式：`docs/claude-streaming-preview.html`（单文件、零外部依赖/网络，**直接用浏览器双击打开即可**；提交 `1a74f6025`→`790830090`→`5802650aa`→`cd8a273d0`→`c665339b4`）。
- 实现：默认“官方视频忠实档”：词/短语级纯 opacity、`170ms`、`cubic-bezier(0,0,0.58,1)`、`25ms` 错峰、代码整行/表格逐格、最终块不重挂载；另可对照边界说明；**速度五档 0.1x/0.25x/0.5x/1x/2x**（统一时间倍率作用于事件到达、队列错峰与 WAAPI `playbackRate`，下一帧作用于活跃动画）；3,458 字符长文（640 揭示单元/23 块，含标题、段落、列表、引用、思考、工具、代码、表格）；**懒挂载 + 背压**（结构块在首单元入场同任务挂载，无空壳；正常流式队列高水位 ≤24）；支持停止/继续、跳到结尾、重播/重置、收尾暂停、过程折叠/展开、自动跟随开关、reduced-motion、ARIA 状态与焦点管理。
- **多轮修复与最终复验 PASS（`claude-demo-visual-reacceptance-final.md`，HEAD `c665339b4`）**：前轮复验（`5802650aa`，`claude-demo-visual-reacceptance.md`）已修空壳/队列、移动首屏与官方依据；`cd8a273d0` 修 `peakQueue` 污染、ETA、meta 宽度、p95、移动统计顺序/标题、reduced-motion 日志；复核 `review_upstream_demo_final.md` 发现 `cd8a273d0` 引入“跳到结尾旧队列与跳过直写混序”回归与底栏文案/复选框不同步，`c665339b4` 修复（先 FIFO 落定旧队列与活跃淡入，再跳过直写；统一“滚动跟随：已暂停”短文案；`btnBottom` 同步两个复选框）。最终定点复验覆盖 **10 个跳过场景**（0.25x 立即/段中/代码/表格/暂停，0.1x 段中/代码/表格/暂停/收尾）：最终 canonical（块标签序列/文本/列表/表格/代码/徽章/计数）与正常基准完全相等，`peakQueue` 保持跳前 1–20 不污染；底栏短文案/复选框同步/移动端 61px；桌面 1440×1000、移动 393×852/360×800、停止/继续/重播/重置/reduced-motion 无回归；0 控制台错误；0 空壳违例。
- **剩余项（仅 2 项 P3，不阻断 PASS）**：P3-1 手机关闭自动跟随时底栏“滚动跟随：已关闭（自动跟随开关关闭）”折两行（61→111px）；P3-2 移动端隐藏表头 `thead{display:none}` 仍消耗 4 个揭示单元且读屏缺少表头关联。
- **与 RikkaUI 隔离**：产品代码通过独立快速路径与 `RikkaUiStreamingIsolationTest` 保证普通 Markdown 流式优化不吞 RikkaUI 检测/解析/状态；演示页仅使用普通 Markdown/工具/代码/表格，不含 RikkaUI 渲染，不修改模拟器或 RikkaUI 组件。
- **限制**：演示页是静态 HTML 预览，不代表 Android Compose/WebView 实际流式渲染；未实测真实 120Hz 帧预算/Worker 性能/真实设备；官方未公开实现，演示参数是视频测量拟合而非官方公布值。

---

## 9. 验证与未验证范围、风险、后续迭代

### 9.1 已验证（有证据）

- **RikkaUI 定向测试**：`app/build/test-results/testDebugUnitTest/` 落盘 XML（2026-12-28 20:43）：9 个测试类 **109 tests / 0 failure / 0 error**（`RikkaUiVisibilityLayoutTest` 11、`RikkaUiSvgCanvasTest` 10、`RikkaUiEngineTest` 37、`RikkaUiReviewRegressionTest` 12、`RikkaUiNumberRangeTest` 10、`RikkaUiOrderingTest` 7、`RikkaUiDiagramsTest` 7、`RichContentParserTest` 10、`ArtifactRefParserTest` 5）。**主代理记录**：最新统一 `:app:testDebugUnitTest` 定向运行（上述 RikkaUI 类 + `RichContentParser`/`ArtifactRefParser` + Task 取消回归等）**BUILD SUCCESSFUL**；若后续有更新 XML/运行日志，以主代理最终运行结果为准。
- **审批/运行时/输入/UI 定向测试（主代理记录）**：审批 **123 项 app + 2 项 ai 通过 + `androidTest` 编译通过**；SubAgent/MCP/取消/Settings/Input/DiffView 等定向测试通过；外部自动化、流式、DB、凭证、Web 隔离等早前定向通过。说明：`state.md` 最后更新于 17:20，早期测试 XML（`DiffViewTest` 7/7、`DecimalInputParsingTest` 8/8、`DraftFieldsTest` 7/7、`BuiltInToolSupportTest` 2/2 等）部分已被后续测试运行覆盖；当前可核对 XML 为 `ai/.../BuiltInToolSupportTest.xml` 2/2 与上述 9 个 App XML。
- **RikkaUI 模拟器 Node `verify.mjs`**（20:42）：`ok=true`（sanity **17/17**、samples **89/89**、coverage **60/60 components + 74/74 syntax**，`rikkaui-sim-verify.json`）。
- **RikkaUI 模拟器浏览器最终验收 PASS**（`rikkaui-visual-reacceptance.md`，20:52，HEAD `bd2b407e9`）：89/89 `runAll`、0 空白/控制台/布局/一致性失败、预期匹配 89/89；89 张 `393×852` 主截图 + 104 张变体/展开截图；画廊更新并复核 0 console error；最终结论 PASS（无回归/无阻塞项），剩 8 项 P2。
- **Claude 演示页最终视觉/动效复验 PASS**（`claude-demo-visual-reacceptance-final.md`，HEAD `c665339b4`，10 个跳过场景 canonical 一致、0 P0/P1/P2、剩 2 项 P3）。
- **proot 5.1.107.105**：四个二进制 blob ID 与上游 `7336c1857` 一致、`5.1.107.105` 版本串与 ELF 架构/API 已静态核验（`proot-upgrade-port.md`；worktree 源提交 `28f61bcbc` 已集成为 `43a2eb53f`）；真机未跑。
- **Ollama/Exa 实验**：15 次 chat 调用按计划完成并保存原始响应、usage 与校验结果（5/5 合规、4/5 Checker 通过；损坏修复 4/4 语法通过但 1/4 保留原意）。

### 9.2 未验证/无法验证

- 全量 JVM 测试与 `app/src/androidTest` 仪器测试（仅 `androidTest` 编译通过，未运行：`MessageIndexCorruptionTest`、`DatabaseBackupTest`、`SQLiteConfigurationCorruptionTest`、`Migration_*_Test`、模拟器 UI 截图测试等）；`RikkaUiStreamingIsolationTest`、`StreamingPersistSchedulerTest`、`ChatAutoFollowControllerTest`、`AuxTaskRaceWiringTest`、`ExternalAutomationRunTest`、`BotLegacyMigrator` 测试、Web 归属测试等未逐项记录独立运行结果。
- 真机/Android 运行时：Compose 实际渲染（字体/安全区/RTL/深色/字号缩放/无障碍）、IME/键盘、**真实 Android Keystore/凭据加密迁移/断电与进程异常**、SQLite FTS/Jieba/备份恢复、Android 10 悬浮窗、PRoot 新二进制/`/tmp` 权限/uid_map/socket/信号退出码、`TransactionTooLargeException` 真实复现、2000 行 DataTable 卡顿/ANR、取消/重启恢复真实时序均未验证。
- Web：**Web TS 测试未运行（`web-ui/tests/rich-content-parser.test.ts`、`pnpm test`/`typecheck`/`build` 均未执行）**、真实浏览器端到端、Web 文件归属/任务可见性路由矩阵、Web 声明式 RikkaUI/artifact 未验证。
- 真实 provider API 网络调用未运行；模拟器是固定像素 CSS/DOM 近似，不代表真机/Android WebView/Compose 渲染；Claude 演示未在真实设备/120Hz 帧预算下测量，且官方未公布实现；Ollama/Exa 结论外推均有限。

### 9.3 主要风险

- **数据恢复链缺口**：DB 已保留文件，但安全模式无导出/导入与超大设置清理（R-11），用户仍可能陷入无法启动/无法取数。
- **Web 安全面**：FilesRoutes 归属缺失（R-10）、BotRoutes 任务读取范围（R-26）、JWT 关闭开放模式绑定范围（`webServerLocalhostOnly` 默认 false 值得评审）；Web 端声明式 RikkaUI 缺失（R-01）。
- **RikkaUI 剩余一致性/性能**：SVG clip/mask/pattern/use（R-02 残留）、大表非惰性（R-08）、模拟器语义未完全同步与 `issueCodes`/8 项 P2（R-09）；模拟器为 CSS/DOM 近似，最新浏览器验收已 PASS 但不替代真机。
- **稳定性/兼容**：大文本 saved state（R-21）、Custom JS 编辑卡死（R-22）、FloatingX Android 10（R-16）、发布版日志泄漏（R-20）、OpenRouter/Realtime 协议细节（R-15/R-23）、proot 真机冒烟与 `/tmp` 粘滞位（R-14 残余）。
- **测试可信度**：`docs/test-quality-audit.md` 确认部分既有测试“实现失效仍通过”；新增修复必须用生产入口/真实并发/持久化测试验证并补跑仪器测试；运行时/设置/取消最新修正按主代理定向测试记录通过、后续提交尚无独立持久复核报告，且 Web TS 测试未运行，尚未全量回归。

### 9.4 后续迭代建议

按第 4.2 节 Backlog 执行：先 P0 安全/数据恢复/Web 声明式 RikkaUI（R-10、R-11、R-01），再 P1 RikkaUI 残留（clip/mask/pattern/use、DataTable、模拟器同步与 P2）、日志 / saved state / OpenRouter / 悬浮窗 / proot 真机冒烟，P2 小修与 DB 索引及复核低风险残余；同时启动特性报告 Wave 1（P0-5→P0-2→P0-4→P0-1→P0-3），并为所有修复补齐生产入口测试、仪器测试与真实设备清单。建议尽快在 CI/本地补跑 Web TS 测试（`web-ui/tests/rich-content-parser.test.ts`、`pnpm test/typecheck/build`）、`androidTest` 仪器测试与真机冒烟；持续运行至目标时间后由主代理补录新增提交、测试与实验结果。

---

## 10. 交付物路径清单

### 最终与专题报告

- 最终交付报告（主副本）：`/home/ddwsgood/swarm-research/reports/FINAL-SWARM-REPORT.md`
- 最终交付报告（仓库内副本）：`docs/swarm-research-report-2026-12-28.md`（供 docs 提交；仓库文件使用相对路径，外部证据保留持久路径）
- 问题修订与根因修复指南：`/home/ddwsgood/swarm-research/reports/issues-and-remediation-final.md`（基线 `8cf5517b8`；请结合本报告第 4 节核对已修项）
- 产品特性建议最终版：`/home/ddwsgood/swarm-research/reports/feature-suggestions-final.md`
- Claude 流式渲染研究博文：`/home/ddwsgood/swarm-research/reports/anthropic-streaming-renderer-blog.md`
- Ollama/Exa 实验报告：`/home/ddwsgood/swarm-research/reports/experiments-ollama-rikkaui.md`
- Proot 5.1.107.105 移植说明：`/home/ddwsgood/swarm-research/reports/proot-upgrade-port.md`（worktree 提交 `28f61bcbc` 集成为 `43a2eb53f`）
- RikkaUI 首轮视觉验收：`/home/ddwsgood/swarm-research/reports/rikkaui-visual-acceptance.md`
- RikkaUI 最终视觉验收（HEAD `bd2b407e9`，全 89 例 + 104 变体）：`/home/ddwsgood/swarm-research/reports/rikkaui-visual-reacceptance.md`
- Claude 演示页首轮视觉验收：`/home/ddwsgood/swarm-research/reports/claude-demo-visual-acceptance.md`
- Claude 演示页视觉复验：`/home/ddwsgood/swarm-research/reports/claude-demo-visual-reacceptance.md`
- Claude 演示页最终定点复验：`/home/ddwsgood/swarm-research/reports/claude-demo-visual-reacceptance-final.md`
- 独立复核报告：`/home/ddwsgood/swarm-research/reports/review_db_round3.md`、`review_streaming_round2.md`、`review_rikkaui_components_fix.md`、`review_runtime_p2_p3.md`、`review_upstream_demo_final.md`、`review_rikkaui_visibility_svg_merge.md`
- 最终交付完整性审计：`/home/ddwsgood/swarm-research/reports/final-integrity-audit.md`
- 持久状态记录：`/home/ddwsgood/swarm-research/state.md`（最后更新 2026-12-28 17:20，落后于 HEAD；最新验证以本报告与落盘 XML/JSON 为准）
- 说明：`/home/ddwsgood/swarm-research/reports/llm_stream_audit.md` 当前不存在；流式治理证据见 `review_streaming_round2.md` 及上述报告。

### RikkaUI 模拟器、画廊与视觉证据

- 模拟器源码：`tools/rikkaui-simulator/`（`README.md`、`index.html`、`app.js`、`samples.js`、`verify.mjs`、`rikkaui-*.js`、`styles.css`；直接打开 `index.html` 即可离线使用）
- Node 验证结果：`/home/ddwsgood/swarm-research/reports/rikkaui-sim-verify.json`（及 `.stdout`；20:42 更新，`ok=true`、sanity 17/17、samples 89/89、coverage 60/60 + 74/74）
- 89 例画廊：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/index.html`（HEAD `bd2b407e9` 最终刷新；**直接双击用浏览器打开**，零 CDN/零网络，图片相对路径 `shots/`，可整目录分发）
- 逐例汇总：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/summary.json`
- 原始浏览器 runAll：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/browser-runall.json`
- 截图：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/shots/`（89 张 `393×852` 主截图）与 `shots/variants/`（104 张变体/展开截图）
- 巡检拼图/画廊截图：`/home/ddwsgood/swarm-research/reports/rikkaui-89-gallery/review/`（含 `gallery-verify.json`）
- 首轮视觉证据：`/home/ddwsgood/swarm-research/reports/rikkaui-visual/`

### Claude 演示与证据

- 演示 HTML（在仓库内）：`docs/claude-streaming-preview.html`（HEAD 含 `c665339b4`；**单文件零外链，直接用浏览器双击打开**）
- 首轮证据：`/home/ddwsgood/swarm-research/reports/claude-demo-visual/`（截图、`probe*.json/mjs`、`run2x.*`、`harness.mjs`）
- 复验证据：`/home/ddwsgood/swarm-research/reports/claude-demo-visual/reaccept/`
- 最终定点复验证据：`/home/ddwsgood/swarm-research/reports/claude-demo-visual/reaccept-final/`（截图、`fprobe_*.json`、探针脚本）

### 实验数据

- 目录：`/home/ddwsgood/swarm-research/experiments/ollama-rikkaui/`
- 文件：`artifacts/`（生成/旧方案/修复的 json+md）、`calls.jsonl`、`validation.json`、`analysis_summary.json`、`samples_diag.json`、`g5_diag.json`、`exa_search.json`、`rikkaui_system_prompt.txt`、`extract_prompt.py`、`run_ollama.py`、`dump_samples.mjs`、`validate.mjs`

### 代码提交与工作区状态

- 仓库：本仓库根目录（`rikkahub-bot`），分支 `feat/bot-architecture`，当前 HEAD `bd2b407e9`；跟踪引用 `origin/feat/bot-architecture` 为 `a871dbcae`，本地**领先 58 个提交，未 push**
- 工作区：仅 `llama-cpp/native/llama.cpp` 子模块原有 dirty（`git status --short` 仅 ` m llama-cpp/native/llama.cpp`）；无其他未提交源码或未跟踪文件
- 主要修复/功能提交见第 3 节表格（`a7a6bda8a`…`bd2b407e9` 等）；更早基线提交见 `issues-and-remediation-final.md` §1.1–1.2 与本报告 §3.2
- 保留的调研 worktree 位于 `/home/ddwsgood/swarm-research/worktrees/`（共 20 项元数据，其中 `/tmp/opencode/wt-db3` 位于临时目录，未清理；不作为 HEAD 内容计入）
