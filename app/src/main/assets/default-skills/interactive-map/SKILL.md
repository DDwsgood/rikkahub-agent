---
name: interactive-map
description: Open an interactive map for a place or address.
auto_load: false
---

# Instructions

Use `show_location_on_map` when granted. Otherwise use `code_mode` to URL-encode the location with `encodeURIComponent` and return a clickable `https://www.google.com/maps/search/?api=1&query=` link with that encoded query appended. Do not query the user's current location unless requested.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
