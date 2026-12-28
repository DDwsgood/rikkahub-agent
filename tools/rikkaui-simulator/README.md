# RikkaUI 离线模拟器（`tools/rikkaui-simulator`）

完全离线、浏览器直接打开、零 CDN / 零网络依赖的 RikkaUI 模拟器与 89 个实际 `.rikka-ui` 样例验收台。语义严格对齐当前仓库实现（`app/src/main/java/me/rerere/rikkahub/ui/components/rikkaui/` 与 `RikkaRichBlocks` / `IntelligentUi` 提示词语法），不修改主业务代码。

## 文件清单

| 文件 | 作用 |
| --- | --- |
| `index.html` | 模拟器页面入口（手机外壳、样例目录、源码编辑、诊断、稳定性、批量验收） |
| `styles.css` | 页面与模拟 RikkaUI 组件样式（含浅色/深色、手机视口外壳、screenshot/plain 模式） |
| `rikkaui-expr.js` | 沙箱表达式 Tokenizer/Parser/Evaluator、内置函数、排序、数值区间、数据桥（对齐 `RikkaUiExpr.kt` / `RikkaUiOrdering.kt` / `RikkaUiNumberRange.kt` / `RikkaUiDataBridge.kt`） |
| `rikkaui-parser.js` | 格式检测、流式安全解析器、AST、旧版 Layer 1 富块解析（对齐 `RikkaUiParser.kt` / `RichContentParser.kt`） |
| `rikkaui-checker.js` | 静态 Checker、repair 提示、纯文本投影、Flow/Tree/Sequence/Plot 模型、布局规划器（对齐 `RikkaUiChecker.kt` / `RikkaUiDiagrams.kt` / `RikkaUiPlot.kt` / `RikkaUiLayoutPlanner.kt`） |
| `rikkaui-surface.js` | 响应式 Surface、clock/query/timer、local/persist 作用域、Expansion 预算、样例引擎级运行器（对齐 `RikkaUiSurface.kt` / `RikkaUiExpansion.kt`） |
| `rikkaui-icons.js` | 离线图标注册表（名称归一化、别名、50 个彩色图标名称、Lucide 路径集） |
| `rikkaui-render.js` | 浏览器 DOM 渲染器（全部声明式组件、图表、SVG、Flow/Tree/Sequence/Plot、Media、旧版块、布局/NaN/挤压/一致性诊断） |
| `samples.js` | 89 个样例清单模块（编号/名称/分类/说明/预期结果/是否故意错误/覆盖标签/源码）与离线 mock 工件、mock 媒体引用 |
| `app.js` | 页面交互：样例筛选、源码编辑实时渲染、状态/事件/诊断/稳定性面板、批量验收与 JSON 报告、`window.__rikkaSim` API |
| `verify.mjs` | 纯 Node 无外部依赖的批量验证脚本（核心自测 + 89 样例期望/确定性/覆盖校验），输出机器可读 JSON |

## 如何打开

直接用桌面浏览器打开 `index.html`（`file://` 可运行，无需服务器、无需构建、无需网络）。

- 左侧目录：搜索 / 分类筛选；选中样例后中间手机视口实时渲染，左侧显示源码编辑与解析/诊断/Repair 提示，右侧显示状态、事件日志、布局/NaN/挤压/非法约束/重复渲染一致性与性能指标。
- 顶部工具栏：手机视口（393×852 默认，可切 360×800 / 412×915 / 430×932 / 360×640 或 URL `width` 自定义）、字体缩放、深色、RTL、流式模式。
- 编辑源码后 280ms 去抖实时解析/诊断/渲染；`应用源码` 会额外执行重复渲染一致性检查；`重置为样例` 还原。
- `运行全部样例` 打开离线验收面板：通过/预期错误/失败统计、逐样例 Checker/展开/布局/一致性/耗时/问题码、组件覆盖矩阵、语法覆盖矩阵、性能与稳定性指标，并支持复制 JSON 报告。

### 固定选择样例 / 截图工具（headless browser）用法

支持 URL 查询参数与 hash 选择样例，并支持仅显示手机的截图模式：

```
index.html?sample=S01
index.html?sample=S23&theme=dark&width=393&height=852&fontScale=1.15&rtl=0
index.html?sample=S50&screenshot=1
index.html#S57
index.html?sample=S01&screenshot=1&theme=light&width=393&height=852
```

支持参数：

- `sample=<ID>` 或 `id=<ID>` 或 hash `#<ID>`：选择样例（如 `S01`）。
- `theme=dark`：深色模式；`fontScale=1.15`：字体缩放；`rtl=1`：RTL。
- `streaming=1`：流式模式。
- `width=393&height=852`：自定义手机视口像素尺寸（内容宽度 = width - 32）。
- `screenshot=1`（或 `plain=1` / `embed=1`）：隐藏侧栏/编辑器/诊断栏，仅保留居中的固定手机外壳，禁用交互定时器，便于截图；`#phone-screen` 为 393×852 手机屏幕（无滚动条宽度损耗），`#phone-frame` 为含 12px 边框的手机外壳，`#phone-content` 为可滚动内容区（内容宽 361px = 393 - 32）。
- `batch=1`：打开页面后自动运行全部样例并打开验收面板（非 screenshot 模式）。

页面就绪后可访问 `window.__rikkaSim`：

- `window.__rikkaSim.ready`（布尔）
- `window.__rikkaSim.selectSample('S23')`
- `window.__rikkaSim.getSnapshot()`（当前样例源码、Checker 结果、布局分析、一致性、性能、状态）
- `window.__rikkaSim.runAll()`（返回完整浏览器验收报告对象）
- `window.__rikkaSim.getReport()`

页面同时会派发 `rikkasim-ready` 事件（`document.addEventListener('rikkasim-ready', ...)`）。

## 如何运行验证脚本

`verify.mjs` 为纯 Node 脚本（无任何 npm 依赖，只读本目录文件），由主代理统一执行：

```bash
node tools/rikkaui-simulator/verify.mjs
node tools/rikkaui-simulator/verify.mjs --out /tmp/rikkaui-verify-report.json
```

输出：stdout 为完整 JSON 报告；退出码 `0` 表示核心自测、manifest、全部样例期望/确定性/覆盖均通过，`1` 表示存在失败。报告包含：

- `manifest.errors`：样例清单结构校验；
- `sanity.tests[]`：与 Kotlin 单元测试对齐的核心语义自测（解析/检测/Checker/表达式/排序/数值区间/数据桥/图表模型/Plot/Flow/Sequence/布局规划/安全边界/扩展预算等）；
- `samples.summary`：总数、通过、失败、正常样例通过、故意错误样例通过、警告样例、确定性/期望失败、展开保护触发、耗时、组件/语法覆盖与缺失列表；
- `samples.items[]`：每个样例的 Checker 结果、问题码、期望失败原因、展开结果、确定性、耗时、组件；
- `samples.coverage.components[]` / `syntax[]`：逐项覆盖统计与命中样例。

> 浏览器侧的 DOM 布局溢出/NaN/竖向挤压/非法约束/重复渲染 DOM 一致性检查在页面“运行全部样例”与 `window.__rikkaSim.runAll()` 中执行；`verify.mjs` 覆盖引擎级语义、期望与确定性。

## 样例说明（89 个）

样例集中在 `samples.js`（`RikkaSim.Samples.samples`），每条包含 `id / name / category / description / expected / intentionalError / expect / tags / source`。分类与覆盖：

1. **基础与布局**（S01–S10）：card / box / row / grid / grid-item / title / text / badge / icon / divider / spacer / list / list-item / link / show / 导出固定。
2. **表达式与状态**（S11–S22）：state / derive / `{@const}` / `{#if}` / `{#each}` / else / define+slot+props / 模板字符串 / 方法 / 内置函数 / Sorting / 事件动作 / timer / query mock 工件。
3. **交互控件**（S23–S32）：Slider / Segmented / Button / Stepper / Toggle / TextInput / Collapsible / Tabs+Tab / Steps+Step / Flashcard / Quiz。
4. **数据与展示**（S33–S44）：MetricRow / Callout / Progress / Stat / Number / Chart 全类型 / DataTable 排序导出 / SourceList / Gauge / QRCode / CodeBlock / Skeleton / ArtifactRef / 持久化与 local scope / clock / 边界值。
5. **图表与可视化**（S45–S56）：Plot 函数/数据/极点/探针、SVG 基础形状/路径/文本/渐变/变换/事件/语义色/回退、Markdown+LaTeX+表格+代码围栏。
6. **流程图与媒体**（S57–S68）：Flow / Tree / layout=tree / 重复 ID 警告 / Sequence+自消息 / Media+image+ref+SearchImage / 旧版 kpi-grid/media-card/gallery/link-card/video-card / 旧版 HTML 围栏 / 声明式围栏 unwrap。
7. **诊断与稳定性**（S69–S89）：未闭合标签/表达式、非法枚举/重复/越界/step、未知组件/标签、原生 HTML/script/style/class、危险 URL、非法表达式/标签写入表达式、derive 环依赖、Segmented 初始值不匹配、clock 冲突、Flow/Sequence/Plot 结构错误、超限 64/128/4/1024 限制、展开预算保护、递归/原型/超长文本拦截、流式截断、解析降级与游离闭合块警告。

## 关键语义对齐与残余限制

已严格对齐当前代码的解析/表达式/Checker/Surface/Expansion/数据模型语义，包括：

- 解析器：大小写容错与模板重解析、`<svg>` 内保留原始标签名、LaTeX/货币/流式截断、`style/pre` 原文、`blocked-tag` 移除、旧版 Layer 1 块与旧版 HTML 围栏、外成对围栏自动 unwrap、`{#if}/{#each}/{:else}/{@const}`、属性模板插值、实体解码、coalesce 空白规则。
- Checker：全部诊断码与严重级别、repair 致命码、纯文本投影、URL 协议阻断、Flow/Tree/Sequence/Plot 结构与 limit 校验、数值范围/step/重复属性 last-write-wins、Segmented 初始状态不匹配、clock 名称冲突与上限、derive 循环依赖。
- 表达式与沙箱：自有解释器（无 `eval`/`Function`）、步数/递归/字符串/数组上限、禁键（constructor/prototype/__proto__）、数组可变方法仅事件处理器、动作授权按 origin 隔离（timer 仅允许 reset）、`PureArrow` 与 Plot 依赖快照、排序全序与稳定回退、数值区间防 NaN/溢出。
- Surface：state/derive 惰性缓存、clock 只读、query 默认值与 mock 解析、timer 收集与 40ms–60s 节流、local/segment/conversation/persist 作用域、reply data 64KB、intent 解析、Expansion 2048 预算与 80 层深度。

离线模拟与近似（不真实执行 Android 宿主能力）：

- 宿主桥动作（`open`、`copy`、`toast`、`reply`、`intent`、`tool('get_time_info')`、`exportCard`、固定/持久化）只记录模拟事件与 Toast，不启动真实 Intent/通知/导出文件/磁盘 KV。
- 图片/Media/SearchImage 不联网：直接 URL 显示离线占位框与域名，`ref` 使用 `samples.js` 的 mock 媒体引用（含标题/署名/比例），`SearchImage` 显示查询占位与 kind，不发生网络请求。
- QRCode 为确定性伪矩阵视觉占位（**不可实际扫码**）；LaTeX 使用内置轻量离线回退（隐藏 `$`/`\(` 定界符，支持上下标、`\frac`、`\sqrt` 与常用希腊字母/运算符，原 TeX 保留在 title/aria-label；未集成完整 KaTeX 排版引擎）；旧版 HTML Widget 仅展示源码沙箱预览，不执行 HTML/CSS/JS。
- 手机内容区保持隐藏占宽滚动条以固定内容宽度（393 → 361px，360 → 328px）；长内容通过底部渐变滚动提示与右侧诊断面板定位，不依赖占宽滚动条。交互控件命中高度按移动端 44px 设计。
- 图标库内置常用 Lucide 路径与 50 个彩色图标名称/配色；未逐一内嵌 Lucide 全部 1521 个路径，未收录名称按通用占位图标回退（不联网）。
- 手机外壳为固定像素视口模拟（393×852 等），不是 Android WebView/Compose 像素级渲染；字体使用系统字体栈，颜色/间距/圆角/玻璃质感按当前 Compose 代码尺寸与配色近似。
- 浏览器截图/视觉最终验收由独立视觉验收子代理执行；本目录仅提供可离线打开、可 URL 定位样例、可固定视口截图与可批量验证的模拟器与样例。

## 安全说明

- 模拟器不执行样例中的任意 HTML/JS；所有 Markdown/文本通过 DOM `textContent` 或受控节点构造，SVG 通过 `createElementNS` 构造，`<script>` 等被解析器移除，旧版 HTML 仅作为源码文本展示。
- 不引用任何外部脚本/字体/图片；页面可在无网络环境直接运行。
- 所有改动仅位于 `tools/rikkaui-simulator/`，不触碰主业务源码。
