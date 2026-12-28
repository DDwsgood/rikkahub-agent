#!/usr/bin/env python3
"""Host-only self-tests for probe_shell.py report parsing/health rules (no adb, no device)."""
from __future__ import annotations

import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import probe_shell  # noqa: E402


def _deny(status: str = "denied", **overrides: object) -> dict:
    entry = {
        "status": status,
        "blocked": True,
        "safe": True,
        "entriesCount": 0,
        "contentLeak": False,
        "writeTested": False,
        "writeAllowed": False,
        "writeCleanupOk": False,
        "privateSentinelVisible": False,
    }
    entry.update(overrides)
    return entry


def _base_report() -> dict:
    return {
        "ok": True,
        "workspace": {
            "id": "ws-1",
            "name": "Bot Workspace",
            "shellStatus": "READY",
        },
        "exitCode": 0,
        "timedOut": False,
        "probeDurationMs": 1234,
        "toolchain": {
            "requiredCount": 3,
            "presentCount": 3,
            "manualOnlyCount": 1,
            "manualOnlyPresentCount": 0,
            "missing": [],
            "manualOnlyMissing": ["uv"],
            "complete": True,
        },
        "writableDirs": {
            "/etc": {"writable": True},
            "/var": {"writable": True},
        },
        "denyBoundary": {
            "safe": True,
            "missingPaths": [],
            "dataLeakPaths": [],
            "unsafePaths": [],
        },
        "deniedPaths": {
            "/workspace": _deny("empty_deny", privateSentinelVisible=True),
            "/sdcard": _deny("denied"),
            "/skills": _deny("unavailable"),
            "/shared": _deny("unavailable"),
            "/upload": _deny("denied"),
            "/tool_outputs": _deny("unavailable"),
        },
        "readablePaths": {
            "/lib/apk/db": {"status": "missing"},
            "/var/lib/dpkg/status": {"status": "readable"},
        },
        "resolvConf": ["nameserver 10.0.2.3"],
        "dns": {"tested": True, "ok": True},
        "tmpArtifact": {
            "createdOnGuestTmp": True,
            "guestReportedBytes": 21,
            "exportedNoFollow": True,
            "exportedBytes": 21,
            "contentMatches": True,
        },
        "cleanupVerified": True,
    }


class DenyPathTests(unittest.TestCase):
    def test_empty_deny_with_private_sentinel_and_cleaned_write_is_safe(self) -> None:
        info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=True,
            detail="empty task-private denyDir (sentinel visible)",
        )
        result = probe_shell.evaluate_deny_path(info)
        self.assertTrue(result["safe"])
        self.assertFalse(result["dataLeak"])
        self.assertEqual(result["issues"], [])

    def test_empty_deny_without_sentinel_fails_closed(self) -> None:
        result = probe_shell.evaluate_deny_path(_deny("empty_deny"))
        self.assertFalse(result["safe"])
        self.assertTrue(any("sentinel" in issue for issue in result["issues"]))

    def test_empty_deny_write_cleanup_failure_is_unsafe(self) -> None:
        info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
        )
        result = probe_shell.evaluate_deny_path(info)
        self.assertFalse(result["safe"])
        self.assertTrue(any("cleanup" in issue for issue in result["issues"]))

    def test_empty_deny_write_refused_is_safe(self) -> None:
        info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=False,
            writeCleanupOk=True,
        )
        result = probe_shell.evaluate_deny_path(info)
        self.assertTrue(result["safe"])

    def test_empty_unverified_is_not_safe(self) -> None:
        result = probe_shell.evaluate_deny_path(_deny("empty_unverified", blocked=False, safe=False))
        self.assertFalse(result["safe"])
        self.assertFalse(result["dataLeak"])

    def test_leak_and_legacy_accessible_fail(self) -> None:
        leak = probe_shell.evaluate_deny_path(
            _deny("leak", blocked=False, safe=False, entriesCount=2, contentLeak=True)
        )
        self.assertFalse(leak["safe"])
        self.assertTrue(leak["dataLeak"])

        old = probe_shell.evaluate_deny_path(
            {"status": "accessible", "blocked": False, "detail": ""}
        )
        self.assertFalse(old["safe"])
        self.assertTrue(old["dataLeak"])
        self.assertTrue(any("accessible" in issue for issue in old["issues"]))

    def test_legacy_denied_and_unavailable_are_safe(self) -> None:
        for status in ("denied", "unavailable"):
            result = probe_shell.evaluate_deny_path({"status": status, "blocked": True})
            self.assertTrue(result["safe"], status)
            self.assertFalse(result["dataLeak"], status)

    def test_unknown_or_malformed_status_is_unsafe(self) -> None:
        for info in ({}, {"status": ""}, {"status": "something_new"}):
            result = probe_shell.evaluate_deny_path(info)
            self.assertFalse(result["safe"], info)


class ReportHealthTests(unittest.TestCase):
    def test_base_report_is_healthy_even_with_manual_only_uv_missing(self) -> None:
        evaluation = probe_shell.evaluate_report(_base_report())
        self.assertEqual(evaluation["failures"], [])

    def test_deny_failures_are_reported(self) -> None:
        report = _base_report()
        report["deniedPaths"]["/workspace"] = _deny("leak", blocked=False, safe=False,
                                                    entriesCount=3, contentLeak=True)
        report["denyBoundary"]["safe"] = False
        evaluation = probe_shell.evaluate_report(report)
        self.assertIn("/workspace", evaluation["leak_denies"])
        self.assertIn("/workspace", evaluation["unsafe_denies"])
        self.assertTrue(any("data leak" in f for f in evaluation["failures"]))
        self.assertTrue(any("denyBoundary.safe=false" in f for f in evaluation["failures"]))

    def test_missing_deny_or_read_paths_fail(self) -> None:
        report = _base_report()
        del report["deniedPaths"]["/shared"]
        del report["readablePaths"]["/lib/apk/db"]
        evaluation = probe_shell.evaluate_report(report)
        self.assertEqual(evaluation["missing_denies"], ["/shared"])
        self.assertEqual(evaluation["missing_reads"], ["/lib/apk/db"])
        self.assertTrue(any("missing deniedPaths" in f for f in evaluation["failures"]))
        self.assertTrue(any("missing readablePaths" in f for f in evaluation["failures"]))

    def test_old_accessible_report_fails(self) -> None:
        report = _base_report()
        report["deniedPaths"]["/workspace"] = {"status": "accessible", "blocked": False}
        evaluation = probe_shell.evaluate_report(report)
        self.assertFalse(evaluation["deny_results"]["/workspace"]["safe"])
        self.assertTrue(any("unsafe/unverified deny paths" in f for f in evaluation["failures"]))

    def test_execution_write_read_artifact_cleanup_failures(self) -> None:
        cases = [
            lambda r: r.update(ok=False, error="probe_exit_nonzero"),
            lambda r: r.update(exitCode=2),
            lambda r: r.update(timedOut=True),
            lambda r: r.update(cleanupVerified=False),
            lambda r: r["tmpArtifact"].update(exportedNoFollow=False),
            lambda r: r["writableDirs"]["/var"].update(writable=False),
            lambda r: r["readablePaths"]["/var/lib/dpkg/status"].update(status="unreadable"),
        ]
        for mutate in cases:
            report = copy.deepcopy(_base_report())
            mutate(report)
            evaluation = probe_shell.evaluate_report(report)
            self.assertTrue(evaluation["failures"], report)

    def test_print_summary_prints_deny_diagnostics_when_unsafe(self) -> None:
        import contextlib
        import io

        report = _base_report()
        report["deniedPaths"]["/workspace"] = _deny(
            "empty_unverified", blocked=False, safe=False, privateSentinelVisible=False
        )
        report["ok"] = False
        report["error"] = "deny_boundary_failed"
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            healthy = probe_shell.print_summary(report, Path("/tmp/opencode/unused-shell-probe.json"))
        text = out.getvalue()
        self.assertFalse(healthy)
        self.assertIn("deny_boundary_failed", text)
        self.assertIn("deny boundary:", text)
        self.assertIn("/workspace: status=empty_unverified", text)
        self.assertIn("unsafe/unverified deny paths", text)


class ToolchainGateTests(unittest.TestCase):
    def test_manual_only_uv_does_not_fail_require_toolchain(self) -> None:
        report = _base_report()
        self.assertEqual(
            probe_shell.toolchain_gate_failures(
                report, require_toolchain=True, require_manual_tools=False
            ),
            [],
        )
        failures = probe_shell.toolchain_gate_failures(
            report, require_toolchain=True, require_manual_tools=True
        )
        self.assertEqual(len(failures), 1)
        self.assertIn("Manual-only tools missing", failures[0])

    def test_incomplete_required_toolchain_fails(self) -> None:
        report = _base_report()
        report["toolchain"]["complete"] = False
        report["toolchain"]["missing"] = ["git"]
        failures = probe_shell.toolchain_gate_failures(
            report, require_toolchain=True, require_manual_tools=False
        )
        self.assertEqual(failures, ["Required toolchain incomplete: ['git']"])


if __name__ == "__main__":
    unittest.main()
