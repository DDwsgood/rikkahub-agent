---
name: query-wikipedia
description: Find a Wikipedia article and summarize its introduction and infobox.
auto_load: false
---

# Instructions

Use `search_web` to locate the article in the requested language, then `web_fetch` or `web_extract` to read it. Resolve ambiguous matches using the user's context. Report only facts present in the retrieved introduction and infobox. Include the article link. If retrieval fails, say which information could not be verified.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
