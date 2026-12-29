---
name: qr-code
description: Generate a 512 × 512 QR code PNG locally for a URL.
auto_load: false
---

# Instructions

Use `workspace_shell` with Python and the `qrcode` package to encode the exact URL locally. Pass the URL as data, never interpolate it into shell code. Keep a four-module quiet zone, use integer module sizes and center the code on a 512 × 512 white canvas. Write `/tmp/qr.png` and register it as an image with `task_register_artifact`. If dependencies are missing, use a temporary pip target in `/tmp` with approval. Never submit the URL to an online QR service.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
