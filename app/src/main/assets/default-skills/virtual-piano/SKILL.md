---
name: virtual-piano
description: Create a playable 88-key virtual piano with synthesized note audio.
auto_load: false
---

# Instructions

Load [the standalone piano](assets/ui.html) using `use_skill` with `path: "assets/ui.html"`. Write its full HTML unchanged to `/tmp/piano.html` using `workspace_write_file`, then register a file artifact with `task_register_artifact`. Tell the user to open the page and tap the keys. No network or external scripts are needed.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
