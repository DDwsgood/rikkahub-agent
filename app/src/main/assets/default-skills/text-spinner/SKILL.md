---
name: text-spinner
description: Create an interactive HTML page displaying a spinning text label.
auto_load: false
---

# Instructions

Read [the HTML template](assets/webview.html) using `use_skill` with `path: "assets/webview.html"`. In the template, replace the default `3D LABEL` string literal with the user's label encoded as a JSON string, escaping `<` as `\u003c`. Preserve `textContent`. Write the page as `/tmp/spinner.html` using `workspace_write_file` and register it as a file artifact with `task_register_artifact`.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
