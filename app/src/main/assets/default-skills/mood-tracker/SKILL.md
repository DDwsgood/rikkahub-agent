---
name: mood-tracker
description: Log daily mood scores and comments in a private workspace file and summarize trends.
auto_load: false
---

# Instructions

Use a persistent workspace only with the user's consent. Store a JSON object keyed by local ISO date in `/workspace/mood-tracker/entries.json`; each value contains a score from 1 to 10 and an optional comment. Read the file before editing, preserve unrelated entries and verify each write. Ask before replacing a different entry on the same date or clearing all data. If persistence is unavailable, clearly say so and offer a one-time export.

For history, charts and summaries, use `code_mode` on the requested date range; distinguish missing days from zero scores. Export only on request. Keep all data local. Legacy browser storage is separate: for older entries ask for an exported JSON file and confirm before merging it. Never claim to have read or changed browser storage.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
