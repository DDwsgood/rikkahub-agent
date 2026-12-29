/* RikkaUI offline simulator — 89 real `.rikka-ui` samples with metadata, expectations and tags.
 * Loaded directly by index.html (classic script) and by verify.mjs (CommonJS).
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const raw = String.raw;
  const BT = '\u0060';
  const DL = '$';
  const FENCE = BT + BT + BT;

  const mockArtifacts = {
    art_sales_csv: {
      content: 'month,rev,cost\n2026-01,120.5,80\n2026-02,150,90\n2026-03,170,95',
      format: 'csv',
      title: '销售数据 CSV',
      description: '月度收入与成本 mock CSV 工件',
      mimeType: 'text/csv',
      type: 'csv',
    },
    art_cities_json: {
      content: '[{"city":"杭州","temp":22},{"city":"上海","temp":24},{"city":"北京","temp":18}]',
      format: 'json',
      title: '城市气温 JSON',
      description: '离线 mock JSON 工件',
      mimeType: 'application/json',
      type: 'json',
    },
    art_report_ui: {
      content: '<card><title>RikkaUI 报告</title><text>离线 mock 工件内容</text></card>',
      format: 'text',
      title: 'RikkaUI 报告',
      description: '声明式 RikkaUI mock 工件',
      mimeType: 'text/x-rikka-ui',
      type: 'rikka_ui',
    },
  };

  const mockMediaRefs = {
    img_abc: {
      url: 'https://example.org/img_abc.jpg',
      title: '示例引用图片',
      page: 'https://example.org/page',
      width: 800,
      height: 1200,
      entity: 'Q000',
      author: '示例作者',
      license: 'CC BY-SA 4.0',
      licenseUrl: 'https://creativecommons.org/licenses/by-sa/4.0/',
      originalWidth: 800,
      originalHeight: 1200,
    },
  };

  const COVERAGE_COMPONENTS = [
    'box', 'row', 'grid', 'grid-item', 'card', 'text', 'title', 'badge', 'icon',
    'divider', 'spacer', 'image', 'link', 'list', 'list-item',
    'state', 'derive', 'define', 'style', 'query', 'timer', 'slot',
    'Slider', 'Segmented', 'Button', 'Stepper', 'Toggle', 'MetricRow', 'Callout',
    'Progress', 'SearchImage', 'SourceList', 'Collapsible', 'Tabs', 'Tab',
    'TextInput', 'Steps', 'Step', 'Flashcard', 'Quiz',
    'Chart', 'Stat', 'Number', 'Skeleton', 'CodeBlock', 'DataTable',
    'QRCode', 'Gauge', 'Flow', 'Tree', 'Sequence', 'Plot', 'Media',
    'svg', 'artifact', 'kpi-grid', 'media-card', 'gallery', 'link-card', 'video-card',
  ];
  const COVERAGE_SYNTAX = [
    'expr', 'state', 'derive', '@const', 'if', 'each', 'else', 'define', 'slot',
    'template', 'props', 'show', 'bind', 'handler', 'template-string', 'methods',
    'builtins', 'sortBy', 'ordering', 'query-artifact', 'clock', 'timer', 'persist',
    'local-scope', 'conversation-scope', 'reply', 'intent', 'toast', 'copy', 'open',
    'exportCard', 'reset', 'host-simulation', 'svg-gradient', 'svg-transform',
    'svg-event', 'svg-text', 'markdown', 'latex', 'table', 'fenced-code', 'citation',
    'legacy-html', 'fenced-unwrap', 'streaming', 'repair', 'checker', 'blocked-html',
    'blocked-style', 'blocked-url', 'unknown-tag', 'unknown-component', 'unclosed-element',
    'unclosed-tag', 'bad-expression', 'tags-in-expression', 'circular-derive',
    'invalid-range', 'invalid-step', 'value-out-of-range', 'missing-prop', 'wrong-type',
    'bad-handler', 'duplicate-name', 'unknown-value', 'unexpected-children', 'too-many',
    'stray-close', 'unknown-block', 'expansion-budget', 'recursion-guard',
    'prototype-safety', 'repeat-limit', 'parser-degradation',
  ];

  const samples = [
    {
      id: 'S01', name: '基础卡片与文本排版', category: '基础与布局',
      description: 'card + title + text + divider + 表达式数字格式化。',
      expected: '通过：渲染玻璃卡片、标题、说明文字与分隔线。',
      intentionalError: false, tags: ['card', 'title', 'text', 'divider', 'expr'],
      expect: { checkOk: true },
      source: raw`<card padding={3} gap={2} variant="default">
  <title level={3} size="md">基础卡片</title>
  <text size="sm" color="muted">说明文本与布局基线</text>
  <divider />
  <text tabular weight="semibold">{1234.5}</text>
</card>`,
    },
    {
      id: 'S02', name: '行布局、Spacer 与徽章', category: '基础与布局',
      description: 'row justify/align、嵌套 row、icon、badge、title。',
      expected: '通过：两端对齐标题与推荐徽章，无挤压。',
      intentionalError: false, tags: ['card', 'row', 'spacer', 'icon', 'badge', 'title'],
      expect: { checkOk: true },
      source: raw`<card>
  <row justify="between" align="center">
    <row gap={2} align="center">
      <icon name="sparkles" size="lg" />
      <title level={4} size="sm">月度计划</title>
    </row>
    <badge color="accent" variant="soft" icon="star">推荐</badge>
  </row>
  <text size="sm" color="muted">左侧标题与右侧徽章在窄屏保持可读。</text>
</card>`,
    },
    {
      id: 'S03', name: '两列网格 KPI 与跨列项', category: '基础与布局',
      description: 'grid columns/minColumnWidth、card、grid-item span=2、MetricRow、Callout。',
      expected: '通过：窄屏自动计算列数，跨列项占满整行。',
      intentionalError: false, tags: ['grid', 'card', 'MetricRow', 'grid-item', 'Callout'],
      expect: { checkOk: true },
      source: raw`<grid columns={2} minColumnWidth={155} gap={2}>
  <card variant="muted" padding={2}>
    <MetricRow label="速度" value="582 格/秒" icon="rocket" tone="accent" />
  </card>
  <card variant="outline" padding={2}>
    <MetricRow label="精度" value="98%" icon="target" tone="success" />
  </card>
  <grid-item span={2}>
    <Callout tone="info" title="跨列摘要">两列 KPI 下方放置全宽说明。</Callout>
  </grid-item>
</grid>`,
    },
    {
      id: 'S04', name: 'Box 背景、边框与方向', category: '基础与布局',
      description: 'box background/radius/border/padding/gap/direction/wrap。',
      expected: '通过：surface/muted 背景与行方向布局正确。',
      intentionalError: false, tags: ['box', 'text', 'row'],
      expect: { checkOk: true },
      source: raw`<box background="surface" border radius="lg" padding={2} gap={2}>
  <box background="muted" radius="md" padding={1}>
    <text>muted 子区块</text>
  </box>
  <box direction="row" justify="between" wrap gap={2}>
    <text>左列 A</text>
    <text>右列 B</text>
  </box>
</box>`,
    },
    {
      id: 'S05', name: '标题与文本样式全量', category: '基础与布局',
      description: 'title level/size/weight/color/tabular，text size/weight/color/align/italic/mono/strike/truncate。',
      expected: '通过：文本样式与截断属性全部应用。',
      intentionalError: false, tags: ['title', 'text', 'card'],
      expect: { checkOk: true },
      source: raw`<card>
  <title level={2} size="xl" weight="bold" color="accent" tabular>标题样式</title>
  <text size="lg" weight="semibold" color="success" align="center" italic mono strike truncate tabular>文本样式</text>
  <text size="xs" color="muted" align="right">小字说明</text>
</card>`,
    },
    {
      id: 'S06', name: 'Badge 变体与彩色图标别名', category: '基础与布局',
      description: 'badge soft/solid/outline/color/tone，icon size/variant/color，别名 lucide:sun、partly-cloudy。',
      expected: '通过：多种徽章与 50 个彩色图标中的 sun/cloud-sun 正确渲染。',
      intentionalError: false, tags: ['badge', 'icon', 'color-icon', 'card', 'row'],
      expect: { checkOk: true },
      source: raw`<card>
  <row gap={2} wrap>
    <badge color="success" variant="solid" icon="circle-check">完成</badge>
    <badge color="warning" variant="outline">警告</badge>
    <badge color="danger" variant="soft" icon="flame">危险</badge>
    <badge tone="accent" variant="soft">Tone</badge>
    <icon name="lucide:sun" size="2xl" color="warning" />
    <icon name="partly-cloudy" size="3xl" variant="color" />
  </row>
</card>`,
    },
    {
      id: 'S07', name: 'List 三种标记风格', category: '基础与布局',
      description: 'list marker=number/check/none/bullet，list-item icon。',
      expected: '通过：序号、对勾、圆点与无标记列表正常显示。',
      intentionalError: false, tags: ['list', 'list-item', 'icon', 'card'],
      expect: { checkOk: true },
      source: raw`<card>
  <list marker="number" gap={2}>
    <list-item icon="check">带图标项</list-item>
    <list-item>第二项</list-item>
  </list>
  <list marker="check">
    <list-item>已完成任务</list-item>
  </list>
  <list marker="none">
    <list-item>无标记条目</list-item>
  </list>
</card>`,
    },
    {
      id: 'S08', name: '链接、转义与 Markdown 引用', category: '基础与布局',
      description: 'link href、转义美元符号、行内代码与引用语法。',
      expected: '通过：链接可点击模拟，Markdown 代码与引用芯片渲染。',
      intentionalError: false, tags: ['card', 'link', 'text', 'markdown', 'citation'],
      expect: { checkOk: true },
      source: [
        '<card>',
        '  <link href="https://example.com/docs">文档链接</link>',
        '  <text>价格 $19 的说明</text>',
        '</card>',
        '**Markdown** 加粗与 ' + BT + 'code' + BT + ' 行内代码。',
        '来源：[citation,example.com](abc123)',
      ].join('\n'),
    },
    {
      id: 'S09', name: '可交互卡片、导出与固定', category: '基础与布局',
      description: 'card exportable/pinnable/on:click，Button reset()，状态计数。',
      expected: '通过：点击卡片计数，导出/固定按钮显示并记录模拟事件。',
      intentionalError: false, tags: ['state', 'card', 'title', 'text', 'Button', 'reset', 'exportCard', 'handler'],
      expect: { checkOk: true },
      source: raw`<state count={0} />
<card padding={3} variant="default" exportable pinnable on:click={count = count + 1}>
  <title level={4} size="md">可交互卡片</title>
  <text>点击次数：{count}</text>
  <Button variant="soft" on:click={reset('count')}>重置计数</Button>
</card>`,
    },
    {
      id: 'S10', name: 'Divider、Spacer 与 show 条件可见性', category: '基础与布局',
      description: 'divider vertical/spacing，spacer 撑开，show={false}/show={true}。',
      expected: '通过：隐藏文本不渲染，分隔线与占位正确。',
      intentionalError: false, tags: ['card', 'row', 'spacer', 'divider', 'text', 'show'],
      expect: { checkOk: true },
      source: raw`<card>
  <row>
    <text>A</text>
    <spacer />
    <text>B</text>
  </row>
  <divider vertical />
  <divider spacing={3} />
  <text show={false}>隐藏文本不应显示</text>
  <text show={true}>显示文本</text>
</card>`,
    },

    {
      id: 'S11', name: 'state/derive 基础计算', category: '表达式与状态',
      description: 'state 字面量、derive round/sum/map 箭头函数、MetricRow 插值。',
      expected: '通过：flour=300、total=60 正确计算并显示。',
      intentionalError: false, tags: ['state', 'derive', 'MetricRow', 'card', 'title', 'builtins', 'methods', 'expr'],
      expect: { checkOk: true },
      source: raw`<state servings={4} items={[1, 2, 3]} />
<derive flour={round(servings * 75)} total={sum(items.map((x) => x * 10))} />
<card>
  <title level={4} size="md">面团计算器</title>
  <MetricRow label="面粉" value="{flour} g" icon="wheat" />
  <MetricRow label="总计" value="{total}" icon="bar-chart" />
</card>`,
    },
    {
      id: 'S12', name: '内置格式化与数学助手', category: '表达式与状态',
      description: 'percent/currency/compact/signed/plural/round/clamp/lerp/range。',
      expected: '通过：百分比、货币千分位、K 缩写与 range 数组格式正确。',
      intentionalError: false, tags: ['state', 'derive', 'MetricRow', 'card', 'text', 'builtins', 'expr'],
      expect: { checkOk: true },
      source: raw`<state v={0.654} n={12345.67} neg={-3} />
<derive p={percent(v, 1)} c={currency(n, "¥")} k={compact(n)} s={signed(neg)} pl={plural(2, "item", "items")} r={round(12.3456, 2)} cl={clamp(150, 0, 100)} lr={lerp(0, 100, 0.25)} rng={range(1, 5)} />
<card>
  <MetricRow label="percent" value="{p}" />
  <MetricRow label="currency" value="{c}" />
  <MetricRow label="compact" value="{k}" />
  <text>{s} / {pl} / {r} / {cl} / {lr} / {rng.join(",")}</text>
</card>`,
    },
    {
      id: 'S13', name: '运算符、模板字符串与排序方法', category: '表达式与状态',
      description: '模板字符串、三元/逻辑运算、sortBy/sumBy/unique/toggle/without。',
      expected: '通过：模板字符串插值与数组助手输出正确。',
      intentionalError: false, tags: ['state', 'derive', 'card', 'text', 'template-string', 'sortBy', 'ordering', 'methods', 'expr'],
      expect: { checkOk: true },
      source: [
        '<state name="Rikka" items={[{n:"b",v:2},{n:"a",v:1}]} />',
        '<derive msg={' + BT + 'Hello ' + DL + '{name}!' + BT + '} sorted={sortBy(items, "v")} total={sumBy(items, "v")} uniq={unique([1,2,2,3])} t={toggle([1,2], 3)} w={without([1,2,3], 2)} />',
        '<card>',
        '  <text>{msg}</text>',
        '  <text>{sorted.map((i) => i.n).join("-")}</text>',
        '  <text>{total} / {uniq.length} / {t.join(",")} / {w.join(",")}</text>',
        '</card>',
      ].join('\n'),
    },
    {
      id: 'S14', name: 'if / else if / else 分支', category: '表达式与状态',
      description: '{#if} 多分支与比较运算。',
      expected: '通过：score=85 命中第二分支显示 B 徽章。',
      intentionalError: false, tags: ['state', 'card', 'if', 'else', 'badge', 'expr'],
      expect: { checkOk: true },
      source: raw`<state score={85} />
<card>
  {#if score >= 90}
    <badge color="success">A</badge>
  {:else if score >= 80}
    <badge color="accent">B</badge>
  {:else}
    <badge color="warning">C</badge>
  {/if}
</card>`,
    },
    {
      id: 'S15', name: 'each 循环与 else 空态', category: '表达式与状态',
      description: '{#each items as item, i} 与 {:else} 空列表回退。',
      expected: '通过：循环渲染两项，空列表渲染回退项。',
      intentionalError: false, tags: ['state', 'card', 'each', 'else', 'row', 'text', 'badge', 'list', 'list-item'],
      expect: { checkOk: true },
      source: raw`<state items={["A", "B"]} empty={[]} />
<card>
  {#each items as item, i}
    <row justify="between">
      <text>{i + 1}. {item}</text>
      <badge>#{i}</badge>
    </row>
  {:else}
    <text>暂无数据</text>
  {/each}
  <list marker="bullet">
    {#each empty as x}
      <list-item>{x}</list-item>
    {:else}
      <list-item>空列表回退</list-item>
    {/each}
  </list>
</card>`,
    },
    {
      id: 'S16', name: 'each 对象/数组解构与双向绑定', category: '表达式与状态',
      description: '{#each items as { title, done }} 与 {#each pairs as [x, y]} 的 Alias 绑定。',
      expected: '通过：Toggle/Stepper 初始化正确，绑定写回源数组。',
      intentionalError: false, tags: ['state', 'each', 'pattern-object', 'pattern-array', 'Toggle', 'Stepper', 'card', 'bind'],
      expect: { checkOk: true },
      source: raw`<state items={[{ title: "Task 1", done: false }, { title: "Task 2", done: true }]} pairs={[[10, 20]]} />
<card>
  {#each items as { title, done }}
    <Toggle label={title} bind:checked={done} />
  {/each}
  {#each pairs as [x, y]}
    <Stepper label="X" bind:value={x} />
  {/each}
</card>`,
    },
    {
      id: 'S17', name: '@const 与词法作用域', category: '表达式与状态',
      description: '{@const doubled = base * 2} 供后续表达式使用。',
      expected: '通过：base=2、doubled=4。',
      intentionalError: false, tags: ['state', 'card', '@const', 'text', 'expr'],
      expect: { checkOk: true },
      source: raw`<state base={2} />
<card>
  {@const doubled = base * 2}
  <text>base={base}, doubled={doubled}</text>
</card>`,
    },
    {
      id: 'S18', name: 'define 模板、props 与 slot', category: '表达式与状态',
      description: 'define name/props、slot 调用方作用域、循环内复用模板。',
      expected: '通过：两个 Panel 实例分别渲染 caller 作用域内容。',
      intentionalError: false, tags: ['state', 'define', 'slot', 'props', 'template', 'each', 'card', 'title', 'badge', 'text'],
      expect: { checkOk: true },
      source: raw`<state count={2} />
<define name="Panel" props="title, badge?">
  <card padding={2}>
    <row justify="between">
      <title level={4} size="sm">{title}</title>
      <badge>{badge}</badge>
    </row>
    <slot />
  </card>
</define>
{#each count as i}
  <Panel title="项目" badge={i}>
    <text>内容 {i}</text>
  </Panel>
{/each}`,
    },
    {
      id: 'S19', name: 'show 动态可见性', category: '表达式与状态',
      description: 'show 表达式与动态 color 属性，Button 切换状态。',
      expected: '通过：徽章与隐藏文本随 open 切换。',
      intentionalError: false, tags: ['state', 'card', 'badge', 'text', 'Button', 'show', 'handler'],
      expect: { checkOk: true },
      source: raw`<state open={true} color="accent" />
<card>
  <badge color={color} show={open}>可见徽章</badge>
  <text show={!open}>隐藏文本</text>
  <Button on:click={open = !open}>切换可见性</Button>
</card>`,
    },
    {
      id: 'S20', name: '宿主桥动作（离线模拟）', category: '表达式与状态',
      description: 'toast/copy/reply(intent)/intent/open/exportCard 动作与事件日志；不真实执行宿主能力。',
      expected: '通过：动作被安全拦截并记录为模拟事件/Toast。',
      intentionalError: false, tags: ['state', 'card', 'Button', 'toast', 'copy', 'reply', 'intent', 'open', 'exportCard', 'handler', 'host-simulation'],
      expect: { checkOk: true },
      source: raw`<state n={3} />
<card exportable>
  <Button on:click={toast("保存成功"); copy("Rikka")}>复制并提示</Button>
  <Button on:click={reply("Review my choices", { data: { n: n } })}>生成草稿</Button>
  <Button on:click={intent("timer", { seconds: 1500, title: "Focus" })}>计时器</Button>
  <Button on:click={open("https://example.com")}>打开链接</Button>
  <Button on:click={exportCard("png")}>导出卡片</Button>
</card>`,
    },
    {
      id: 'S21', name: '受控 timer 与状态更新', category: '表达式与状态',
      description: 'timer interval/running/maxTicks/on:tick，状态控制播放与归零。',
      expected: '通过：timer 声明被收集，交互模式按节流间隔 tick。',
      intentionalError: false, tags: ['state', 'timer', 'card', 'title', 'MetricRow', 'Button', 'handler'],
      expect: { checkOk: true },
      source: raw`<state playing={true} step={0} />
<timer interval={500} running={playing} maxTicks={60} on:tick={step = (step + 1) % 60} />
<card>
  <title level={4} size="md">计时器</title>
  <MetricRow label="Step" value="{step}" />
  <Button on:click={playing = !playing}>{playing ? "暂停" : "继续"}</Button>
  <Button on:click={step = 0}>归零</Button>
</card>`,
    },
    {
      id: 'S22', name: 'query mock 工件 + DataTable/Chart', category: '表达式与状态',
      description: 'query artifact format=csv/json 加载离线 mock 数据并驱动表格与图表。',
      expected: '通过：CSV/JSON 解析出 rows/cities，表格可排序、柱状图渲染。',
      intentionalError: false, tags: ['query', 'query-artifact', 'query-mock', 'DataTable', 'Chart', 'text', 'card', 'state'],
      expect: { checkOk: true },
      source: raw`<query artifact="art_sales_csv" format="csv" into="rows" />
<query artifact="art_cities_json" format="json" into="cities" />
<state selected="all" />
<card>
  <DataTable data={rows} columns={[{ key: "month", label: "月份" }, { key: "rev", label: "收入" }]} sortable exportable />
  <text>城市数：{cities.length}</text>
  <Chart type="bar" data={cities} x="city" y="temp" unit="°C" />
</card>`,
    },

    {
      id: 'S23', name: 'Slider 滑块与 marks', category: '交互控件',
      description: 'Slider min/max/step/unit/marks/bind:value 与派生等级。',
      expected: '通过：滑块当前值 45，点击 marks 可更新状态。',
      intentionalError: false, tags: ['state', 'derive', 'card', 'Slider', 'MetricRow', 'bind'],
      expect: { checkOk: true },
      source: raw`<state level={45} />
<derive mood={level > 70 ? "high" : level > 30 ? "mid" : "low"} />
<card>
  <Slider label="强度" min={0} max={100} step={5} unit="%" bind:value={level} marks={[{ value: 0, label: "Min" }, { value: 50, label: "Mid" }, { value: 100, label: "Max" }]} />
  <MetricRow label="等级" value="{mood}" />
</card>`,
    },
    {
      id: 'S24', name: 'Segmented 分段切换', category: '交互控件',
      description: 'Segmented options/bind:value/block/size，初始状态匹配选项。',
      expected: '通过：°C/°F 切换并更新温度值。',
      intentionalError: false, tags: ['state', 'derive', 'card', 'Segmented', 'MetricRow', 'bind'],
      expect: { checkOk: true },
      source: raw`<state unit="C" />
<derive temp={unit === "C" ? 20 : 68} />
<card>
  <Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} block size="md" />
  <MetricRow label="温度" value="{temp}°{unit}" icon="thermometer" tone="info" />
</card>`,
    },
    {
      id: 'S25', name: 'Button 变体、颜色与禁用态', category: '交互控件',
      description: 'Button solid/outline/soft/ghost、tone、icon、disabled、block、size。',
      expected: '通过：五种按钮样式与点击计数正常。',
      intentionalError: false, tags: ['state', 'card', 'row', 'Button', 'text', 'handler'],
      expect: { checkOk: true },
      source: raw`<state clicks={0} />
<card>
  <row gap={2} wrap>
    <Button variant="solid" tone="accent" on:click={clicks = clicks + 1}>主要</Button>
    <Button variant="outline" tone="default" icon="check" on:click={clicks = clicks + 1}>描边</Button>
    <Button variant="soft" tone="success" on:click={clicks = clicks + 1}>柔和</Button>
    <Button variant="ghost" tone="danger" disabled>禁用</Button>
    <Button size="sm" block on:click={clicks = clicks + 1}>小按钮</Button>
  </row>
  <text align="center">点击：{clicks}</text>
</card>`,
    },
    {
      id: 'S26', name: 'Stepper 多范围与小数步长', category: '交互控件',
      description: 'Stepper min/max/step/unit/bind:value，负数范围与小数步长。',
      expected: '通过：加减按钮按范围与步长夹取。',
      intentionalError: false, tags: ['state', 'card', 'Stepper', 'bind'],
      expect: { checkOk: true },
      source: raw`<state a={1} n={10} />
<card>
  <Stepper label="份数" min={1} max={12} bind:value={a} unit="份" />
  <Stepper label="负数范围" min={-5} max={5} bind:value={n} />
  <Stepper label="小数步长" value={1.5} min={0} max={5} step={0.5} />
</card>`,
    },
    {
      id: 'S27', name: 'Toggle 开关与 $value 事件', category: '交互控件',
      description: 'Toggle label/description/bind:checked 与 on:change 的 $value。',
      expected: '通过：开关切换并更新状态文案。',
      intentionalError: false, tags: ['state', 'card', 'Toggle', 'text', 'bind', 'handler'],
      expect: { checkOk: true },
      source: raw`<state notify={true} dark={false} />
<card>
  <Toggle label="通知" description="接收推送提醒" bind:checked={notify} />
  <Toggle label="深色跟随" checked={dark} on:change={dark = $value} />
  <text>{notify ? "通知已开启" : "通知已关闭"}</text>
</card>`,
    },
    {
      id: 'S28', name: 'TextInput 文本/数字/搜索', category: '交互控件',
      description: 'TextInput type/text/number/search、prefix/suffix/placeholder/bind:value。',
      expected: '通过：三种输入框渲染，数字过滤规则生效。',
      intentionalError: false, tags: ['state', 'card', 'TextInput', 'text', 'bind'],
      expect: { checkOk: true },
      source: raw`<state name="Rikka" amount={12.5} q="" />
<card>
  <TextInput label="名称" type="text" bind:value={name} placeholder="输入名称" />
  <TextInput label="金额" type="number" prefix="¥" suffix="k" bind:value={amount} />
  <TextInput label="搜索" type="search" bind:value={q} />
  <text>{name} · {amount} · {q || "无搜索"}</text>
</card>`,
    },
    {
      id: 'S29', name: 'Collapsible 渐进披露', category: '交互控件',
      description: 'Collapsible title/badge/icon/defaultOpen，折叠内容。',
      expected: '通过：默认折叠，点击展开显示内部列表。',
      intentionalError: false, tags: ['card', 'Collapsible', 'text', 'list', 'list-item'],
      expect: { checkOk: true },
      source: raw`<card>
  <Collapsible title="详细推导" badge="3 项" icon="book-open" defaultOpen={false}>
    <text>推导内容第一段。</text>
    <list marker="number">
      <list-item>步骤一</list-item>
      <list-item>步骤二</list-item>
    </list>
  </Collapsible>
</card>`,
    },
    {
      id: 'S30', name: 'Tabs 与 Tab 切换', category: '交互控件',
      description: 'Tabs bind:value、Tab value/label/icon/badge 与内容区。',
      expected: '通过：三标签横向滚动，默认选中 Day 1。',
      intentionalError: false, tags: ['state', 'card', 'Tabs', 'Tab', 'text', 'bind'],
      expect: { checkOk: true },
      source: raw`<state day="d1" />
<card>
  <Tabs bind:value={day}>
    <Tab value="d1" label="Day 1" icon="plane">抵达上海</Tab>
    <Tab value="d2" label="Day 2" icon="compass" badge="2">外滩漫步</Tab>
    <Tab value="d3" label="Day 3" icon="leaf" badge="新">公园</Tab>
  </Tabs>
  <text>当前选择：{day}</text>
</card>`,
    },
    {
      id: 'S31', name: 'Steps / Step 状态时间线', category: '交互控件',
      description: 'Steps/Step status=done/active/pending/warn/error、time、icon、children。',
      expected: '通过：五种状态时间线节点与连接线正确。',
      intentionalError: false, tags: ['card', 'Steps', 'Step'],
      expect: { checkOk: true },
      source: raw`<card>
  <Steps>
    <Step title="探测环境" status="done" time="0.4s">环境检查完成。</Step>
    <Step title="生成报表" status="active" time="1.2s">正在处理数据。</Step>
    <Step title="待确认" status="pending" time="—" />
    <Step title="风险提示" status="warn" time="0.1s">注意越界。</Step>
    <Step title="失败重试" status="error" icon="rotate-ccw" time="0.2s">已重试。</Step>
  </Steps>
</card>`,
    },
    {
      id: 'S32', name: 'Flashcard 与 Quiz', category: '交互控件',
      description: 'Flashcard front/back/hint/tag，Quiz 字符串/对象选项与 answer。',
      expected: '通过：可翻转卡片与两道答题卡渲染，点击后显示判定。',
      intentionalError: false, tags: ['card', 'Flashcard', 'Quiz'],
      expect: { checkOk: true },
      source: raw`<card>
  <Flashcard front="什么是 KV-Cache？" back="缓存历史注意力的 Key/Value 张量。" hint="提示：前缀冻结" tag="Q1" />
  <Quiz question="1 + 1 = ?" options={["1", "2", "3"]} answer={1} explanation="基础加法。" />
  <Quiz question="选择正确颜色" options={[{ value: "red", label: "红色" }, { value: "blue", label: "蓝色" }]} answer="blue" explanation="蓝色由 blue 表示。" />
</card>`,
    },

    {
      id: 'S33', name: 'MetricRow/Callout/Progress/Stat/Number 综合', category: '数据与展示',
      description: '数据展示组件综合卡片，含 animate 与 tone。',
      expected: '通过：各项指标、进度条、结论提示与大数字正常渲染。',
      intentionalError: false, tags: ['state', 'card', 'MetricRow', 'Callout', 'Progress', 'Stat', 'Number'],
      expect: { checkOk: true },
      source: raw`<state pct={65} total={1234.5} />
<card>
  <MetricRow label="月均算力成本" value="¥12,480 / 月" icon="coins" tone="accent" sub="含存储" />
  <Callout tone="success" title="结论" icon="circle-check">运行良好。</Callout>
  <Progress value={pct} max={100} label="进度" valueText="65%" tone="accent" animate />
  <Stat label="总计" value={total} unit="次" delta="+12.4%" trend="up" caption="较上周" icon="trending-up" />
  <Number value={total} unit=" ms" animate />
</card>`,
    },
    {
      id: 'S34', name: 'Chart 柱状/折线/面积与目标线', category: '数据与展示',
      description: 'Chart bar/line/area、多系列 y、names、colors、goal/goalLabel、height、unit。',
      expected: '通过：三种笛卡尔图表与目标虚线渲染。',
      intentionalError: false, tags: ['state', 'card', 'Chart', 'bar', 'line', 'area'],
      expect: { checkOk: true },
      source: raw`<state rows={[{ month: "1月", rev: 120, cost: 80 }, { month: "2月", rev: 150, cost: 90 }, { month: "3月", rev: 170, cost: 95 }]} />
<card>
  <Chart type="bar" data={rows} x="month" y={["rev", "cost"]} names={{ rev: "收入", cost: "成本" }} colors={["accent", "warning"]} goal={180} goalLabel="目标" height={190} unit="万" />
  <Chart type="line" data={rows} x="month" y="rev" animate height={150} unit="万" />
  <Chart type="area" data={rows} x="month" y="rev" height={150} />
</card>`,
    },
    {
      id: 'S35', name: 'Chart 堆叠/环形/饼图/迷你图/雷达', category: '数据与展示',
      description: 'Chart stacked-bar/donut/pie/sparkline/radar 全类型覆盖。',
      expected: '通过：堆叠柱、环形/饼图、sparkline 与雷达图均渲染。',
      intentionalError: false, tags: ['state', 'card', 'Chart', 'stacked-bar', 'donut', 'pie', 'sparkline', 'radar'],
      expect: { checkOk: true },
      source: raw`<state rows={[{ m: "Q1", a: 30, b: 20 }, { m: "Q2", a: 45, b: 25 }, { m: "Q3", a: 50, b: 30 }]} />
<card>
  <Chart type="stacked-bar" data={rows} x="m" y={["a", "b"]} goal={80} animate height={180} />
  <Chart type="donut" data={rows} x="m" y="a" height={180} />
  <Chart type="pie" data={rows} x="m" y="a" height={180} />
  <Chart type="sparkline" data={rows} x="m" y="a" height={60} />
  <Chart type="radar" data={[{ k: "速度", a: 90 }, { k: "精度", a: 85 }, { k: "成本", a: 80 }]} x="k" y="a" height={220} />
</card>`,
    },
    {
      id: 'S36', name: 'DataTable 排序与 CSV 导出模拟', category: '数据与展示',
      description: 'DataTable sortable/exportable、混合类型列与空表。',
      expected: '通过：表头点击排序，导出按钮记录模拟 CSV。',
      intentionalError: false, tags: ['state', 'card', 'DataTable', 'ordering', 'exportCard'],
      expect: { checkOk: true },
      source: raw`<state rows={[{ name: "APAC", rev: 120.5, ok: true }, { name: "EMEA", rev: 95, ok: false }, { name: "LATAM", rev: null, ok: true }]} />
<card>
  <DataTable data={rows} columns={[{ key: "name", label: "地区" }, { key: "rev", label: "收入" }, { key: "ok", label: "达成" }]} sortable exportable />
  <DataTable data={[]} columns={["a", "b"]} />
</card>`,
    },
    {
      id: 'S37', name: 'SourceList 来源芯片', category: '数据与展示',
      description: 'SourceList items url/domain/title 与空数组。',
      expected: '通过：来源域名/标题芯片渲染，空数组不占位。',
      intentionalError: false, tags: ['card', 'SourceList'],
      expect: { checkOk: true },
      source: raw`<card>
  <SourceList items={[{ title: "RikkaHub Docs", url: "https://docs.example.com/rikka", domain: "docs.example.com" }, { title: "数据来源", url: "https://example.org/data" }]} />
  <SourceList items={[]} />
</card>`,
    },
    {
      id: 'S38', name: 'Gauge 仪表盘与分区', category: '数据与展示',
      description: 'Gauge min/max/value/unit/zones/label/animate。',
      expected: '通过：半圆仪表盘、分区色带与当前值/分区文案显示。',
      intentionalError: false, tags: ['state', 'card', 'Gauge'],
      expect: { checkOk: true },
      source: raw`<state aqi={42} />
<card>
  <Gauge value={aqi} min={0} max={300} label="AQI" zones={[{ to: 50, color: "success", label: "Good" }, { to: 150, color: "warning", label: "Moderate" }, { to: 300, color: "danger", label: "High" }]} animate />
  <Gauge value={150} min={100} max={200} />
</card>`,
    },
    {
      id: 'S39', name: 'QRCode / CodeBlock / Skeleton', category: '数据与展示',
      description: 'QRCode value/label/size，CodeBlock code/lang 与 children，Skeleton height。',
      expected: '通过：离线模拟二维码矩阵、代码块与骨架屏渲染。',
      intentionalError: false, tags: ['card', 'QRCode', 'Skeleton', 'CodeBlock'],
      expect: { checkOk: true },
      source: raw`<card>
  <QRCode value="https://example.com/share" label="扫码预览" size={160} />
  <Skeleton height={2} />
  <CodeBlock lang="kotlin" code={"val answer = 42"} />
  <CodeBlock lang="js">const x = 1;</CodeBlock>
</card>`,
    },
    {
      id: 'S40', name: 'Callout 四种语气', category: '数据与展示',
      description: 'Callout tone=info/warning/danger/neutral。',
      expected: '通过：四种语气色带与图标正常显示。',
      intentionalError: false, tags: ['card', 'Callout', 'icon'],
      expect: { checkOk: true },
      source: raw`<card>
  <Callout tone="info" title="Info">信息提示</Callout>
  <Callout tone="warning" title="Warn">警告提示</Callout>
  <Callout tone="danger" title="Danger">危险提示</Callout>
  <Callout tone="neutral" title="Neutral" icon="sparkles">中性提示</Callout>
</card>`,
    },
    {
      id: 'S41', name: 'ArtifactRef 与 query mock', category: '数据与展示',
      description: 'query artifact format=text 与 <artifact id> 引用卡片。',
      expected: '通过：mock 工件内容加载为字符串，ArtifactRef 卡片显示标题/描述。',
      intentionalError: false, tags: ['query', 'query-artifact', 'query-mock', 'artifact', 'ArtifactRef', 'card', 'text', 'streaming'],
      expect: { checkOk: true },
      source: raw`<query artifact="art_report_ui" format="text" into="reportText" />
<artifact id="art_report_ui" />
<card>
  <text>报告长度：{reportText.length}</text>
</card>`,
    },
    {
      id: 'S42', name: '状态持久化与局部作用域', category: '数据与展示',
      description: 'state scope=segment/conversation/local、persist 与 localScope 独立 Stepper。',
      expected: '通过：segment/conversation local 状态分隔，本地计数独立重置。',
      intentionalError: false, tags: ['state', 'persist', 'local-scope', 'conversation-scope', 'card', 'Stepper', 'text', 'bind'],
      expect: { checkOk: true },
      source: raw`<state scope="segment" persist="study" own={1} />
<state scope="conversation" persist="study" score={0} unit="C" />
<card>
  <state scope="local" count={0} />
  <Stepper label="本地计数" bind:value={count} min={0} max={10} />
  <Stepper label="分数" bind:value={score} min={0} max={100} />
  <text>{own} / {score} / {unit}</text>
</card>`,
    },
    {
      id: 'S43', name: '只读 clock query', category: '数据与展示',
      description: 'query source=clock refresh=minute/second，读取 date/time/timezone/weekday_en。',
      expected: '通过：固定演示时间 2026-12-28 07:03/07:03:00 显示。',
      intentionalError: false, tags: ['query', 'clock', 'card', 'title', 'MetricRow', 'text'],
      expect: { checkOk: true },
      source: raw`<query source="clock" into="now" refresh="minute" />
<query source="clock" into="clock2" refresh="second" />
<card>
  <title level={4} size="md">当前时间</title>
  <MetricRow label="日期" value="{now.date}" />
  <MetricRow label="时间" value="{clock2.time}" />
  <text>{now.timezone} · {now.weekday_en}</text>
</card>`,
    },
    {
      id: 'S44', name: 'Progress / Number / Stat 边界值', category: '数据与展示',
      description: 'Progress 越界/零 max、Number 零值、Stat 空值。',
      expected: '通过：百分比夹取 0..1，不产生 NaN 或越界。',
      intentionalError: false, tags: ['card', 'Progress', 'Number', 'Stat'],
      expect: { checkOk: true },
      source: raw`<card>
  <Progress value={0} max={100} />
  <Progress value={200} max={100} tone="success" />
  <Progress value={50} max={0} tone="danger" />
  <Number value={0} />
  <Stat label="空" value="" />
</card>`,
    },

    {
      id: 'S45', name: 'Plot 正弦曲线与点击探针', category: '图表与可视化',
      description: 'Plot fn 纯箭头函数、domain/range、bind:x 点击探针。',
      expected: '通过：正弦曲线与坐标轴渲染，点击画布更新 probe。',
      intentionalError: false, tags: ['state', 'card', 'Plot', 'plot-fn', 'probe', 'text', 'bind'],
      expect: { checkOk: true },
      source: raw`<state probe={0} />
<card>
  <Plot fn={x => Math.sin(x)} domain={[-6, 6]} range={[-1.5, 1.5]} bind:x={probe} alt="正弦曲线" height={200} />
  <text>探测值：{probe}</text>
</card>`,
    },
    {
      id: 'S46', name: 'Plot 多函数、数据与极点断线', category: '图表与可视化',
      description: 'Plot functions 三条曲线（含 1/x 极点）、data 混合、null 断点、interactive=false。',
      expected: '通过：三条函数曲线与离散点渲染，极点处断开。',
      intentionalError: false, tags: ['card', 'Plot', 'plot-functions', 'plot-data', 'pole'],
      expect: { checkOk: true },
      source: raw`<card>
  <Plot functions={[{ label: "Square", fn: x => x * x }, { label: "Line", fn: x => x }, { label: "Inv", fn: x => 1 / x }]} data={[[0, 0], [1, 1], [2, null], [3, 9]]} domain={[-3, 3]} range={[-2, 10]} height={220} interactive={false} alt="多曲线" />
</card>`,
    },
    {
      id: 'S47', name: 'Plot 离散数据与空 data 回退', category: '图表与可视化',
      description: 'Plot data-only、重复 x、空 data 但有 fn。',
      expected: '通过：数据点按 x 排序，空 data 不报错。',
      intentionalError: false, tags: ['card', 'Plot', 'plot-data', 'plot-fn', 'empty-data'],
      expect: { checkOk: true },
      source: raw`<card>
  <Plot data={[{ x: 0, y: 2 }, { x: 1, y: 4 }, { x: 1, y: 4 }]} domain={[0, 1]} range={[-1, 5]} alt="离散点" />
  <Plot fn={x => Math.sqrt(x)} data={[]} domain={[-1, 1]} alt="sqrt" />
</card>`,
    },
    {
      id: 'S48', name: 'SVG 基础几何形状', category: '图表与可视化',
      description: 'svg viewBox、rect rx、circle、ellipse、line dasharray、polyline、polygon。',
      expected: '通过：六种几何图元与语义颜色渲染。',
      intentionalError: false, tags: ['svg', 'rect', 'circle', 'ellipse', 'line', 'polyline', 'polygon'],
      expect: { checkOk: true },
      source: raw`<svg viewBox="0 0 320 160">
  <rect x="10" y="10" width="120" height="60" rx="12" fill="surface" stroke="border" stroke-width="1" />
  <circle cx="200" cy="50" r="30" fill="accent" opacity="0.8" />
  <ellipse cx="260" cy="50" rx="35" ry="20" fill="warning" stroke="foreground" />
  <line x1="10" y1="100" x2="300" y2="100" stroke="muted-foreground" stroke-dasharray="4 4" />
  <polyline points="20,140 60,120 100,140" fill="none" stroke="success" stroke-width="2" />
  <polygon points="140,140 170,110 200,140" fill="info" opacity="0.6" />
</svg>`,
    },
    {
      id: 'S49', name: 'SVG 路径、文本与 tspan', category: '图表与可视化',
      description: 'path 曲线与闭合路径、text/tspan、text-anchor、font-size/weight。',
      expected: '通过：路径描边填充与居中文本渲染。',
      intentionalError: false, tags: ['svg', 'path', 'text-svg', 'tspan', 'text-anchor'],
      expect: { checkOk: true },
      source: raw`<svg viewBox="0 0 240 120">
  <path d="M20 100 C 60 10, 120 10, 160 100" fill="none" stroke="accent" stroke-width="3" stroke-linecap="round" />
  <path d="M180 20 h30 v30 h-30 Z" fill="chart-2" stroke="border" />
  <text x="120" y="50" text-anchor="middle" fill="foreground" font-size="14" font-weight="bold">Hello <tspan>SVG</tspan></text>
</svg>`,
    },
    {
      id: 'S50', name: 'SVG 渐变、变换与点击事件', category: '图表与可视化',
      description: 'linearGradient/radialGradient/stop、transform translate/rotate、on:click 更新状态。',
      expected: '通过：渐变与变换渲染，点击矩形翻转 active。',
      intentionalError: false, tags: ['state', 'svg', 'svg-gradient', 'linearGradient', 'radialGradient', 'stop', 'svg-transform', 'svg-event', 'svg-text'],
      expect: { checkOk: true },
      source: raw`<state active={true} x={40} />
<svg viewBox="0 0 320 140">
  <defs>
    <linearGradient id="g1" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="accent" />
      <stop offset="100%" stop-color="success" stop-opacity="0.8" />
    </linearGradient>
    <radialGradient id="g2">
      <stop offset="0%" stop-color="warning" />
      <stop offset="100%" stop-color="danger" />
    </radialGradient>
  </defs>
  <g transform="translate(20 10) rotate(0 40 40)">
    <rect x={x} y="20" width="100" height="60" rx="10" fill="url(#g1)" on:click={active = !active} />
    <circle cx="180" cy="50" r="28" fill="url(#g2)" opacity={active ? "0.9" : "0.3"} />
    <text x="180" y="100" fill="foreground" font-size="12">状态：{active ? "开" : "关"}</text>
  </g>
</svg>`,
    },
    {
      id: 'S51', name: 'SVG 语义色与描边样式', category: '图表与可视化',
      description: 'chart-1/success/danger/info、stroke-opacity、stroke-linecap/linejoin、polyline 不填充。',
      expected: '通过：语义色彩与描边细节正确。',
      intentionalError: false, tags: ['svg', 'rect', 'circle', 'polyline', 'path', 'stroke-dasharray'],
      expect: { checkOk: true },
      source: raw`<svg viewBox="0 0 300 120">
  <rect x="10" y="10" width="80" height="40" fill="chart-1" stroke="border" stroke-opacity="0.5" />
  <circle cx="150" cy="30" r="20" fill="none" stroke="danger" stroke-width="4" stroke-linejoin="round" />
  <polyline points="20,90 80,60 140,90" fill="none" stroke="success" stroke-width="3" stroke-linecap="round" />
  <path d="M200 80 L220 60 L240 80 L260 60" fill="none" stroke="info" stroke-width="2" />
</svg>`,
    },
    {
      id: 'S52', name: 'Chart 负数、空数据与维度不足', category: '图表与可视化',
      description: 'Chart 负数柱、空数据占位、雷达图维度不足 3 的提示。',
      expected: '通过：负数柱基线正确、空数据占位不崩溃、雷达提示文案显示。',
      intentionalError: false, tags: ['card', 'Chart', 'bar', 'line', 'radar', 'spark', 'empty-data'],
      expect: { checkOk: true },
      source: raw`<card>
  <Chart type="bar" data={[{ k: "A", v: -10 }, { k: "B", v: 20 }]} x="k" y="v" height={160} />
  <Chart type="line" data={[]} />
  <Chart type="radar" data={[{ k: "A", v: 1 }, { k: "B", v: 2 }]} x="k" y="v" />
</card>`,
    },
    {
      id: 'S53', name: 'Chart spark/高度边界/零值环形', category: '图表与可视化',
      description: 'Chart spark、height 超界 clamp、donut 全零值。',
      expected: '通过：迷你图与高度夹取生效，零值环形显示 0。',
      intentionalError: false, tags: ['card', 'Chart', 'spark', 'sparkline', 'donut'],
      expect: { checkOk: true },
      source: raw`<card>
  <Chart type="spark" data={[{ x: "1", v: 98 }, { x: "2", v: 99 }, { x: "3", v: 100 }]} x="x" y="v" height={50} unit="%" />
  <Chart type="bar" data={[{ x: "A", v: 1 }, { x: "B", v: 2 }]} x="x" y="v" height={500} />
  <Chart type="donut" data={[{ x: "A", v: 0 }, { x: "B", v: 0 }]} x="x" y="v" />
</card>`,
    },
    {
      id: 'S54', name: 'LaTeX 公式与属性保护', category: '图表与可视化',
      description: 'Markdown/文本内联与块级数学公式，quoted 属性中的 LaTeX 花括号保护与插值并存。',
      expected: '通过：公式保留原样，动态表达式在公式外正常求值。',
      intentionalError: false, tags: ['state', 'card', 'title', 'text', 'MetricRow', 'markdown', 'latex', 'expr'],
      expect: { checkOk: true },
      source: raw`<state total={42} />
<card>
  <title level={3} size="lg">公式示例</title>
  <text>行内公式 $x^{10}$ 与动态结果 {total}</text>
  <text>$$\frac{a}{b} = \sqrt{x}$$</text>
  <MetricRow label="$\frac{a}{b}$" value="$x^{10}$" sub="set $\{1, 2, 3\}$" />
</card>`,
    },
    {
      id: 'S55', name: 'SVG 非法 viewBox 回退', category: '图表与可视化',
      description: 'viewBox 非法时回退 width/height，渲染器不产生 NaN。',
      expected: '通过：回退为 200×100 视图并渲染矩形。',
      intentionalError: false, tags: ['svg', 'rect', 'viewbox-fallback'],
      expect: { checkOk: true },
      source: raw`<svg viewBox="bad" width="200" height="100">
  <rect x="10" y="10" width="50" height="30" fill="accent" />
</svg>`,
    },
    {
      id: 'S56', name: 'Markdown 文档流、表格、引用与代码围栏', category: '图表与可视化',
      description: '标准 Markdown 标题/列表/表格/引用/代码围栏/行内公式与声明式卡片混合。',
      expected: '通过：Markdown 与卡片共同渲染，代码围栏中的标签不被解析。',
      intentionalError: false, tags: ['markdown', 'table', 'fenced-code', 'latex', 'card', 'text', 'citation'],
      expect: { checkOk: true },
      source: [
        '## 离线 Markdown 文档',
        '',
        '这是一段 **说明文字**，含行内公式 $x^2$ 和引用 [citation,example.org](ref123)。',
        '',
        '> 引用段落强调重点。',
        '',
        '| 指标 | 数值 |',
        '| --- | --- |',
        '| 样本数 | 89 |',
        '| 稳定性 | 通过 |',
        '',
        '- 列表 A',
        '- 列表 B',
        '',
        FENCE + 'kotlin',
        'val x = 1',
        FENCE,
        '',
        '<card padding={2}>',
        '  <text>Markdown 与声明式 UI 混排</text>',
        '</card>',
      ].join('\n'),
    },

    {
      id: 'S57', name: 'Flow 基础流程图', category: '流程图与媒体',
      description: 'Flow nodes/edges/label/bind:selected 与状态读回。',
      expected: '通过：三层流程图与点击选中状态高亮。',
      intentionalError: false, tags: ['state', 'card', 'Flow', 'bind', 'text', 'handler'],
      expect: { checkOk: true },
      source: raw`<state selected="a" />
<card>
  <Flow nodes={[{ id: "a", label: "开始" }, { id: "b", label: "审核" }, { id: "c", label: "完成" }]} edges={[{ from: "a", to: "b", label: "提交" }, { from: "b", to: "c", label: "通过" }]} bind:selected={selected} alt="审批流程" />
  <text>当前节点：{selected}</text>
</card>`,
    },
    {
      id: 'S58', name: 'Flow 菱形分叉与回退环', category: '流程图与媒体',
      description: 'Flow 多入边共享节点与回退环，层级布局失败回退大纲。',
      expected: '通过：共享子节点与循环边渲染，不无限递归。',
      intentionalError: false, tags: ['card', 'Flow', 'cycle'],
      expect: { checkOk: true },
      source: raw`<card>
  <Flow nodes={["a", "b", "c", "d"]} edges={[{ from: "a", to: "b", label: "是" }, { from: "a", to: "c", label: "否" }, { from: "b", to: "d" }, { from: "c", to: "d" }, { from: "d", to: "a", label: "回退" }]} alt="循环网络" />
</card>`,
    },
    {
      id: 'S59', name: 'Tree 与 Flow layout=tree', category: '流程图与媒体',
      description: 'Tree nodes parent 层级、Flow layout="tree" 枚举与折叠大纲。',
      expected: '通过：树形大纲带缩进与折叠按钮，Tree/Flow 校验通过。',
      intentionalError: false, tags: ['card', 'Tree', 'Flow', 'layout-tree'],
      expect: { checkOk: true },
      source: raw`<card>
  <Tree nodes={[{ id: "root", label: "根" }, { id: "a", parent: "root", label: "分支 A" }, { id: "b", parent: "root", label: "分支 B" }, { id: "a1", parent: "a", label: "叶子" }]} alt="层级树" />
  <Flow layout="tree" nodes={[{ id: "r", label: "起点" }, { id: "c", parent: "r", label: "子节点" }]} alt="布局树" />
</card>`,
    },
    {
      id: 'S60', name: 'Flow 重复 ID 仅警告', category: '流程图与媒体',
      description: 'Flow nodes 重复 id 触发 duplicate-name 警告但保持可渲染。',
      expected: '通过（有警告）：重复 a 去重后边仍有效。',
      intentionalError: false, tags: ['card', 'Flow', 'duplicate-name', 'checker'],
      expect: { checkOk: true, warningCodes: ['duplicate-name'] },
      source: raw`<card>
  <Flow nodes={["a", "a", "b"]} edges={[{ from: "a", to: "b" }]} />
</card>`,
    },
    {
      id: 'S61', name: 'Sequence 请求时序图', category: '流程图与媒体',
      description: 'Sequence participants/messages/label/bind:step 与步骤高亮。',
      expected: '通过：三参与者与四条消息时序渲染，step 初始 1 高亮。',
      intentionalError: false, tags: ['state', 'card', 'Sequence', 'bind', 'text', 'handler'],
      expect: { checkOk: true },
      source: raw`<state step={1} />
<card>
  <Sequence participants={["App", "API", "DB"]} messages={[{ from: "App", to: "API", label: "请求数据" }, { from: "API", to: "DB", label: "查询" }, { from: "DB", to: "API", label: "返回" }, { from: "API", to: "App", label: "响应" }]} bind:step={step} alt="请求时序" />
  <text>步骤：{step + 1}</text>
</card>`,
    },
    {
      id: 'S62', name: 'Sequence 自消息与对象参与者', category: '流程图与媒体',
      description: 'Sequence participants {id,label} 与 from==to 自调用回路。',
      expected: '通过：自消息绘制回环箭头。',
      intentionalError: false, tags: ['card', 'Sequence', 'self-message'],
      expect: { checkOk: true },
      source: raw`<card>
  <Sequence participants={[{ id: "A", label: "客户端" }, { id: "B", label: "服务端" }]} messages={[{ from: "A", to: "A", label: "本地校验(0)" }, { from: "A", to: "B", label: "发送" }, { from: "B", to: "B", label: "处理" }, { from: "B", to: "A", label: "响应" }]} />
</card>`,
    },
    {
      id: 'S63', name: 'Media 直接图片与文字混排', category: '流程图与媒体',
      description: 'Media src/ratio=auto/fit=contain/layout=auto/alt 与子内容，离线占位不联网。',
      expected: '通过：显示离线图片占位框与混排文字。',
      intentionalError: false, tags: ['card', 'Media', 'ratio', 'fit', 'layout', 'media'],
      expect: { checkOk: true },
      source: raw`<card>
  <Media src="https://example.com/eiffel.jpg" ratio="auto" fit="contain" layout="auto" alt="埃菲尔铁塔">铁塔位于巴黎战神广场，是著名地标。</Media>
</card>`,
    },
    {
      id: 'S64', name: 'Media ref / image ref / 侧栏布局', category: '流程图与媒体',
      description: 'Media ref + layout=side + ratio=2:3 + fit=cover + caption，image ref 与 src。',
      expected: '通过：mock ref 显示标题/署名与侧栏布局，image 占位正常。',
      intentionalError: false, tags: ['card', 'Media', 'image', 'ref', 'layout', 'media'],
      expect: { checkOk: true },
      source: raw`<card>
  <Media ref="img_abc" layout="side" ratio="2:3" fit="cover" alt="示例引用" caption="图：来源示例">侧栏说明文字。</Media>
  <image ref="img_abc" alt="缩略图" />
  <Media src="https://example.org/pic.png" alt="另一张图" />
</card>`,
    },
    {
      id: 'S65', name: 'SearchImage 查询与 kind 枚举', category: '流程图与媒体',
      description: 'SearchImage query/kind/context/canonical/ratio/alt，离线不发起网络请求。',
      expected: '通过：查询卡片显示 SearchImage 占位与 kind 标签。',
      intentionalError: false, tags: ['card', 'SearchImage', 'media-query'],
      expect: { checkOk: true },
      source: raw`<card>
  <SearchImage query="Eiffel Tower" kind="landmark" alt="巴黎地标" context="Paris" ratio="4:3" />
  <SearchImage query="Rosa 'Eiffel Tower'" kind="plant" canonical="Rosa 'Eiffel Tower'" />
</card>`,
    },
    {
      id: 'S66', name: '旧版 Layer 1 富块', category: '流程图与媒体',
      description: 'kpi-grid、media-card、gallery、link-card、video-card 旧版块由 LegacyBlock 管道解析。',
      expected: '通过：五种旧版块渲染为旧版玻璃卡片，不触发 Checker 错误。',
      intentionalError: false, tags: ['card', 'LegacyBlock', 'kpi-grid', 'media-card', 'gallery', 'link-card', 'video-card', 'legacy-kpi-grid', 'legacy-media-card', 'legacy-gallery', 'legacy-link-card', 'legacy-video-card'],
      expect: { checkOk: true },
      source: raw`<card>
  <kpi-grid><kpi label="速度" value="582" sub="格/秒" /><kpi label="延迟" value="12ms" /></kpi-grid>
  <media-card title="旧版卡片" subtitle="Legacy Layer 1" href="https://example.com/old">**历史内容**</media-card>
  <gallery><photo src="https://example.com/a.jpg" caption="图 A" /><photo query="山景" caption="图 B" /></gallery>
  <link-card url="https://example.org" title="链接卡片" desc="说明" />
  <video-card url="https://example.org/video" title="视频卡片" />
</card>`,
    },
    {
      id: 'S67', name: '旧版 HTML Widget 围栏', category: '流程图与媒体',
      description: '```rikka-ui 围栏内的旧版 HTML/CSS/JS 被识别为 LegacyHtmlWidget，离线沙箱只展示源码不执行。',
      expected: '通过：LegacyHtmlWidget 卡片显示，不解析内部 HTML、不执行脚本。',
      intentionalError: false, tags: ['LegacyHtmlWidget', 'legacy-html', 'fenced-code', 'streaming'],
      expect: { checkOk: true },
      source: [
        FENCE + 'rikka-ui',
        '<div class="w-card"><div class="w-title">Speed</div><canvas id="c"></canvas></div>',
        '<script>const x = document.getElementById(\'c\');</script>',
        FENCE,
      ].join('\n'),
    },
    {
      id: 'S68', name: '围栏包裹的声明式 UI', category: '流程图与媒体',
      description: '```rikka-ui 围栏包裹声明式 UI 时自动 unwrap 并正常解析。',
      expected: '通过：围栏被剥离，state/card/MetricRow 正常渲染。',
      intentionalError: false, tags: ['state', 'card', 'title', 'MetricRow', 'fenced-unwrap'],
      expect: { checkOk: true },
      source: [
        FENCE + 'rikka-ui',
        '<state n={2} />',
        '<card><title>围栏内声明式 UI</title><MetricRow label="平方" value="{n * n}" /></card>',
        FENCE,
      ].join('\n'),
    },

    {
      id: 'S69', name: '故意错误：未闭合标签与元素', category: '诊断与稳定性',
      description: '缺少 </text> 与 </card>，触发 unclosed-element 诊断并显示 repair 提示。',
      expected: '预期错误：unclosed-element；解析降级渲染不崩溃，显示修复药丸。',
      intentionalError: true, tags: ['unclosed-element', 'checker', 'repair', 'streaming'],
      expect: { checkOk: false, errorCodes: ['unclosed-element'] },
      source: raw`<card><title>未闭合</title><text>缺少闭合标签`,
    },
    {
      id: 'S70', name: '故意错误：未闭合表达式属性', category: '诊断与稳定性',
      description: 'Slider value={x +} 未闭合表达式 + Slider 缺 value 必填属性 + Stepper 非法 step 警告。',
      expected: '预期错误：bad-expression、missing-prop；警告 invalid-step。',
      intentionalError: true, tags: ['unclosed-expression', 'bad-expression', 'missing-prop', 'invalid-step', 'checker'],
      expect: { checkOk: false, errorCodes: ['bad-expression', 'missing-prop'], warningCodes: ['invalid-step'] },
      source: raw`<card><Slider value={x +} min={0} max={10} /><Stepper value={1} min={0} max={10} step={0} /></card>`,
    },
    {
      id: 'S71', name: '故意错误：未知组件与未知标签', category: '诊断与稳定性',
      description: '未知 PascalCase 组件 FooBar（错误）与未知小写标签 unknown-widget（解析器警告，按当前 Checker 语义保持 warning）。',
      expected: '预期错误：unknown-component；警告 unknown-tag。',
      intentionalError: true, tags: ['unknown-component', 'unknown-tag', 'checker'],
      expect: { checkOk: false, errorCodes: ['unknown-component'], warningCodes: ['unknown-tag'] },
      source: raw`<card><FooBar label="x" /><unknown-widget>hi</unknown-widget></card>`,
    },
    {
      id: 'S72', name: '故意错误：原生 HTML 与 script 阻断', category: '诊断与稳定性',
      description: 'div/h1/span 触发 blocked-html，script 触发 blocked-tag 被移除。',
      expected: '预期错误：blocked-html、blocked-tag；渲染仅解包安全子节点。',
      intentionalError: true, tags: ['blocked-html', 'blocked-style', 'blocked-tag', 'checker'],
      expect: { checkOk: false, errorCodes: ['blocked-html', 'blocked-tag'] },
      source: raw`<card><div class="box"><h1>标题</h1><span>raw</span></div><script>alert(1)</script></card>`,
    },
    {
      id: 'S73', name: '故意错误：原生 CSS style 与 class/style 属性', category: '诊断与稳定性',
      description: '<style> 原始 CSS 块与 class/style 属性均触发 blocked-style。',
      expected: '预期错误：blocked-style；UI 正常降级渲染文本。',
      intentionalError: true, tags: ['blocked-style', 'style', 'checker'],
      expect: { checkOk: false, errorCodes: ['blocked-style'] },
      source: raw`<card class="w-card"><style>.x{color:red}</style><text style="color:red">Hi</text></card>`,
    },
    {
      id: 'S74', name: '故意错误：危险 URL 协议', category: '诊断与稳定性',
      description: 'javascript:、data:text/html、模板插值 javascript:{x} 均触发 blocked-url。',
      expected: '预期错误：3 处 blocked-url；链接点击被拦截。',
      intentionalError: true, tags: ['blocked-url', 'checker'],
      expect: { checkOk: false, errorCodes: ['blocked-url'] },
      source: raw`<card>
  <link href="javascript:alert(1)">Bad</link>
  <link href="data:text/html,<script>1</script>">Bad2</link>
  <state x="alert(1)" />
  <link href="javascript:{x}">Bad3</link>
</card>`,
    },
    {
      id: 'S75', name: '故意错误：非法枚举、缺失必填与字符串处理器', category: '诊断与稳定性',
      description: 'Chart type=pie3d、Slider 缺 max、Flow nodes=[]、image src=""、Button variant=fancy、on:click="bad()"。',
      expected: '预期错误：wrong-type、missing-prop、bad-handler。',
      intentionalError: true, tags: ['wrong-type', 'missing-prop', 'bad-handler', 'checker'],
      expect: { checkOk: false, errorCodes: ['wrong-type', 'missing-prop', 'bad-handler'] },
      source: raw`<card>
  <Chart type="pie3d" data={[{ k: "a", v: 1 }]} />
  <Slider value={50} min={0} />
  <Flow nodes={[]} />
  <image src="" />
  <Button variant="fancy" on:click="bad()">Go</Button>
</card>`,
    },
    {
      id: 'S76', name: '故意错误：非法表达式与标签写入表达式', category: '诊断与稳定性',
      description: '{calc(} 触发 bad-expression，{<badge>x</badge>} 触发 tags-in-expression。',
      expected: '预期错误：bad-expression、tags-in-expression；解析器不崩溃并恢复后续内容。',
      intentionalError: true, tags: ['bad-expression', 'tags-in-expression', 'checker'],
      expect: { checkOk: false, errorCodes: ['bad-expression', 'tags-in-expression'] },
      source: raw`<state n={1} />
<card><text>{calc(}</text><text>{<badge>x</badge>}</text></card>`,
    },
    {
      id: 'S77', name: '故意错误：derive 环依赖与重复声明', category: '诊断与稳定性',
      description: '重复 state a 触发 duplicate-name 警告，derive x/y 互相引用触发循环依赖错误。',
      expected: '预期错误：bad-expression（循环依赖）；警告 duplicate-name。',
      intentionalError: true, tags: ['circular-derive', 'bad-expression', 'duplicate-name', 'checker'],
      expect: { checkOk: false, errorCodes: ['bad-expression'], warningCodes: ['duplicate-name'] },
      source: raw`<state a={1} a={2} />
<derive x={y + 1} y={x + 1} />
<text>{x}</text>`,
    },
    {
      id: 'S78', name: '故意错误：数值范围越界与非法 step', category: '诊断与稳定性',
      description: 'Stepper 反转范围、Stepper 越界值、Slider step=0、Gauge min>默认 max。',
      expected: '预期错误：invalid-range；警告 value-out-of-range、invalid-step。',
      intentionalError: true, tags: ['invalid-range', 'value-out-of-range', 'invalid-step', 'checker'],
      expect: { checkOk: false, errorCodes: ['invalid-range'], warningCodes: ['value-out-of-range', 'invalid-step'] },
      source: raw`<card>
  <Stepper value={150} min={0} max={100} />
  <Stepper value={1} min={10} max={5} />
  <Slider value={50} min={0} max={100} step={0} />
  <Gauge value={5} min={200} />
</card>`,
    },
    {
      id: 'S79', name: '故意错误：Segmented 初始状态不匹配与声明冲突', category: '诊断与稳定性',
      description: 'state unit="K" 不在 options C/F 中，clock now 与 query artifact into=now 冲突。',
      expected: '预期错误：unknown-value；警告 duplicate-name。',
      intentionalError: true, tags: ['unknown-value', 'duplicate-name', 'clock', 'query', 'Segmented', 'checker'],
      expect: { checkOk: false, errorCodes: ['unknown-value'], warningCodes: ['duplicate-name'] },
      source: raw`<state unit="K" />
<query source="clock" into="now" refresh="minute" />
<query artifact="art_cities_json" into="now" format="json" />
<Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} block />
<text>{now.time}</text>`,
    },
    {
      id: 'S80', name: '故意错误：Flow/Sequence 结构错误', category: '诊断与稳定性',
      description: 'Flow 未知 parent/未知边目标与子内容；Sequence messages=[]。',
      expected: '预期错误：unknown-value、unexpected-children、missing-prop。',
      intentionalError: true, tags: ['Flow', 'Sequence', 'Tree', 'unknown-value', 'unexpected-children', 'missing-prop', 'checker'],
      expect: { checkOk: false, errorCodes: ['unknown-value', 'unexpected-children', 'missing-prop'] },
      source: raw`<Flow nodes={[{ id: "a" }, { id: "b", parent: "missing" }]} edges={[{ from: "a", to: "c" }]}><text>child</text></Flow>
<Sequence participants={["App"]} messages={[]} />
<Tree nodes={[1, 2]} />`,
    },
    {
      id: 'S81', name: '故意错误：Plot 类型/范围/子内容/纯度', category: '诊断与稳定性',
      description: 'Plot fn=42、domain/range 非法、functions=[]、子内容 caption、fn/函数修改状态、函数项缺 fn。',
      expected: '预期错误：wrong-type、missing-prop、invalid-range、unexpected-children、bad-expression。',
      intentionalError: true, tags: ['Plot', 'wrong-type', 'missing-prop', 'invalid-range', 'unexpected-children', 'bad-expression', 'checker'],
      expect: { checkOk: false, errorCodes: ['wrong-type', 'missing-prop', 'invalid-range', 'unexpected-children', 'bad-expression'] },
      source: raw`<Plot fn={42} domain={[1, 1]} range={[5, -1]} functions={[]} data={[]}>caption</Plot>
<Plot fn={x => n++} data={[[0, 0]]} functions={[x => n = 1, { label: "no fn" }]} />`,
    },
    {
      id: 'S82', name: '稳定性：超限循环展开预算', category: '诊断与稳定性',
      description: '500×500 嵌套循环超过 2048 次展开预算，渲染器降级为 too complex 文案。',
      expected: 'Checker 通过；展开返回 null（预算保护），页面展示 Too complex 而非卡死。',
      intentionalError: false, tags: ['each', 'expansion-budget', 'streaming', 'checker'],
      expect: { checkOk: true, expandOk: false },
      source: raw`{#each 500 as i}{#each 500 as j}<text>{j}</text>{/each}{/each}`,
    },
    {
      id: 'S83', name: '稳定性：递归/原型污染/超长文本拦截', category: '诊断与稳定性',
      description: '({}).constructor 被禁键隔离，repeat(200000) 触发文本上限安全返回 null，derive 仍正常。',
      expected: 'Checker 通过；渲染安全降级，不抛异常、不输出 NaN。',
      intentionalError: false, tags: ['state', 'derive', 'text', 'prototype-safety', 'repeat-limit', 'recursion-guard'],
      expect: { checkOk: true },
      source: raw`<state n={2} />
<derive bad={({}).constructor} safe={clamp(n * 100, 0, 10)} big={("x").repeat(200000)} />
<text>{safe} {typeof bad}{big ? "" : "（超限文本已隐藏）"}</text>`,
    },
    {
      id: 'S84', name: '流式不完整解析：截断卡片与属性', category: '诊断与稳定性',
      description: '模拟流式输出中断：未闭合的 card 与未闭合属性标签；流式模式保留部分树，Checker 报告错误。',
      expected: '预期错误（Checker 非流式）：unclosed-tag、unclosed-element；流式渲染显示部分卡片。',
      intentionalError: true, streaming: true, tags: ['streaming', 'unclosed-tag', 'unclosed-element', 'checker', 'repair'],
      expect: { checkOk: false, errorCodes: ['unclosed-tag', 'unclosed-element'] },
      source: raw`<state x={10} />
<card><text>Value: {x * 2</text><MetricRow label="Unfini`,
    },
    {
      id: 'S85', name: '解析降级：不完整插值花括号', category: '诊断与稳定性',
      description: '文本内未闭合的 {x * 2 不以异常崩溃，按普通文本保留（与 Kotlin 解析器一致）。',
      expected: '通过：不产生 Checker 错误，字面文本正常显示。',
      intentionalError: false, tags: ['card', 'text', 'parser-degradation', 'unclosed-expression'],
      expect: { checkOk: true },
      source: raw`<card><text>Value: {x * 2</text></card>`,
    },
    {
      id: 'S86', name: '游离闭合块仅警告', category: '诊断与稳定性',
      description: '无匹配的 {/if} 与 {:else} 触发 stray-close 警告但正常恢复渲染。',
      expected: '通过（有警告）：warningCodes stray-close，不产生错误。',
      intentionalError: true, tags: ['stray-close', 'checker', 'card', 'text'],
      expect: { checkOk: true, warningCodes: ['stray-close'] },
      source: raw`<card><text>Hi</text>{/if}{:else}</card>`,
    },
    {
      id: 'S87', name: '故意错误：空 else-if 与未知块', category: '诊断与稳定性',
      description: '{:else if} 条件为空触发 bad-expression，{#bogus} 触发 unknown-block。',
      expected: '预期错误：bad-expression、unknown-block。',
      intentionalError: true, tags: ['if', 'else', 'unknown-block', 'bad-expression', 'checker'],
      expect: { checkOk: false, errorCodes: ['bad-expression', 'unknown-block'] },
      source: raw`<card>{#if true}<text>A</text>{:else if}<text>B</text>{/if}<text>{#bogus}</text></card>`,
    },
    {
      id: 'S88', name: '故意错误：clock query 非法名称/刷新与重复', category: '诊断与稳定性',
      description: 'into="bad name" 与 refresh="frame" 非法，重复声明 now。',
      expected: '预期错误：bad-expression；警告 duplicate-name。',
      intentionalError: true, tags: ['query', 'clock', 'bad-expression', 'duplicate-name', 'checker'],
      expect: { checkOk: false, errorCodes: ['bad-expression'], warningCodes: ['duplicate-name'] },
      source: raw`<query source="clock" into="bad name" refresh="frame" />
<query source="clock" into="now" />
<query source="clock" into="now" />
<text>{now.time}</text>`,
    },
    {
      id: 'S89', name: '故意错误：Flow 64 上限与 Plot 4 函数上限', category: '诊断与稳定性',
      description: 'Flow nodes 65 项触发 too-many，Plot functions 5 个函数触发 too-many。',
      expected: '预期错误：too-many。',
      intentionalError: true, tags: ['Flow', 'Plot', 'too-many', 'checker'],
      expect: { checkOk: false, errorCodes: ['too-many'] },
      source: '<Flow nodes={[' + Array.from({ length: 65 }, (_, i) => "'n" + i + "'").join(', ') + ']} /><Plot functions={[x => x, x => x * 2, x => x * 3, x => x * 4, x => x * 5, x => x * 6, x => x * 7]} />',
    },
  ];

  NS.Samples = {
    samples,
    mockArtifacts,
    mockMediaRefs,
    COVERAGE_COMPONENTS,
    COVERAGE_SYNTAX,
    defaultFixedDate: new Date(2026, 11, 28, 7, 3, 0),
  };
  if (typeof module !== 'undefined' && module.exports) module.exports = NS;
})(typeof globalThis !== 'undefined' ? globalThis : this);
