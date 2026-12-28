#!/usr/bin/env python3
"""Lightweight host-side self-test for diagnostic redaction helpers.

Uses only synthetic placeholder values (never real credentials). Run from anywhere:
    PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/_selftest_redaction.py
"""
from __future__ import annotations

import base64
import contextlib
import io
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
    parse_env_file,
    redact_json,
    redact_json_document,
    redact_json_text,
    redact_text,
    request_id_slug,
    write_private_bytes,
)
import push_config as push_config_module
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

    # Base64 / urlsafe-Base64 / unpadded encoding variants for sufficiently long secrets.
    b64_secret = "synthetic-secret-?>-12345"
    b64_form = base64.b64encode(b64_secret.encode("utf-8")).decode("ascii")
    b64_urlsafe = base64.urlsafe_b64encode(b64_secret.encode("utf-8")).decode("ascii")
    b64_unpadded = b64_form.rstrip("=")
    b64_urlsafe_unpadded = b64_urlsafe.rstrip("=")
    check(b64_form != b64_urlsafe, "test setup: expected urlsafe Base64 to differ")
    check(b64_unpadded != b64_form and b64_urlsafe_unpadded != b64_urlsafe,
          "test setup: expected padded Base64")
    b64_variants = build_redaction_variants([b64_secret])
    for form in (b64_form, b64_urlsafe, b64_unpadded, b64_urlsafe_unpadded):
        check(form in b64_variants, "Base64/urlsafe/unpadded variant missing")
    redacted, count = redact_text(
        f"std={b64_form} url={b64_urlsafe} unpad={b64_unpadded} url_unpad={b64_urlsafe_unpadded}",
        [b64_secret],
    )
    check(count >= 4, f"expected Base64 variant redactions, got {count}")
    for form in (b64_form, b64_urlsafe, b64_unpadded, b64_urlsafe_unpadded, b64_secret):
        check(form not in redacted, "Base64/urlsafe/unpadded secret leaked")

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
    parsed_mixed = json.loads(redacted)
    check(parsed_mixed["token"] == "***", "JSON serialized redaction corrupted structure")
    # Punctuation inside a secret query value is fully consumed without eating JSON quotes.
    punct_json = json.dumps({"url": "https://example.test/v1?token=part1,part2}"})
    redacted_punct, _ = redact_text(punct_json, [])
    parsed_punct = json.loads(redacted_punct)
    check("part1" not in redacted_punct and "part2" not in redacted_punct,
          "query secret punctuation suffixes leaked")
    check(parsed_punct["url"].endswith("token=***"), "query secret redaction corrupted JSON")

    # Escaped-slash JSON URLs, scheme-less // userinfo, and unencoded multi-@ userinfo.
    escaped_url = "https:\\/\\/escaped-user:escaped-pass@example.test\\/v1?token=escaped-query"
    redacted_url, _ = redact_text(f'{{"url": "{escaped_url}"}}', [])
    parsed_escaped = json.loads(redacted_url)
    for leaked in ("escaped-user", "escaped-pass", "escaped-query"):
        check(leaked not in redacted_url, "escaped-slash URL credential leaked")
    check("https:" in parsed_escaped["url"] and "example.test" in parsed_escaped["url"],
          "escaped-slash URL host should stay visible")
    protorel = "//proto-user:proto-pass@example.test/v1"
    redacted_proto, _ = redact_text(f"url={protorel}", [])
    check("proto-user" not in redacted_proto and "proto-pass" not in redacted_proto,
          "protocol-relative URL userinfo leaked")
    multi_at = "https://multi-user@example.test:multi-pass@target.test/v1"
    redacted_multi, _ = redact_text(multi_at, [])
    for leaked in ("multi-user", "multi-pass", "example.test"):
        check(leaked not in redacted_multi, "multi-@ URL userinfo leaked")
    check("target.test" in redacted_multi, "multi-@ URL host should remain visible")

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

    # Env-file comment handling (full-line + inline comments) and secret loading.
    with tempfile.TemporaryDirectory(prefix="rikkahub-env-selftest-") as env_tmp:
        env_path = Path(env_tmp) / ".env"
        env_path.write_text(
            "# comment line\n"
            "SYNTHETIC_ENV_FILE_API_KEY=envfile-secret-123 # trailing comment\n"
            "export SYNTHETIC_QUOTED_TOKEN=\"quoted-env-secret-456\"\n"
            "SYNTHETIC_QUOTED_COMMENT_TOKEN=\"quoted-comment-secret-789\" # trailing comment\n"
            "SYNTHETIC_SINGLE_QUOTED_TOKEN='single-quoted-secret-012' # another comment\n"
            "SYNTHETIC_ESCAPED_QUOTED_TOKEN=\"escaped-\\\"quote-secret-345\" # comment\n"
            "SYNTHETIC_UNKNOWN_ESCAPE_TOKEN=\"a\\qb\"\n"
            "SYNTHETIC_TRAILING_BACKSLASH_TOKEN=\"abc\\\n"
            "SYNTHETIC_UNTERMINATED_TOKEN=\"unterminated-secret\n"
            "PLAIN_VAR=plain-value\n",
            encoding="utf-8",
        )
        parsed_env = parse_env_file(env_path)
        check(parsed_env.get("SYNTHETIC_ENV_FILE_API_KEY") == "envfile-secret-123",
              "env-file inline comment parsing failed")
        check(parsed_env.get("SYNTHETIC_QUOTED_TOKEN") == "quoted-env-secret-456",
              "env-file quoted/export parsing failed")
        check(parsed_env.get("SYNTHETIC_QUOTED_COMMENT_TOKEN") == "quoted-comment-secret-789",
              "env-file quoted value with trailing comment parsing failed")
        check(parsed_env.get("SYNTHETIC_SINGLE_QUOTED_TOKEN") == "single-quoted-secret-012",
              "env-file single-quoted value with trailing comment parsing failed")
        check(parsed_env.get("SYNTHETIC_ESCAPED_QUOTED_TOKEN") == 'escaped-"quote-secret-345',
              "env-file escaped quote parsing failed")
        check(parsed_env.get("SYNTHETIC_UNKNOWN_ESCAPE_TOKEN") == "a\\qb",
              "env-file unknown escape did not preserve backslash+character")
        check(parsed_env.get("SYNTHETIC_TRAILING_BACKSLASH_TOKEN") == "abc\\",
              "env-file trailing backslash inside quotes was dropped")
        check(parsed_env.get("SYNTHETIC_UNTERMINATED_TOKEN") == "unterminated-secret",
              "env-file unterminated quote handling changed unexpectedly")
        quoted_comment_value = parsed_env.get("SYNTHETIC_QUOTED_COMMENT_TOKEN") or ""
        check(" #" not in quoted_comment_value and not quoted_comment_value.endswith("comment"),
              "env-file trailing comment leaked into quoted value")
        loaded_env_file = load_redaction_secrets(env_path)
        check("envfile-secret-123" in loaded_env_file, "env-file secret not loaded")
        check("quoted-env-secret-456" in loaded_env_file, "env-file quoted secret not loaded")
        check("quoted-comment-secret-789" in loaded_env_file, "env-file quoted+comment secret not loaded")
        check("single-quoted-secret-012" in loaded_env_file, "env-file single-quoted secret not loaded")

        # Generated-config dry-run passes loaded env secrets and stays valid JSON.
        dry_env_path = Path(env_tmp) / "dry.env"
        dry_env_path.write_text(
            "# synthetic dry-run env\n"
            "OLLAMA_CLOUD_API_KEY=dry-run-env-secret-789 # comment\n",
            encoding="utf-8",
        )
        saved_argv = sys.argv[:]
        out = io.StringIO()
        try:
            sys.argv = [
                "push_config.py",
                "--dry-run",
                "--env-file", str(dry_env_path),
                "--search", "none",
                "--base-url",
                "https://demo-user:demo-pass@example.test/v1?q=dry-run-env-secret-789&token=url-only-secret",
            ]
            with contextlib.redirect_stdout(out):
                rc = push_config_module.main()
        finally:
            sys.argv = saved_argv
        check(rc == 0, "push_config dry-run returned nonzero")
        lines = out.getvalue().splitlines()
        check(len(lines) >= 3, "push_config dry-run output missing JSON block")
        dry_stdout_json = "\n".join(lines[1:-1])
        parsed_dry = json.loads(dry_stdout_json)
        check(parsed_dry["providers"][0]["apiKey"] == "<set>", "dry-run apiKey not masked")
        for leaked in ("dry-run-env-secret-789", "demo-pass", "demo-user", "url-only-secret"):
            check(leaked not in out.getvalue(), "push_config dry-run leaked synthetic secret/URL credential")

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
    parsed_dry_config = json.loads(dry_text)
    check(parsed_dry_config["providers"][0]["name"] == "P", "dry-run JSON structure changed")
    for secret in (
        "synthetic-dry-key",
        "synthetic-dry-telegram",
        "dry-user",
        "dry-pass",
        "dry-query-secret",
    ):
        check(secret not in dry_text, "generated-config dry-run leaked a secret or URL credential")
    # Non-secret-named fields are still scrubbed when the value matches a loaded secret.
    non_secret_field_config = {
        "version": 1,
        "providers": [{
            "type": "openai", "name": "provider with loaded-secret-value",
            "baseUrl": "https://example.test/v1?q=loaded-secret-value",
        }],
    }
    dry_with_secrets = redact_dry_run_json(
        redact_json(non_secret_field_config), ["loaded-secret-value"],
    )
    json.loads(dry_with_secrets)
    check("loaded-secret-value" not in dry_with_secrets,
          "dry-run did not redact loaded secrets from non-secret fields")

    # Structured JSON redaction keeps output parseable even with escaped quotes in URL secrets.
    tricky = {
        "url": 'https://example.test/v1?token=part1"part2',
        "note": "value-containing loaded-secret-value",
        "apiKey": "raw-secret",
    }
    json_text, json_count = redact_json_text(redact_json(tricky), ["loaded-secret-value"])
    parsed_structured = json.loads(json_text)
    check(json_count >= 1, "structured JSON redaction did not replace loaded secret")
    check("loaded-secret-value" not in json_text and "part1" not in json_text,
          "structured JSON redaction leaked secret")
    check("part2" in parsed_structured["url"], "structured JSON redaction corrupted URL suffix")
    check(parsed_structured["apiKey"] == "<set>", "structured JSON redaction lost key masking")

    # collect_diagnostics.save_json equivalent: secret-named fields + keys/values are redacted and
    # the serialized document still parses directly with json.loads.
    diag_secret = "DIAGNOSTIC_ALPHA_12345"
    document_text, document_count = redact_json_document(
        {
            "apiKey": "raw-doc-secret",
            f"note-{diag_secret}": f"value {diag_secret}",
            "nested": [{"token": "raw-nested-secret"}],
        },
        [diag_secret],
    )
    document = json.loads(document_text)
    check(document_count >= 2, "redact_json_document did not count key/value redactions")
    check(diag_secret not in document_text, "redact_json_document leaked secret in key/value")
    check("raw-doc-secret" not in document_text and "raw-nested-secret" not in document_text,
          "redact_json_document leaked secret-key field")
    check(document["apiKey"] == "<set>" and "note-***" in document,
          "redact_json_document did not mask key or redact dict key")
    check(document["note-***"] == "value ***", "redact_json_document value redaction mismatch")
    check(document["nested"][0]["token"] == "<set>", "redact_json_document nested token mismatch")

    # Request ID file-slug helper stays filesystem-safe.
    simple_uuid = "0123456789abcdef0123456789abcdef"
    check(request_id_slug(simple_uuid) == simple_uuid, "plain UUID slug changed")
    weird = "manual ping/../x y*?"
    slug = request_id_slug(weird)
    check(slug is not None and len(slug) <= 64 and all(c.isalnum() or c in "._-" for c in slug),
          f"unsafe request slug: {slug!r}")
    check(request_id_slug("   ") is None, "blank request id should have no slug")

    # Private file writer creates 0600 files, refuses symlinks (leaf and parents), and removes
    # newly created files when a post-open step fails.
    with tempfile.TemporaryDirectory(prefix="rikkahub-redact-selftest-") as tmp:
        target = Path(tmp) / "screencap.png"
        write_private_bytes(target, b"synthetic-png-bytes")
        check((target.stat().st_mode & 0o777) == 0o600, "write_private_bytes did not create 0600 file")
        check(target.read_bytes() == b"synthetic-png-bytes", "write_private_bytes content mismatch")
        nested = Path(tmp) / "new-parent" / "child.bin"
        write_private_bytes(nested, b"nested")
        check(nested.read_bytes() == b"nested", "write_private_bytes failed to create nested file")
        check((nested.parent.stat().st_mode & 0o777) == 0o700,
              "write_private_bytes created parent with loose permissions")
        victim = Path(tmp) / "victim.txt"
        victim.write_text("unchanged", encoding="utf-8")
        link = Path(tmp) / "link.png"
        link.symlink_to(victim)
        try:
            write_private_bytes(link, b"overwritten")
            raise AssertionError("write_private_bytes followed a symlink")
        except OSError:
            pass
        check(victim.read_text(encoding="utf-8") == "unchanged",
              "write_private_bytes modified symlink target")
        check(link.is_symlink(), "write_private_bytes replaced symlink unexpectedly")

        real_parent = Path(tmp) / "real-parent"
        real_parent.mkdir()
        linked_parent = Path(tmp) / "linked-parent"
        linked_parent.symlink_to(real_parent)
        try:
            write_private_bytes(linked_parent / "secret.bin", b"nope")
            raise AssertionError("write_private_bytes followed a symlinked parent")
        except OSError:
            pass
        check(not (real_parent / "secret.bin").exists(),
              "write_private_bytes wrote through symlinked parent")

        cleanup_target = Path(tmp) / "fchmod-fail.bin"
        real_fchmod = os.fchmod
        try:
            def failing_fchmod(fd, mode):
                raise OSError("injected fchmod failure")

            os.fchmod = failing_fchmod
            try:
                write_private_bytes(cleanup_target, b"partial")
                raise AssertionError("write_private_bytes ignored fchmod failure")
            except OSError:
                pass
        finally:
            os.fchmod = real_fchmod
        check(not cleanup_target.exists(),
              "write_private_bytes left a newly created file after fchmod failure")

        # Existing files are replaced atomically: a mid-write failure preserves old content/mode
        # and cleans the temporary file, while a successful overwrite enforces mode 0600.
        existing_target = Path(tmp) / "existing.bin"
        existing_target.write_bytes(b"old-bytes")
        os.chmod(existing_target, 0o644)
        real_fsync = os.fsync
        try:
            def failing_fsync(fd):
                raise OSError("injected fsync failure")

            os.fsync = failing_fsync
            try:
                write_private_bytes(existing_target, b"new-bytes")
                raise AssertionError("write_private_bytes ignored fsync failure")
            except OSError:
                pass
        finally:
            os.fsync = real_fsync
        check(existing_target.read_bytes() == b"old-bytes",
              "failed atomic overwrite truncated or changed existing target")
        check((existing_target.stat().st_mode & 0o777) == 0o644,
              "failed atomic overwrite changed existing target mode")
        leftovers = [p.name for p in Path(tmp).iterdir() if p.name.startswith(".existing.bin.")]
        check(not leftovers, f"failed atomic overwrite left temp file(s): {leftovers}")
        write_private_bytes(existing_target, b"new-bytes")
        check(existing_target.read_bytes() == b"new-bytes",
              "atomic overwrite did not replace existing target content")
        check((existing_target.stat().st_mode & 0o777) == 0o600,
              "atomic overwrite did not enforce 0600 mode")

    # --config-json dry-run warning must redact secret-looking unknown key names.
    with tempfile.TemporaryDirectory(prefix="rikkahub-warn-selftest-") as tmp:
        warn_env = Path(tmp) / "warn.env"
        warn_env.write_text(
            "SYNTHETIC_WARN_API_KEY=warn-key-secret-123\n",
            encoding="utf-8",
        )
        warn_config = Path(tmp) / "config.json"
        warn_config.write_text(
            json.dumps({
                "version": 1,
                "warn-key-secret-123": "ignored unknown value",
            }),
            encoding="utf-8",
        )
        saved_argv = sys.argv[:]
        out = io.StringIO()
        err = io.StringIO()
        try:
            sys.argv = [
                "push_config.py",
                "--dry-run",
                "--env-file", str(warn_env),
                "--config-json", str(warn_config),
            ]
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                rc = push_config_module.main()
        finally:
            sys.argv = saved_argv
        check(rc == 0, "push_config config-json dry-run returned nonzero")
        combined = out.getvalue() + err.getvalue()
        check("warn-key-secret-123" not in combined,
              "config-json unknown key name leaked a loaded secret")
        check("***" in err.getvalue(), "unknown key warning was not redacted")

    print("redaction selftest OK")


if __name__ == "__main__":
    try:
        run()
    except AssertionError as exc:
        print(f"redaction selftest FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
