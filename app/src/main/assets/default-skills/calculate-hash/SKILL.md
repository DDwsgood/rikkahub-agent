---
name: calculate-hash
description: Compute a text digest locally with Code Mode.
auto_load: false
---

# Instructions

Use `code_mode` with `new TextEncoder().encode(text)` and `await crypto.subtle.digest(algorithm, bytes)`. Return the bytes as lowercase, two-digit hexadecimal pairs. Preserve whitespace and Unicode exactly. Default to SHA-1 for this skill unless the user specifies a different supported digest. Never send the input to an external service.

## Attribution

Ported from [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) under the Apache-2.0 licence. Original copyright Google LLC.
