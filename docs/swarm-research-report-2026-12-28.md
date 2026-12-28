# RikkaHub Bot Swarm 研究最终交付报告（2026-12-29 收尾版）

- **代码基线**：`/home/ddwsgood/src/rikkahub-bot`，分支 `feat/bot-architecture`，代码 HEAD `bd0d46d66`（2026-12-29 03:38 +08；本报告随后以 docs commit 提交，不 push），Room v36，versionName 2.6.1
- **分支/工作区状态**：本地分支相对 `origin/feat/bot-architecture` 领先 **198 个提交，全部未 push**；`git status --short` 仅保留既有 ` m llama-cpp/native/llama.cpp` 子模块改动，无其他未提交源码或未跟踪文件
- **报告更新时间**：2026-12-29 03:45 +08（收尾轮；已纳入截至该时刻的全部代码提交、独立复核、全量/定向测试与 Android 16 模拟器最终验收）
- **运行周期**：自 2026-12-28 12:08 +08 起持续运行；用户取消 24 小时限制后，再运行约 2 小时（约 02:33–04:33）进入收尾，只修 bug/回归、不再引入新功能
- **组织方式**：仅使用 `mirror` 子代理，并发上限 ≤3；累计 100+ 代理轮次。子代理禁止运行 Gradle/构建/测试/编译/adb（设备验证由唯一设备代理独占模拟器）；所有构建、JUnit、主机脚本自测与最终整合由主代理在 `/home/ddwsgood/src/rikkahub-bot` 串行执行；Gradle 统一 `--no-daemon --offline --no-parallel --max-workers=1`
- **密钥与隐私**：真实密钥仅由 `scripts/device-debug/push_config.py` 等在内存中从 `~/.env` 读取；报告、日志、设备诊断产物与聊天均未写入真实密钥；设备诊断产物目录 0700、文件 0600，并已脱敏扫描 0 命中

---

## 1. 结论摘要

1. **所有已发现的 P0/P1 级缺陷均已修复并完成独立复核或真机验证**：
   - 受限 scratch shell 的 `/proc/self/root|cwd|fd`、`/dev/fd` 魔链接逃逸 → PRoot 不再绑定宿主 `/proc,/sys,/dev`，改为任务私有 shadow + 仅安全设备 file-bind + 每次命令校验/重建 overlay；SELinux 拒绝打开 `/dev` 目录导致 exit 126 的回归通过固定 `/dev` NOFOLLOW lstat 校验修复，Android 16 实测 `SHELL_PROBE` 连续 3 次 `ok:true`。
   - 无 workspace pack 时的 scratch 契约：复用 READY workspace rootfs 的完整工具链（12/12 可用），`/etc` 最小安全合成副本、`/opt,/root,/home,/var,/run,/srv,/mnt,/media,/dev/shm,/tmp` 任务私有，`/workspace`/`/sdcard`/共享 app 目录 deny；生成型 overlay 文件、缺失嵌套目录、allowlist 副本、uv/fd shim 均可自愈且不跟随 symlink/不改外部目标。
   - 安全模式（R-11）：数据库只读快照/损坏 raw 导出、原始数据库与设置导出、zip/raw 导入校验链、超大设置字段清理（53 个字段、保留最近 3 份备份）、失败/取消 rollback 与敏感错误脱敏均实现；修复了“快照目标预创建必失败”“回退重写原库 sidecar”“取消遗留备份/缓存”等复核问题。
   - Telegram：token 校验脱敏/offset 指纹/去重、T2 实时授权与群聊白名单/出站边界、T3 分块/HTML/回调短 token/停服取消、P1 停服/approval-resume 竞态与 MAIN_BOT ownership/TOCTOU 均已修复；第二轮复核 PASS（仅余 P3，其中主要项已继续修复）。
   - Web 文件归属/删除保护/备份并发与 rollback、屏幕安全护栏与工具接入、debug 桥脱敏/setup 状态校验、R-11/R-15/R-17/R-21/R-22/R-23/R-24、R-16 TTS 浮层、R-18 复合索引、R-08 大表上限/分页均已完成。
2. **最终测试全绿**：app 定向 862 项、workspace 155 项、speech 53 项、ai 391 项、web-ui 49 项 + typecheck、RikkaUI 离线模拟器 89/89、主机脚本自测（含 probe 24 项）全部通过；Android 16 模拟器仪器测试 `DatabaseBackupTest` 10/10、`BackupManagerTest` 13/13、`Migration_35_36_Test` 1/1、`ImportedDatabaseReconcilerTest` 5/5、`SafeModeRecoveryInstrumentedTest` 5/5 全部通过。
3. **真机/模拟器验证完成**：真实 Ollama Cloud `gemma4:31b` + Exa 对话/搜索、流式、RikkaUI、MANUAL 审批/取消、模型切换、TTS 页面内浮层拖动/展开/收起/关闭、屏幕安全受保护应用/密码字段拦截、备份导出/无效导入、Web Server localhost 鉴权/限流、Debug 桥失败清理、无障碍真实状态与自动重连、debug OkHttp 日志脱敏、备份页标签修复均通过；无 FATAL/ANR、无真实密钥残留。
4. **明确未实施/待后续**：Web 端声明式 RikkaUI（R-01）与 artifact 展示、通知栏降级、Bot 身份/交流提示词修改（仅交付报告，等用户指示）、Telegram 跨重启 token→toolCallId 持久化映射等仍作为后续 backlog；详见第 7 节。

---

## 2. 最终验证矩阵

### 2.1 构建与单元测试（主代理统一执行）

| 范围 | 命令/测试 | 结果 |
| --- | --- | --- |
| App 定向回归（最终综合） | `:app:testDebugUnitTest`（Shell/RikkaUI/Telegram/R-11/Web/DB/屏幕/无障碍/debug 等 80+ 测试类） | **862 tests / 0 failure / 0 error** |
| 无障碍状态修正后 | `AccessibilityServiceStatusTest` | **11/11 通过** |
| Workspace 全量 | `:workspace:testDebugUnitTest` | **155/155 通过** |
| Speech 全量 | `:speech:testDebugUnitTest` | **53/53 通过** |
| AI 全量 | `:ai:testDebugUnitTest` | **391/391 通过** |
| Web UI | `pnpm --dir web-ui test` + `pnpm --dir web-ui typecheck` | **49/49 通过 + typecheck 通过** |
| 构建 | `:app:assembleDebug`、`:app:assembleDebugAndroidTest`、`compileDebugAndroidTestKotlin` | **成功**（最新 debug APK 03:42，测试 APK 03:42；Room 未改写 `36.json`） |
| RikkaUI 模拟器 | `node tools/rikkaui-simulator/verify.mjs` | **ok=true**：sanity 17/17、samples 89/89、覆盖 60/60 组件 + 74/74 语法 |
| 主机脚本自测 | `_selftest_redaction.py`、`test_debug_consistency.py`、`test_setup_device.sh`、`test_probe_shell.py`、`bash -n` | **全部通过**（writable=17 deny=6 escape=11 overlays=9 tools=12 actions=5；probe 24 tests OK） |

### 2.2 Android 模拟器最终验收（emulator-5554，Android 16 / API 36 / x86_64 / 1080×2400）

- **APK**：`app/build/outputs/apk/debug/app-universal-debug.apk`（HEAD `bd0d46d66` 03:42 构建）；仪器测试 APK 同时间构建。
- **受限 scratch / SHELL_PROBE（P0 闭验）**：`SHELL_PROBE` 连续 3 次 `ok:true`；`distro=alpine`、工具链 12/12（sh/bash/python3/node/git/rg/fd/jq/curl/ssh/zip/uv 版本正常）、`writableDirs 17/17`、`overlayBoundary.safe=true`（9 项）、`escapeBoundary.safe=true`（11 项）、`denyBoundary.safe=true`（`/workspace` 为 `empty_deny` + `writeCleanupByHost=true`，`/sdcard,/skills,/upload,/tool_outputs` 无级联 entries，host/workspace sentinel 不可见）、`tmpArtifact` 创建/导出/内容一致、`cleanupVerified=true`、无 exit 126 / 读 `/dev` 的 avc denied。
- **真实 scratch 任务**：`workspace_scratch_shell` 基线/工具链/DNS/HTTPS 通过；`/proc` 为空、`/proc/self/root|cwd|fd` 与 `/dev/fd` 不存在；`/etc` 合成安全副本、`/etc/shadow` 不可见、`/workspace`/`/sdcard` sentinel 不可读；`/var` 可写、`/tmp` 可写且 artifact 导出正常。
- **自愈实测**：`rm -rf /etc` 重建；`chmod 000 /etc`（自定义文件保留）、`chmod 000 /tmp`（`/tmp/keep.txt` 保留）、`chmod 000 /usr/local`、`chmod 000 /root` 恢复；`/etc/profile`、marker 的 chmod 000/symlink/非空目录破坏后自愈且外部目标不变；`.rikkahub-patched`/`hosts`/`resolv.conf`/`default` 破坏后自愈；cert.pem/services/apk repositories 重播种恢复；`/usr/local/bin/uv|fd` 恶意目录/symlink 被清理且外部目标不变；缺失 `/tmp/.cache`/`.runtime` 重建且 `/tmp` 文件保留。
- **R-18 迁移**：现有 v35 数据库升级到 **user_version=36**，`index_message_node_conversation_id_node_index` 存在、旧单列索引移除、既有会话/消息可读；`Migration_35_36_Test` 1/1、`ImportedDatabaseReconcilerTest` 5/5、`BackupManagerTest` 13/13、`SafeModeRecoveryInstrumentedTest` 5/5、`DatabaseBackupTest` **10/10**（修复测试夹具后最终复验），无 `database-file-snapshot-*` 临时残留。
- **真实模型与功能**：Ollama Cloud `gemma4:31b`（+ `glm-5.2` 切换）与 Exa 搜索 `modelOk/searchOk` 通过；普通对话、Exa 搜索引用、RikkaUI 进度卡片、MANUAL 审批（拒绝/批准/Allow Once）、任务取消、流式取消、收藏模型持久化、长文本渲染通过；TTS 页面内 `DraggableOverlay` 显示/拖动/展开/收起/关闭通过，FloatingX 已移除；屏幕安全拦截 `protected_app` 与 `protected_field/password_field` 通过且元数据不含屏幕文本。
- **Debug/无障碍/UI/Web/备份**：`STATUS.permissions` 新字段准确区分 enabled/systemBound/connected/responsive/crashed；`setup_device.sh --skip-install` 在 bound 时不误改，仪器测试后自动有界重连（2.94s）并保留 RustDesk；raw logcat OkHttp `Authorization: ***`，无真实 Bearer 泄漏；Backup UI 三段标签（Chats/Files/Settings）不溢出且勾选/导出正常；聊天备份导出/无效导入拒绝、Web Server localhost 401/登录/200/非法路径/限流、Debug 桥空/超大/非法 JSON/非对象/坏 workspace/禁止路径/缺失文件/deleteSource true/false/requestId/原子报告全部符合预期。
- **报告/产物**：`reports/device-verification-2026-12-29.md`（首轮）、`device-verification-2026-12-29-round2.md`（二轮）、`device-verification-2026-12-29-final.md`、`device-verification-2026-12-29-final-addendum.md`；产物目录 `/home/ddwsgood/swarm-research/device-debug/20261229-0102`、`20261229-0233-round2`、`20261229-0330-final`、`20261229-0330-final-addendum`；Python UI 工具已保存到 `device-debug/tools/`。

---

## 3. 本轮完成的主要修复与提交索引（自旧基线 `bd2b407e9` 起 140 个提交）

| 方向 | 关键提交 | 内容与状态 |
| --- | --- | --- |
| 屏幕安全护栏 | `d4773e4f5`、`746d45296`、`462b16d4b`、`79bc4a10a` | 统一 ScreenSafetyGuard、Telegram 截图流两道 fail-closed 检查、工具级接入、flagReportViewIds；测试通过 |
| Web 文件门控/备份/并发 | `16010c6da`、`9c7ef7a17`、`a860a24a4`、`da4d371ef`、`49b3f5da6`、`659552bcc` | Main Bot 文件归属/删除保护/上传并发与 NonCancellable rollback、ownership Mutex/备份规则、路径防枚举；Web 定向通过 |
| 无 pack scratch shell | `0afd5759c`、`ee6164006`、`1ed0f7f0e`、`1190012ca`、`1a86c1ccb`、`2700e5200`、`9e040c601`、`d9f878701`、`159109c7b`、`a3da21df3`、`f4c184301`、`9f6345d60`、`6319c7253`、`371c550c5` | 完整工具链复用、`/proc,/sys,/dev` shadow、FD-relative NOFOLLOW overlay、每次命令校验重建、`/dev` SELinux lstat 修复、自愈与 uv/fd 清理、SHELL_PROBE 语义修复；workspace 155 + 设备实测通过 |
| Telegram T1/T2/T3/P1/P3 | `f5be77f89`、`fdabc19bf`、`599a3a088`、`be5f21f56`、`deaccc4d8`、`3ff11cb96`、`a1ed40061`、`8e3815383`、`31aae8ff9`、`c86aa3140`、`f4373c827`、`43782b3c2`、`7a8a54333` | token/offset 脱敏、实时授权/群聊边界、出站与救援根限制、短 token 随机 nonce/TTL/retired、callback 授权与停服/审批恢复竞态、MAIN_BOT ownership/TOCTOU、clarify/停止/脱敏/文件名边界；两轮复核 PASS（剩 P3 已继续修） |
| Debug 桥与设备脚本 | `492cab964`、`46927fc8c`、`3a18601a2`、`1b6908aaf`、`078e8e35c`、`9a3e68aff`、`759f3011a`、`ae616d160`、`2da428943`、`371c550c5` | debug-only ADB bridge、脱敏/原子报告/setup 状态与回滚、appops/exit0 错误文本严格处理、安全源清理、probe/setup 工具；主机自测通过 |
| 安全模式/恢复 R-11 | `7253aa26a`、`9baaf079c`、`0a0130722`、`8a21743cd`、`6114beeee`、`b657b651d`、`171a4b594` | 私有副本 DB 快照（含 WAL）、raw 导出/导入校验、journal 导入拒绝、SAF 导入上限/取消清理、超大设置 53 字段清理与原文件备份保留 3 份、错误脱敏/本地化、取消不泄漏；设备仪器测试通过 |
| 数据库 R-18 | `b2b514faf`、`076bfd4a0` | `message_node(conversation_id,node_index)` 复合索引、v35→v36 迁移与 schema 36.json、备份恢复兼容、CI 加入迁移测试；设备实测 + 仪器 10/10/5/5/1 通过 |
| 上游 backlog 移植 | `774730d67`、`b739a8f7d`、`1b81468c8`、`1af832bca`、`a83c2fe5a`、`93aec015c`、`3afb2155f`、`26e831aba`、`efc365760`、`44c0ca560`、`f1d274f95`、`94e1045bf`、`e0df75c7b`、`9e98e6973` | 收藏去重/重排/服务端确认、保存状态大文本、CodeTextField、Realtime ASR stop、Web LaTeX 设置、OpenRouter limit_source/admission/错误消息 500 截断、Web 收藏乱序保护、ASR Stopping 保留、saved-state 守卫；ai/speech/app 测试通过 |
| 数据表 R-08 | `b4e1e84d4`、`c29f53ac3` | DataTable 500 行/20 列上限、首屏 100 行分页/显示更多、CSV 全量、Checker 静态/state 数组校验、模拟器 Checker 同步；119 RikkaUI 测试 + 模拟器 89/89 通过 |
| TTS/悬浮窗 R-16 | `939384310`、`310e60d17` | 移植自研 OverlayWindow/DraggableOverlay（无 GONE/RTL absoluteOffset），TTS 改用页面内 DraggableOverlay，移除 FloatingX 依赖（无残留引用）；设备 TTS 实测通过 |
| 无障碍与调试日志 | `fbc21ce70`、`271749c5c`、`fdc355833`、`bcaf6f9c4`、`bd0d46d66` | 真实 accessibility 连接/绑定/交互响应状态与 fail-closed、setup dumpsys 检测与仅重连 Rikka、debug OkHttp header/URL 脱敏、备份页三段标签不溢出；设备实测通过 |
| Shell/DB 最终修复 | `371c550c5`、`eaa3fca1b`、`bd0d46d66` | SHELL_PROBE 共享 denyDir 写测试不级联 + host cleanup 验证、DatabaseBackup 私有副本快照不触碰源 WAL/SHM、setup 重连有界轮询；设备最终复验通过 |

---

## 4. 持久报告与证据索引

- **最终报告**：`/home/ddwsgood/swarm-research/reports/FINAL-SWARM-REPORT.md` 与仓库副本 `docs/swarm-research-report-2026-12-28.md`
- **新增调研报告（仅报告，未改对应生产行为）**：
  - `reports/notification-research.md`（通知栏打扰评估与降级建议）
  - `reports/bot-identity-research.md`（Bot 身份/交流规范，**未修改提示词**，等用户审阅指示）
- **问题/特性/测试审计**：`issues-and-remediation-final.md`、`feature-suggestions-final.md`、`test-quality-audit.md`、`shell-env-without-workspace-pack.md`、`shell-env-review.md`、`proot-upgrade-port.md`
- **独立复核报告**：`review-shell-p0-debug-hardening.md`、`review-shell-p2p3-final.md`、`review-shell-p2p3-round2.md`、`review-shell-round3-final.md`、`review-telegram-final-fixes.md`、`review-telegram-final-fixes-round2.md`、`review-r11-debug-final.md`、`review-r11-debug-round2.md`、`review-final-bugfixes.md`、`review-latest-round2.md`、`review-upstream-backlog.md`、`review-screen-safety-web-files.md`、`review-debug-harness-test-hygiene.md` 等
- **设备验证**：`device-verification-2026-12-29.md`、`...-round2.md`、`...-final.md`、`...-final-addendum.md`；产物目录 `/home/ddwsgood/swarm-research/device-debug/20261229-*`；设备 Python UI 工具 `/home/ddwsgood/swarm-research/device-debug/tools/`
- **RikkaUI 视觉基线**：`reports/rikkaui-89-gallery/index.html`、`rikkaui-89-gallery/`（89 例主截图 + 变体/展开截图，基于 `bd2b407e9`；之后未改 RikkaUI 核心视觉组件，仅新增 DataTable 分页/上限与 Checker 预算，模拟器 verify 仍 89/89）
- **其他**：`review_db_round3.md`、`review_rikkaui_components_fix.md`、`review_rikkaui_visibility_svg_merge.md`、`review_runtime_p2_p3.md`、`review_streaming_round2.md`、`review_upstream_demo_final.md`、`final-integrity-audit.md` 等 48 份报告

---

## 5. 关键设计决策与安全约束

- **无 workspace pack 的 scratch shell 契约**：复用已 READY workspace rootfs 提供完整工具链；`/etc` 仅合成/白名单副本，`/workspace`/`/sdcard`/共享 app 目录映射到任务私有空 denyDir，`/proc,/sys,/dev` 不绑定宿主而为任务私有 shadow + 白名单设备 file-bind；每次命令 `ensurePreparedForLaunch` NOFOLLOW 校验/重建/重播种。共享 `/usr,/bin,/sbin,/lib,/lib64` 仍可写是已文档化残余（影响后续任务/workspace 工具链完整性），未做独立核心 rootfs。
- **设备调试接口仅 debug 源集**：固定 action、`android.permission.DUMP` 保护、无任意 shell/文件接口；配置导入失败也按 `deleteSource` 清理含密钥源文件并如实报告；主机采集默认不截屏、显式 opt-in 且 0600。
- **安全/隐私**：错误消息/日志白名单 code 化，不输出 JSON/异常原文片段；备份/安全模式导出不修改原库；debug OkHttp 日志脱敏；测试中 synthetic secret 验证。
- **流程纪律**：每方向独立本地 commit（不 push）；修复→无上下文独立复核→主代理整合测试；设备验证仅唯一设备代理使用模拟器，并复用其 Python UI 工具。

---

## 6. 残余风险与已知限制

1. **PRoot fake-root 语义**：guest 可在任务私有空 `denyDir` 中创建/读回自己的文件（但 guest `rm`/`ls` 受限、无法访问 host/workspace/rootfs 数据，layout cleanup 整体删除）；SHELL_PROBE 通过 host cleanup 验证接受该语义并给出诊断 warning。若需真正拒绝写入，需调整 PRoot fake-root 使用方式（影响面大）。
2. **共享系统目录可写**：`/usr,/bin,/sbin,/lib,/lib64` 共享可写，scratch 安装的包/修改可能影响同 workspace 后续任务；提示词/README/strings 已明确声明“勿修改”。
3. **`/dev/full` 占位**：Android SELinux 拒绝 `getattr /dev/full`，`TaskScratchShell` 跳过绑定并保留 0 字节普通占位文件，不提供 ENOSPC 语义；其余安全设备节点正常。
4. **性能/IO**：每命令多次 pinned NOFOLLOW 校验与 overlay 健康检查增加 IO 开销（未真机计时）；`RootfsPatcher`/`createFileSnapshot` fallback 在活跃 writer 下为 best-effort 跨文件复制；SafeMode 导出存在额外私有复制成本。
5. **R-08 DataTable**：已限制 500 行 × 20 列、首屏 100 行并可“显示更多”，CSV 导出全量；底层 `DataTable` 仍是非惰性两遍 `SubcomposeLayout`，显示到 500 行时仍有主线程成本；分页状态在父重组重置为 P3；新增 4 个 `rikka_ui_table_*` 字符串仅 en/zh。
6. **R-16 悬浮窗**：TTS 已改为页面内 `DraggableOverlay`（不再跨应用悬浮）；自研系统 `OverlayWindow` 已移植但 fork 当前无 `ChatFloatingWindows` 调用点；Android 10 真机未验证（模拟器为 API 36）。
7. **Telegram 残余 P3**：跨重启 `token→toolCallId` 持久化映射未实现（旧按钮提示过期；`/stop` 可对未 hydrate 空会话清理 persisted pending；若手机侧先 hydrate 无活动 Job 则 `/stop` 仍保守拒绝）；`BoundedMutexCache` 取到未锁之间的极端淘汰窗口；活跃回调 `!tool.isPending` 分支跨 chat 归属校验；畸形 URL（密码含 `/`）脱敏/元数据键边界。无 Telegram 真实 token 真机验证。
8. **R-11/安全模式残余**：raw fallback 归档为最佳努力原始拷贝（非一致性快照）；含 `rikka_hub-journal` 的 raw 归档导入被拒绝并提示外部恢复；SAF 权限撤销/取消/超大库（>128MiB）/旋转等真机边界仍需更多设备场景；真实损坏库恢复仅覆盖导出/导入/设置清理，未做完整端到端恢复演练。
9. **无障碍/调试日志残余**：`isInteractionResponsive()` 在窗口尚未建立瞬间可能短暂 false（按 fail-closed）；`setup_device.sh` dumpsys 解析依赖组件名/固定标签，OEM 格式差异会跳过并告警；DebugHttpLogRedactor 对非 OkHttp 畸形 URL（密码含 `/`）仍保守；`am force-stop` 在 Android 16 会清空 enabled_accessibility_services（已文档化与 setup 自动重连）。
10. **未实施 backlog（明确不在本轮收尾范围）**：
    - R-01 Web UI 声明式 RikkaUI 与 `<artifact>` 渲染/API（未实现，Web 仍为旧富块/旧 HTML iframe）
    - 通知栏打扰降级（仅报告，未实现）
    - Bot 身份/交流提示词修改（仅报告 `bot-identity-research.md`，**未改任何身份提示词**，等用户指示）
    - R-02 剩余 SVG clipPath/mask/pattern/use、R-09 模拟器 P2 打磨、R-26 若干低优先评估项
    - 仪器测试未全部纳入 CI（R-18 迁移已加入 workflow；本轮新增的 SafeMode/Backup/无障碍等仪器测试在设备上实跑通过，CI 全量 emulator workflow 未在本地跑）
    - 真机 OEM 差异（SELinux/accessibility/SQLite/SAF/Telegram Bot API）与 Android 10 兼容未验证

---

## 7. 交付状态

- **本地提交**：198 个提交位于 `feat/bot-architecture`（未 push）；工作区仅既有 `llama-cpp/native/llama.cpp` 子模块脏状态；`docs/swarm-research-report-2026-12-28.md` 与本报告同步提交为 docs commit。
- **设备状态**：`emulator-5554` 上 debug 应用仍运行，配置（Ollama `gemma4:31b` + Exa）与 Alpine workspace 12/12 工具链保留；setup 状态文件 `/home/ddwsgood/swarm-research/device-debug/device-state/setup-emulator-5554.state` 保留；synthetic 测试包/临时文件已清理；accessibility/notification listener 与 RustDesk 保留。
- **收尾判断**：无未闭合 P0/P1 生产缺陷；核心功能、安全边界、数据恢复、迁移与真机关键路径均通过验证；剩余均为已记录的 P3/低风险边界与明确未实施 backlog。
