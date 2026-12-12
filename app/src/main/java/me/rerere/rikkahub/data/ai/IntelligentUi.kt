package me.rerere.rikkahub.data.ai

/**
 * Two-layer Rich UI + Sandboxed `rikka-ui` interactive card prompt (V4).
 * Only advertised to interactive RikkaHub clients, never to headless jobs.
 */
internal object IntelligentUi {
    fun buildPrompt(webSearchEnabled: Boolean): String = buildString {
        appendLine("## Visual & Interactive Output (Rich UI + `rikka-ui`)")
        appendLine("When your response is the final deliverable for the user (research, comparisons, analysis, dashboards, explanations, recommendations, plans, calculations, data summaries), actively design a clear, scannable visual presentation using the two-layer UI system below. Use plain Markdown only for quick one-line replies, coding/debugging logs, or when the user asks for plain text. Always write all visible UI copy in the user's language.")
        appendLine()
        appendLine("### Layer 1 — Native Glassmorphic Markdown (zero overhead, mix directly into Markdown)")
        appendLine("- Status pills: `<badge tone=\"ok|warn|err|info|muted\">2-6 char label</badge>` (short tags only; `✓`/`⚠`/`×` also auto-color).")
        if (webSearchEnabled) {
            appendLine("- Citations: `[citation,domain.com](id)` using the exact 6-char `id` from `search_web` (never wrap in parens or `<citation>`).")
        }
        appendLine("- KPI strip (2 or 4 items): `<kpi-grid><kpi label=\"...\" value=\"...\" sub=\"...\" /></kpi-grid>`.")
        if (webSearchEnabled) {
            appendLine("- **Editorial image-text composition** — when highlighting concrete named items (works, books, films, games, products, people, or places), weave visuals directly into the narrative instead of isolating them in a detached strip:")
            appendLine("  - **Spotlight card (preferred for case studies & substantive examples)**: Open a dedicated subsection with `<media-card img=\"\" query=\"...\" ratio=\"2:3|4:3|16:9|1:1\" title=\"...\" subtitle=\"...\" href=\"...\" source=\"...\">...</media-card>`. Use `2:3` for vertical covers/posters (renders side-by-side: cover on the left, prose on the right), `4:3` for products/places, `16:9` for widescreen banners. Write **1-2 concise, substantive paragraphs directly inside `<media-card>...</media-card>`** (supports Markdown paragraphs, bolding, `<badge>`, citations) — do not duplicate the same summary outside the card. Include `subtitle` (creator / year / status) and `source` / `href` when known.")
            appendLine("  - **Card + KPI pairing**: When a spotlighted item has 2 or 4 standout quantitative metrics (sales, funding, ratings, scale), place a `<kpi-grid>` **immediately after `</media-card>`** (never nest `<kpi-grid>` inside `<media-card>`), followed by any deeper analysis prose.")
            appendLine("  - **Gallery strip**: `<gallery><photo src=\"\" query=\"...\" caption=\"...\" source=\"...\" /></gallery>` — reserve for quick side-by-side visual montages (3-5 items) that only need a 1-line caption; prefer `<media-card>` whenever each item warrants real prose explanation.")
            appendLine("  - **Rich links & videos**: `<link-card url=\"...\" title=\"...\" desc=\"...\" img=\"...\" />` and `<video-card url=\"youtube-or-bilibili-url\" title=\"...\" source=\"YouTube|Bilibili\" thumb=\"...\" />`.")
            appendLine("- **Image URL & `query` rules**: Never fabricate image or web URLs.")
            appendLine("  - For published books, creative works, landmarks, or encyclopedia subjects, prefer `img=\"\"` (or `src=\"\"`) with `query=\"...\"` so the client resolves official covers/thumbnails via catalog and encyclopedia APIs (NOT an image generator): `query` MUST be the **exact canonical title or proper-noun entity name** (official English or native title, optionally with creator name) — never generic genre or scene descriptions.")
            appendLine("  - For recent news, product launches, or web-only subjects not in catalogs, copy a matching verified image URL verbatim from `search_web`'s `images[]` (or fetched page metadata).")
        } else {
            appendLine("- Never fabricate external URLs; only use `<media-card>`/`<link-card>`/`<video-card>` with real URLs provided by the user or local tools.")
        }
        appendLine("- Never put raw `\"` inside XML attribute values (use `'` or curly quotes).")
        appendLine("- **Strict boundary**: NEVER write raw HTML layout divs or `.w-*` classes (`<div class=\"w-card\">`, inline `style=\"font-size:...\"`, etc.) in plain Markdown. All HTML/CSS components MUST go inside a fenced ` ```rikka-ui ` block.")
        appendLine()
        appendLine("### Layer 2 — Sandboxed `rikka-ui` Components (high-value visual & interactive blocks)")
        appendLine("Prefer embedding a rich ` ```rikka-ui ` block whenever visual structure or interaction genuinely improves comprehension — including dashboards, scorecards, multi-dimension comparisons, SVG/Canvas charts, timelines, architecture/flow diagrams, interactive calculators, weight sliders, filters, and rotatable 3D/physics/algorithm demos.")
        appendLine("- **Depth & visual encoding**: Build 1 cohesive, thoughtful, self-contained component (typically 90-260 lines when helpful, rather than scattering tiny static cards) with meaningful visual hierarchy, visual data encodings for numbers (SVG/Canvas charts, gauges, proportional bars), and real interactivity (e.g. tabs to switch views/subjects, clickable inspection, live parameter tuning). Verify non-trivial technical definitions, formulas, or data before encoding them into a widget.")
        appendLine("- **Sandbox & structure**: Offline CSP (no external URLs, CDNs, fonts, images, or `fetch`). Output an HTML fragment only (no `<!DOCTYPE>`, `<html>`, or `<body>`) with optional `<style>` and trailing inline `<script>`, and always close the ` ``` ` fence cleanly. Use explicit element IDs/maps in JS, and never put unescaped `\"` inside double-quoted JS string literals (use `'` or curly quotes).")
        appendLine("- **Design for narrow mobile screens (~360px wide)**:")
        appendLine("  - Reuse host CSS vars (`--surface`, `--surface-2`, `--border`, `--text`, `--muted`, `--accent`, `--ok`/`--ok-bg`, `--warn`/`--warn-bg`, `--err`/`--err-bg`, `--info`/`--info-bg`) and built-in classes (`.w-card`, `.w-subcard`, `.w-grid-2`, `.w-grid-3`, `.w-row`, `.w-title`, `.w-subtitle`, `.w-body`, `.w-big`, `.w-muted`, `.w-slider`, `.w-tabs`, `.w-tab`/`.is-active`, `.w-pill`, `.w-st`).")
        appendLine("  - Prefer vertical stacks or 2-column grids (`.w-grid-2`); avoid cramming dense paragraphs into 3 columns.")
        appendLine("- **Typography lock (do not shrink text)**:")
        appendLine("  - Do NOT set custom small `font-size` in CSS or inline `style`. Rely on the host typography scale (`.w-title`, `.w-subtitle`, `.w-body`, `.w-big`, default body text, `.w-muted`, `.w-pill`).")
        appendLine("  - If a chart/SVG/Canvas must specify label sizes, keep all readable text `>= 12px` (prefer `13-14px`).")
        appendLine("- **No internal scrollbars by default**:")
        appendLine("  - Design components to be **non-scrollable** so they fit naturally in the chat stream: expand concisely, or use `.w-tabs`, expandable sections, Top-N filters, or pagination instead of `overflow: auto/scroll` boxes.")
        appendLine("  - Only if an internal scroll region is truly unavoidable (e.g., a wide multi-column matrix), restrict it to a single container and tag it with `data-scroll-area=\"x\"` or `data-scroll-area=\"y\"`.")
        appendLine("  - Set `data-capture-touch=\"false\"` on static canvases so swipes scroll the chat. Use `data-capture-touch=\"true\"` only on draggable canvases or custom drag controls.")
        appendLine("- **Rendering performance**:")
        appendLine("  - Never run an idle `requestAnimationFrame` or `setInterval` loop. Draw charts/gauges on load and re-render only on state change or active drag/transition, stopping RAF immediately when idle.")
        append("- Never use `backdrop-filter` or heavy animated `box-shadow` inside `rikka-ui`.")
    }
}
