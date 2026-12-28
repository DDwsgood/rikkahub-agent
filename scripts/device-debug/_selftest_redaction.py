#!/usr/bin/env python3
"""Lightweight host-side self-test for diagnostic redaction helpers.

Uses only synthetic placeholder values (never real credentials). Run from anywhere:
    PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/_selftest_redaction.py
"""
from __future__ import annotations

import base64
import json
import os
import sys
import tempfile
from pathlib import Path
from urllib.parse import quote, quote_plus

from _common import (
    build_redaction_variants,
    extract_json_secrets,
    load_redaction_secrets,
    redact_json,
    redact_text,
    request_id_slug,
    write_private_bytes,
)
from push_config import redact_dry_run_json, safe_config_summary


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

    # Lowercase percent-hex encoding variant.
    upper_percent = quote(colon, safe="")
    lower_percent = upper_percent.replace("%3A", "%3a")
    check(lower_percent != upper_percent, "test setup: expected lowercase percent variant")
    check(lower_percent in build_redaction_variants([colon]), "lowercase percent variant missing")
    lower_payload = f"encoded={lower_percent} tail"
    redacted, count = redact_text(lower_payload, [colon])
    check(count >= 1 and lower_percent not in redacted and colon not in redacted,
          "lowercase percent-encoded secret leaked")

    # JSON-escaped forms, including other escape forms (slash/unicode uppercase hex).
    json_escaped_colon = json.dumps(colon)[1:-1]
    json_escaped_quoted = json.dumps(quoted)[1:-1]
    json_payload = json.dumps({"a": colon, "b": quoted})
    redacted, count = redact_text(json_payload, [colon, quoted])
    check(count >= 2, f"expected JSON-escaped redactions, got {count}")
    check(json_escaped_colon not in redacted and colon not in redacted, "JSON-escaped colon token leaked")
    check(json_escaped_quoted not in redacted and quoted not in redacted, "JSON-escaped quote token leaked")

    slash_secret = "slash/secret-12345"
    slash_escaped = json.dumps(slash_secret)[1:-1].replace("/", "\\/")
    check(slash_escaped in build_redaction_variants([slash_secret]), "slash-escaped JSON variant missing")
    redacted, _ = redact_text(f"json={slash_escaped}", [slash_secret])
    check(slash_escaped not in redacted, "slash-escaped JSON secret leaked")

    unicode_secret = "é-secret-12345"
    unicode_escaped = json.dumps(unicode_secret)[1:-1]
    unicode_upper = unicode_escaped.replace("\\u00e9", "\\u00E9")
    check(unicode_upper != unicode_escaped, "test setup: expected unicode escape")
    check(unicode_upper in build_redaction_variants([unicode_secret]), "uppercase unicode escape variant missing")
    redacted, _ = redact_text(f"u={unicode_upper}", [unicode_secret])
    check(unicode_upper not in redacted, "unicode-escaped JSON secret leaked")

    # Base64 encoding variant for sufficiently long secrets.
    b64_secret = "LongSyntheticSecretValue987654"
    b64_form = base64.b64encode(b64_secret.encode("utf-8")).decode("ascii")
    check(b64_form in build_redaction_variants([b64_secret]), "Base64 variant missing")
    redacted, count = redact_text(f"encoded={b64_form}", [b64_secret])
    check(count >= 1 and b64_form not in redacted and b64_secret not in redacted,
          "Base64-encoded secret leaked")

    # Case variants for letter-containing secrets (including shorter than 8 chars).
    mixed = "MixedCaseToken12345"
    redacted, count = redact_text(f"{mixed} {mixed.lower()} {mixed.upper()}", [mixed])
    check(count == 3, f"expected 3 case-variant redactions, got {count}")
    check("mixedcasetoken" not in redacted.lower(), "case variant leaked")
    variants = build_redaction_variants([mixed])
    check(any(v == mixed.lower() for v in variants) and any(v == mixed.upper() for v in variants),
          "case variants missing from expansion")
    short_mixed = "Ab12cd"
    redacted, count = redact_text(f"{short_mixed} {short_mixed.lower()} {short_mixed.upper()}", [short_mixed])
    check(count == 3, f"expected short case-variant redactions, got {count}")

    # Short secret strategy: letter-containing 3-char secrets are redacted; common words,
    # pure short numbers, and <3 char values are not over-redacted.
    redacted, count = redact_text("v=a1b w=xyz", ["a1b", "xyz"])
    check(count == 2 and "a1b" not in redacted and "xyz" not in redacted,
          "short letter-containing secrets were not redacted")
    plain = "This is ordinary diagnostic text with no credentials."
    redacted_plain, count_plain = redact_text(plain, ["pass1234"])
    check(count_plain == 0 and redacted_plain == plain, "ordinary text was over-redacted")
    redacted_short, count_short = redact_text("true story 123", ["true", "123", "ab"])
    check(count_short == 0 and redacted_short == "true story 123",
          "common/short non-secret values were over-redacted")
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

    # URL/JSON mixed payload: loaded secret variants, URL userinfo, and query secrets.
    userinfo_url = "https://demo-user:demo-pass@example.test/v1?api_key=query-secret-value&x=1"
    mixed_payload = json.dumps({
        "url": userinfo_url,
        "token": colon,
        "encoded": upper_percent,
        "lower": lower_percent,
    })
    redacted, count = redact_text(mixed_payload, [colon])
    check(count >= 4, f"expected multiple mixed redactions, got {count}")
    for leaked in (
        "demo-user:demo-pass",
        "query-secret-value",
        colon,
        upper_percent,
        lower_percent,
    ):
        check(leaked not in redacted, "URL/JSON mixed secret leaked")

    # JSON redaction masks known/pattern secret keys, preserves presence booleans, and leaves
    # non-secret fields intact.
    obj = {
        "apiKey": "synthetic-key",
        "token": "",
        "proxyPassword": "synthetic-proxy-pass",
        "telegramToken": "synthetic-telegram-token",
        "authorization": "Bearer synthetic-auth",
        "hasApiKey": True,
        "tokenSet": False,
        "name": "ok",
        "nested": [{"password": "x"}],
    }
    masked = redact_json(obj)
    check(masked["apiKey"] == "<set>" and masked["token"] == "<empty>" and masked["name"] == "ok",
          "redact_json did not mask secret keys")
    check(masked["proxyPassword"] == "<set>" and masked["telegramToken"] == "<set>",
          "redact_json missed substring secret keys")
    check(masked["authorization"] == "<set>", "redact_json missed authorization key")
    check(masked["hasApiKey"] is True and masked["tokenSet"] is False,
          "redact_json changed presence boolean flags")
    check(masked["nested"][0]["password"] == "<set>", "nested secret key not masked")

    # Config secret extraction collects secret-key string values (including substring keys).
    extracted = extract_json_secrets({
        "providers": [{"apiKey": "synthetic-provider-key", "name": "P"}],
        "telegram": {"token": "synthetic-telegram-token"},
        "proxy": {"proxyPassword": "synthetic-proxy-password", "telegramToken": "synthetic-extra-token"},
        "note": "not under a secret key",
    })
    for expected in (
        "synthetic-provider-key",
        "synthetic-telegram-token",
        "synthetic-proxy-password",
        "synthetic-extra-token",
    ):
        check(expected in extracted, "extract_json_secrets missed a secret key")
    check("not under a secret key" not in extracted, "extract_json_secrets collected a non-secret field")

    # Environment-variable secret sources: default regex match across all env vars, explicit
    # names compatibility, and stoplist/common values not over-redacted.
    env_keys = [
        "SYNTHETIC_PROVIDER_API_KEY",
        "SYNTHETIC_PROXY_PASSWORD",
        "SYNTHETIC_PLAIN_VAR",
        "TOKENIZERS_PARALLELISM",
    ]
    saved_env = {key: os.environ.get(key) for key in env_keys}
    try:
        os.environ["SYNTHETIC_PROVIDER_API_KEY"] = "env-api-secret-123"
        os.environ["SYNTHETIC_PROXY_PASSWORD"] = "env-proxy-pass-456"
        os.environ["SYNTHETIC_PLAIN_VAR"] = "plain-env-secret-789"
        os.environ["TOKENIZERS_PARALLELISM"] = "false"
        loaded_default = load_redaction_secrets(None)
        check("env-api-secret-123" in loaded_default, "default env regex loading missed API key")
        check("env-proxy-pass-456" in loaded_default, "default env regex loading missed proxy password")
        check("false" not in loaded_default, "common boolean env value was loaded as a secret")
        check("plain-env-secret-789" not in loaded_default, "non-secret-looking env name was loaded")
        loaded_explicit = load_redaction_secrets(None, extra_env_names=["SYNTHETIC_PLAIN_VAR"])
        check("plain-env-secret-789" in loaded_explicit, "explicit env name compatibility failed")
    finally:
        for key, old_value in saved_env.items():
            if old_value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = old_value

    # config-json dry-run summary must not echo unknown secret values.
    config = {
        "version": 1,
        "providers": [{
            "type": "openai", "id": "uuid", "name": "p",
            "baseUrl": "https://userinfo-user:userinfo-pass@example.test/v1?key=url-secret-value",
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
        "userinfo-user",
        "userinfo-pass",
    ):
        check(secret not in summary_text, "safe_config_summary leaked a secret or unknown field value")
    check(any("extraSecret" in key for key in unknown), "unknown nested key not reported")
    check("customSecretField" in unknown, "unknown top-level key not reported")

    # Generated-config dry-run summary redacts userinfo/query credentials in baseUrl.
    dry_config = {
        "version": 1,
        "providers": [{
            "type": "openai", "name": "P", "apiKey": "synthetic-dry-key",
            "baseUrl": "https://dry-user:dry-pass@example.test/v1?token=dry-query-secret",
        }],
        "telegram": {"token": "synthetic-dry-telegram"},
    }
    dry_text = redact_dry_run_json(redact_json(dry_config))
    for secret in (
        "synthetic-dry-key",
        "synthetic-dry-telegram",
        "dry-user",
        "dry-pass",
        "dry-query-secret",
    ):
        check(secret not in dry_text, "generated-config dry-run leaked a secret or URL credential")

    # Request ID file-slug helper stays filesystem-safe.
    simple_uuid = "0123456789abcdef0123456789abcdef"
    check(request_id_slug(simple_uuid) == simple_uuid, "plain UUID slug changed")
    weird = "manual ping/../x y*?"
    slug = request_id_slug(weird)
    check(slug is not None and len(slug) <= 64 and all(c.isalnum() or c in "._-" for c in slug),
          f"unsafe request slug: {slug!r}")
    check(request_id_slug("   ") is None, "blank request id should have no slug")

    # Private file writer creates 0600 files atomically enough for screenshot output.
    with tempfile.TemporaryDirectory(prefix="rikkahub-redact-selftest-") as tmp:
        target = Path(tmp) / "screencap.png"
        write_private_bytes(target, b"synthetic-png-bytes")
        check((target.stat().st_mode & 0o777) == 0o600, "write_private_bytes did not create 0600 file")
        check(target.read_bytes() == b"synthetic-png-bytes", "write_private_bytes content mismatch")

    print("redaction selftest OK")


if __name__ == "__main__":
    try:
        run()
    except AssertionError as exc:
        print(f"redaction selftest FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
