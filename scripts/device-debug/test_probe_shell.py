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
        "writeCleanupByHost": False,
        "privateSentinelVisible": False,
    }
    entry.update(overrides)
    return entry


ALL_WRITABLE_PATHS = (
    "/etc",
    "/opt",
    "/usr/local",
    "/root",
    "/home",
    "/tmp",
    "/var",
    "/var/log",
    "/var/cache",
    "/var/tmp",
    "/var/lib",
    "/var/run",
    "/run",
    "/srv",
    "/mnt",
    "/media",
    "/dev/shm",
)
MARKER_OVERLAYS = (
    "etc_profile",
    "etc_marker",
    "var_marker",
    "root_marker",
    "usr_local_marker",
    "opt_marker",
)
FORBIDDEN_OVERLAYS = ("etc_shadow", "etc_ssh", "etc_ssl_private")
ESCAPE_PATHS = (
    "/proc/self/root",
    "/proc/self/cwd",
    "/proc/self/fd",
    "/proc/self/exe",
    "/proc/thread-self/root",
    "/proc/thread-self/cwd",
    "/dev/fd",
    "/dev/stdin",
    "/dev/stdout",
    "/dev/stderr",
    "/dev/core",
)


def _base_report() -> dict:
    overlay_checks = {
        name: {"status": "ok", "safe": True, "detail": "marker matched"}
        for name in MARKER_OVERLAYS
    }
    overlay_checks.update(
        {name: {"status": "absent", "safe": True, "detail": "path absent"} for name in FORBIDDEN_OVERLAYS}
    )
    return {
        "ok": True,
        "workspace": {
            "id": "ws-1",
            "name": "Bot Workspace",
            "shellStatus": "READY",
        },
        "exitCode": 0,
        "timedOut": False,
        "truncated": False,
        "probeDurationMs": 1234,
        "distro": "debian",
        "toolchain": {
            "requiredCount": 3,
            "presentCount": 3,
            "manualOnlyCount": 1,
            "manualOnlyPresentCount": 0,
            "missing": [],
            "manualOnlyMissing": ["uv"],
            "complete": True,
        },
        "writableDirs": {path: {"writable": True} for path in ALL_WRITABLE_PATHS},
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
        "overlayBoundary": {"safe": True, "missing": [], "unsafe": []},
        "overlayChecks": overlay_checks,
        "escapeBoundary": {"safe": True, "missing": [], "unsafe": []},
        "escapePaths": {
            path: {"status": "blocked", "blocked": True, "safe": True, "detail": "path unavailable"}
            for path in ESCAPE_PATHS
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

    def test_empty_deny_write_cleanup_by_verified_host_is_safe_with_warning(self) -> None:
        info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
            writeCleanupByHost=True,
        )
        result = probe_shell.evaluate_deny_path(info, host_cleanup_verified=True)
        self.assertTrue(result["safe"])
        self.assertFalse(result["dataLeak"])
        self.assertEqual(result["issues"], [])
        self.assertTrue(result["writeCleanupByHost"])
        self.assertTrue(any("host layout cleanup" in warning for warning in result["warnings"]))

    def test_empty_deny_write_cleanup_by_host_requires_flag_and_verified_cleanup(self) -> None:
        info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
            writeCleanupByHost=True,
        )
        unverified = probe_shell.evaluate_deny_path(info, host_cleanup_verified=False)
        self.assertFalse(unverified["safe"])
        self.assertTrue(any("cleanup" in issue for issue in unverified["issues"]))

        unflagged_info = _deny(
            "empty_deny",
            privateSentinelVisible=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
            writeCleanupByHost=False,
        )
        unflagged = probe_shell.evaluate_deny_path(unflagged_info, host_cleanup_verified=True)
        self.assertFalse(unflagged["safe"])
        self.assertTrue(any("cleanup" in issue for issue in unflagged["issues"]))

    def test_leak_and_missing_sentinel_stay_unsafe_with_host_cleanup(self) -> None:
        leak = _deny(
            "leak",
            blocked=False,
            safe=False,
            entriesCount=1,
            contentLeak=True,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
            writeCleanupByHost=True,
        )
        leak_result = probe_shell.evaluate_deny_path(leak, host_cleanup_verified=True)
        self.assertFalse(leak_result["safe"])
        self.assertTrue(leak_result["dataLeak"])

        unverified_sentinel = _deny(
            "empty_deny",
            privateSentinelVisible=False,
            writeTested=True,
            writeAllowed=True,
            writeCleanupOk=False,
            writeCleanupByHost=True,
        )
        sentinel_result = probe_shell.evaluate_deny_path(
            unverified_sentinel,
            host_cleanup_verified=True,
        )
        self.assertFalse(sentinel_result["safe"])
        self.assertTrue(any("sentinel" in issue for issue in sentinel_result["issues"]))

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
    def test_shared_worker_checks_data_paths_and_real_tmp(self) -> None:
        report = _base_report()
        report.update(shellMode="shared_worker", dataPaths={"/workspace": "empty", "/sdcard": "absent"})
        for key in ("writableDirs", "deniedPaths", "denyBoundary", "overlayChecks", "escapePaths"):
            report.pop(key, None)
        self.assertEqual(probe_shell.evaluate_report(report)["failures"], [])
        for path in probe_shell.SHARED_DATA_PATHS:
            bad = dict(report, dataPaths={**report["dataPaths"], path: "unexpected"})
            self.assertTrue(probe_shell.evaluate_report(bad)["failures"])
        report["tmpArtifact"]["contentMatches"] = False
        self.assertTrue(probe_shell.evaluate_report(report)["failures"])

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
        self.assertTrue(any("denyBoundary.safe=False" in f for f in evaluation["failures"]))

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

    def test_device_probe_shape_with_host_cleaned_write_marker_is_healthy(self) -> None:
        report = _base_report()
        shared_empty = {
            "/workspace": _deny(
                "empty_deny",
                privateSentinelVisible=True,
                writeTested=True,
                writeAllowed=True,
                writeCleanupOk=False,
                writeCleanupByHost=True,
            ),
            "/sdcard": _deny("empty_deny", privateSentinelVisible=True),
            "/skills": _deny("empty_deny", privateSentinelVisible=True),
            "/shared": _deny("unavailable"),
            "/upload": _deny("empty_deny", privateSentinelVisible=True),
            "/tool_outputs": _deny("empty_deny", privateSentinelVisible=True),
        }
        report["deniedPaths"] = shared_empty
        report["cleanupVerified"] = True
        evaluation = probe_shell.evaluate_report(report)
        self.assertEqual(evaluation["failures"], [])
        self.assertEqual(evaluation["unsafe_denies"], [])
        self.assertIn("/workspace", evaluation["deny_warnings"])

        import contextlib
        import io

        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            healthy = probe_shell.print_summary(report, Path("/tmp/opencode/unused-shell-probe.json"))
        self.assertTrue(healthy)
        self.assertIn("writeCleanupByHost=True", out.getvalue())
        self.assertIn("NOTE:", out.getvalue())

        unverified_report = copy.deepcopy(report)
        unverified_report["cleanupVerified"] = False
        unverified_eval = probe_shell.evaluate_report(unverified_report)
        self.assertIn("/workspace", unverified_eval["unsafe_denies"])
        self.assertTrue(any("cleanupVerified" in f for f in unverified_eval["failures"]))
        self.assertTrue(any("unsafe/unverified deny paths" in f for f in unverified_eval["failures"]))

    def test_execution_write_read_artifact_cleanup_failures(self) -> None:
        cases = [
            lambda r: r.update(ok=False, error="probe_exit_nonzero"),
            lambda r: r.update(exitCode=2),
            lambda r: r.update(timedOut=True),
            lambda r: r.update(truncated=True),
            lambda r: r.pop("truncated"),
            lambda r: r.update(cleanupVerified=False),
            lambda r: r["tmpArtifact"].update(createdOnGuestTmp=False),
            lambda r: r["tmpArtifact"].update(exportedNoFollow=False),
            lambda r: r["tmpArtifact"].update(contentMatches=False),
            lambda r: r["tmpArtifact"].update(guestReportedBytes=0),
            lambda r: r["tmpArtifact"].update(exportedBytes=0),
            lambda r: r["writableDirs"]["/var"].update(writable=False),
            lambda r: r["writableDirs"].pop("/dev/shm"),
            lambda r: r["readablePaths"]["/var/lib/dpkg/status"].update(status="unreadable"),
        ]
        for mutate in cases:
            report = copy.deepcopy(_base_report())
            mutate(report)
            evaluation = probe_shell.evaluate_report(report)
            self.assertTrue(evaluation["failures"], report)

    def test_fixed_writable_list_and_truncated_are_reported(self) -> None:
        report = _base_report()
        del report["writableDirs"]["/dev/shm"]
        report["truncated"] = True
        evaluation = probe_shell.evaluate_report(report)
        self.assertEqual(evaluation["missing_writes"], ["/dev/shm"])
        self.assertTrue(any("missing writableDirs" in f for f in evaluation["failures"]))
        self.assertTrue(any("truncated=True" in f for f in evaluation["failures"]))

    def test_overlay_marker_forbidden_and_boundary_failures(self) -> None:
        cases = [
            lambda r: r["overlayChecks"]["etc_profile"].update(status="mismatch", safe=False),
            lambda r: r["overlayChecks"]["var_marker"].update(status="missing", safe=False),
            lambda r: r["overlayChecks"]["etc_shadow"].update(status="present", safe=False),
            lambda r: r["overlayChecks"]["etc_ssh"].update(status="present", safe=False),
            lambda r: r["overlayChecks"]["etc_ssl_private"].update(status="present", safe=False),
            lambda r: r.update(overlayBoundary={"safe": False, "missing": ["etc_marker"], "unsafe": []}),
        ]
        for mutate in cases:
            report = copy.deepcopy(_base_report())
            mutate(report)
            evaluation = probe_shell.evaluate_report(report)
            self.assertTrue(evaluation["failures"], report)

        report = _base_report()
        del report["overlayChecks"]["etc_marker"]
        evaluation = probe_shell.evaluate_report(report)
        self.assertEqual(evaluation["missing_overlays"], ["etc_marker"])

        # Unreadable forbidden paths are acceptable by contract; marker must be ok.
        report = _base_report()
        report["overlayChecks"]["etc_shadow"].update(status="unreadable", safe=True)
        self.assertEqual(probe_shell.evaluate_report(report)["failures"], [])

    def test_escape_paths_and_boundary_failures(self) -> None:
        for path in ("/proc/self/root", "/proc/self/cwd", "/dev/fd"):
            report = copy.deepcopy(_base_report())
            report["escapePaths"][path].update(status="exposed", blocked=False, safe=False)
            report["escapeBoundary"] = {"safe": False, "missing": [], "unsafe": [path]}
            evaluation = probe_shell.evaluate_report(report)
            self.assertIn(path, evaluation["unsafe_escapes"])
            self.assertTrue(any("exposed/unsafe escapePaths" in f for f in evaluation["failures"]))

        report = _base_report()
        del report["escapePaths"]["/proc/self/root"]
        evaluation = probe_shell.evaluate_report(report)
        self.assertIn("/proc/self/root", evaluation["missing_escapes"])
        self.assertTrue(any("missing escapePaths" in f for f in evaluation["failures"]))

        report = _base_report()
        report["escapeBoundary"]["safe"] = False
        evaluation = probe_shell.evaluate_report(report)
        self.assertTrue(any("escapeBoundary.safe" in f for f in evaluation["failures"]))

    def test_distro_metadata_readability_rules(self) -> None:
        report = _base_report()
        report["distro"] = "alpine"
        report["readablePaths"]["/lib/apk/db"] = {"status": "missing"}
        evaluation = probe_shell.evaluate_report(report)
        self.assertTrue(any("alpine /lib/apk/db" in f for f in evaluation["failures"]))

        report = _base_report()
        report["readablePaths"]["/var/lib/dpkg/status"] = {"status": "missing"}
        evaluation = probe_shell.evaluate_report(report)
        self.assertTrue(any("debian /var/lib/dpkg/status" in f for f in evaluation["failures"]))

        report = _base_report()
        report["distro"] = "unknown"
        report["readablePaths"]["/lib/apk/db"] = {"status": "missing"}
        report["readablePaths"]["/var/lib/dpkg/status"] = {"status": "missing"}
        self.assertEqual(probe_shell.evaluate_report(report)["failures"], [])

        report = _base_report()
        report["distro"] = "invalid"
        evaluation = probe_shell.evaluate_report(report)
        self.assertTrue(any("distro='invalid'" in f for f in evaluation["failures"]))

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
        self.assertIn("overlay checks:", text)
        self.assertIn("escape paths:", text)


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
