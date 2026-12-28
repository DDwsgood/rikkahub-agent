#!/usr/bin/env python3
"""Lightweight host-side self-test for diagnostic redaction helpers.

Uses only synthetic placeholder values (never real credentials). Run from anywhere:
    python3 scripts/device-debug/_selftest_redaction.py
"""
from __future__ import annotations

import json
import sys
from urllib.parse import quote, quote_plus

from _common import (
    build_redaction_variants,
    extract_json_secrets,
    redact_json,
    redact_text,
    request_id_slug,
)
from push_config import safe_config_summary


def check(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def run() -> None:
    alnum = "TESTKEYalpha1234567890"
    colon = "123456:AbCdEf_TEST-token-98765"
    quoted = 'synth"quote\\slash-value-42'
    short_value = "pass1234"

    secrets = [alnum, colon, quoted, short_value]

    # Raw replacement, multiple values, longest-first (no partial double counting).
    text = f"a={alnum} b={colon} c={quoted} d={short_value}"
    redacted, count = redact_text(text, secrets)
    check(count == 4, f"expected 4 raw redactions, got {count}: {redacted}")
    for secret in secrets:
        check(secret not in redacted, "raw secret leaked after redaction")

    # URL-encoded forms (quote and quote_plus) for the colon-containing token.
    url_forms = [
        quote(colon, safe=""),
        quote_plus(colon),
        quote(alnum, safe=""),
        quote_plus(alnum),
    ]
    payload = " ".join(url_forms)
    redacted, count = redact_text(payload, [alnum, colon])
    check(count == len(url_forms), f"expected URL-encoded redactions, got {count}")
    for form in url_forms:
        check(form not in redacted, "URL-encoded secret leaked")

    # JSON-escaped forms.
    json_escaped_colon = json.dumps(colon)[1:-1]
    json_escaped_quoted = json.dumps(quoted)[1:-1]
    json_payload = json.dumps({"a": colon, "b": quoted})
    redacted, count = redact_text(json_payload, [colon, quoted])
    check(count >= 2, f"expected JSON-escaped redactions, got {count}")
    check(json_escaped_colon not in redacted and colon not in redacted, "JSON-escaped colon token leaked")
    check(json_escaped_quoted not in redacted and quoted not in redacted, "JSON-escaped quote token leaked")

    # Case variants for sufficiently long, non-numeric secrets.
    mixed = "MixedCaseToken12345"
    redacted, count = redact_text(f"{mixed} {mixed.lower()} {mixed.upper()}", [mixed])
    check(count == 3, f"expected 3 case-variant redactions, got {count}")
    check("mixedcasetoken" not in redacted.lower(), "case variant leaked")
    variants = build_redaction_variants([mixed])
    check(any(v == mixed.lower() for v in variants) and any(v == mixed.upper() for v in variants),
          "case variants missing from expansion")
    # Short values and ordinary prose are not over-redacted by case expansion.
    plain = "This is ordinary diagnostic text with no credentials."
    redacted_plain, count_plain = redact_text(plain, ["pass1234"])
    check(count_plain == 0 and redacted_plain == plain, "ordinary text was over-redacted")
    check(build_redaction_variants(["12345678"]) == ["12345678"], "numeric value should not get case variants")

    # Bearer and sk- patterns.
    bearer = "Authorization: Bearer abcdefghijklmnop1234567890"
    sk = "key=sk-synthetic1234567890abcdef"
    redacted, count = redact_text(f"{bearer}\n{sk}", [])
    check(count == 2, f"expected Bearer/sk pattern redactions, got {count}")
    check("abcdefghijklmnop" not in redacted and "sk-synthetic" not in redacted, "pattern secret leaked")

    # Multiple secrets sorted by length descending: a longer secret containing a shorter one.
    long_secret = "longsecret1234567890"
    inner_secret = "1234567890"
    redacted, count = redact_text(long_secret, [inner_secret, long_secret])
    check(count == 1 and redacted == "***", f"longest-first replacement failed: {redacted!r}, count={count}")

    # JSON redaction masks known secret keys and leaves non-secret fields intact.
    obj = {"apiKey": "synthetic-key", "token": "", "name": "ok", "nested": [{"password": "x"}]}
    masked = redact_json(obj)
    check(masked["apiKey"] == "<set>" and masked["token"] == "<empty>" and masked["name"] == "ok",
          "redact_json did not mask secret keys")
    check(masked["nested"][0]["password"] == "<set>", "nested secret key not masked")

    # Config secret extraction only collects secret-key string values.
    extracted = extract_json_secrets({
        "providers": [{"apiKey": "synthetic-provider-key", "name": "P"}],
        "telegram": {"token": "synthetic-telegram-token"},
        "note": "not under a secret key",
    })
    check("synthetic-provider-key" in extracted and "synthetic-telegram-token" in extracted,
          "extract_json_secrets missed a secret key")
    check("not under a secret key" not in extracted, "extract_json_secrets collected a non-secret field")

    # config-json dry-run summary must not echo unknown secret values.
    config = {
        "version": 1,
        "providers": [{
            "type": "openai", "id": "uuid", "name": "p",
            "baseUrl": "https://example.test/v1?key=url-secret-value",
            "apiKey": "synthetic-api-key", "models": [{"id": "m1", "modelId": "m"}],
            "extraSecret": "unknown-nested-secret-value",
        }],
        "telegram": {"token": "synthetic-telegram-token"},
        "customSecretField": "unknown-top-level-secret-value",
    }
    summary, unknown = safe_config_summary(config)
    summary_text = json.dumps(summary, ensure_ascii=False)
    for secret in (
        "synthetic-api-key",
        "synthetic-telegram-token",
        "unknown-nested-secret-value",
        "unknown-top-level-secret-value",
        "url-secret-value",
    ):
        check(secret not in summary_text, "safe_config_summary leaked a secret or unknown field value")
    check(any("extraSecret" in key for key in unknown), "unknown nested key not reported")
    check("customSecretField" in unknown, "unknown top-level key not reported")

    # Request ID file-slug helper stays filesystem-safe.
    simple_uuid = "0123456789abcdef0123456789abcdef"
    check(request_id_slug(simple_uuid) == simple_uuid, "plain UUID slug changed")
    weird = "manual ping/../x y*?"
    slug = request_id_slug(weird)
    check(slug is not None and len(slug) <= 64 and all(c.isalnum() or c in "._-" for c in slug),
          f"unsafe request slug: {slug!r}")
    check(request_id_slug("   ") is None, "blank request id should have no slug")

    print("redaction selftest OK")


if __name__ == "__main__":
    try:
        run()
    except AssertionError as exc:
        print(f"redaction selftest FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
