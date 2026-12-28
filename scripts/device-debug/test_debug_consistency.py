#!/usr/bin/env python3
"""Read-only static consistency checks between debug host scripts, Kotlin bridge and probe.

Does not touch adb/device and does not modify repository files. Run:
    PYTHONDONTWRITEBYTECODE=1 python3 -B scripts/device-debug/test_debug_consistency.py
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))

import _common  # noqa: E402
import probe_shell  # noqa: E402


def read(rel_path: str) -> str:
    return (ROOT / rel_path).read_text(encoding="utf-8")


def kotlin_list(text: str, name: str) -> tuple[str, ...]:
    match = re.search(
        rf"\bval\s+{re.escape(name)}(?::[^=]+)?\s*=\s*listOf\((.*?)\)",
        text,
        re.DOTALL,
    )
    if not match:
        raise AssertionError(f"Kotlin list {name} not found")
    return tuple(re.findall(r'"([^"]+)"', match.group(1)))


def main() -> int:
    host_probe = read("scripts/device-debug/probe_shell.py")
    kotlin_probe = read("app/src/debug/java/me/rerere/rikkahub/debug/DebugShellProbe.kt")
    shell_probe = read("app/src/debug/assets/debug/shell-probe.sh")
    toolchain = read("workspace/src/main/java/me/rerere/workspace/CoreToolchainSpec.kt")
    receiver = read("app/src/debug/java/me/rerere/rikkahub/debug/DebugBridgeReceiver.kt")
    support = read("app/src/debug/java/me/rerere/rikkahub/debug/DebugBridgeSupport.kt")
    manifest = read("app/src/debug/AndroidManifest.xml")

    # Host probe evaluator constants (evaluated via import) must match Kotlin parser constants.
    checks = [
        ("deny", list(probe_shell.EXPECTED_DENY_PATHS), "expectedDenyPaths"),
        ("writable", list(probe_shell.EXPECTED_WRITABLE_PATHS), "expectedWritablePaths"),
        ("readable", list(probe_shell.EXPECTED_READ_PATHS), "expectedReadablePaths"),
        ("escape", list(probe_shell.EXPECTED_ESCAPE_PATHS), "expectedEscapePaths"),
        ("marker overlays", list(probe_shell.EXPECTED_MARKER_OVERLAYS), "markerOverlayChecks"),
        ("forbidden overlays", list(probe_shell.EXPECTED_FORBIDDEN_OVERLAYS), "forbiddenOverlayChecks"),
    ]
    for label, host_values, kotlin_name in checks:
        kotlin_values = list(kotlin_list(kotlin_probe, kotlin_name))
        assert host_values == kotlin_values, (
            f"{label} mismatch host={host_values} kotlin={kotlin_values}"
        )

    # shell-probe.sh fixed lists must match the same contract.
    writable_match = re.search(r"for d in (/etc[^;\n]+); do", shell_probe)
    assert writable_match, "shell WRITE loop not found"
    shell_writable = writable_match.group(1).split()
    assert shell_writable == list(probe_shell.EXPECTED_WRITABLE_PATHS), (
        f"shell writable mismatch {shell_writable}"
    )
    deny_match = re.search(r"for d in (/workspace[^;\n]+); do", shell_probe)
    assert deny_match, "shell DENY loop not found"
    shell_deny = deny_match.group(1).split()
    assert shell_deny == list(probe_shell.EXPECTED_DENY_PATHS), f"shell deny mismatch {shell_deny}"
    shell_escape = re.findall(r"^probe_escape_path\s+\S+\s+(\S+)\s*$", shell_probe, re.MULTILINE)
    assert tuple(shell_escape) == probe_shell.EXPECTED_ESCAPE_PATHS, (
        f"shell escape mismatch {shell_escape}"
    )
    shell_markers = re.findall(r"^probe_overlay_marker\s+(\S+)\s+", shell_probe, re.MULTILINE)
    assert tuple(shell_markers) == probe_shell.EXPECTED_MARKER_OVERLAYS, (
        f"shell marker overlays mismatch {shell_markers}"
    )
    shell_forbidden = re.findall(r"^probe_forbidden_path\s+(\S+)\s+", shell_probe, re.MULTILINE)
    assert tuple(shell_forbidden) == probe_shell.EXPECTED_FORBIDDEN_OVERLAYS, (
        f"shell forbidden overlays mismatch {shell_forbidden}"
    )
    shell_read_formats = re.findall(r"printf 'READ\\t([^']+)'", shell_probe)
    shell_reads = [entry.split("\\t", 1)[0] for entry in shell_read_formats]
    assert set(shell_reads) == set(probe_shell.EXPECTED_READ_PATHS), (
        f"shell readable paths mismatch {shell_reads}"
    )

    # Toolchain probe list in shell/Kotlin must match CoreToolchainSpec.
    tool_match = re.search(r"for bin in ([^;\n]+); do", shell_probe)
    assert tool_match, "shell TOOL loop not found"
    shell_tools = tool_match.group(1).split()
    probe_bins = list(kotlin_list(toolchain, "PROBE_BINARIES"))
    assert set(shell_tools) == set(probe_bins), (
        f"probe binaries mismatch shell={shell_tools} CoreToolchainSpec={probe_bins}"
    )
    manual_bins = list(kotlin_list(toolchain, "MANUAL_ONLY_BINARIES"))
    assert set(manual_bins).issubset(set(shell_tools)), "manual-only binaries missing from shell probe"

    # Sentinel placeholder matches Kotlin/shell protocol.
    sentinel_match = re.search(r'DENY_SENTINEL="([^"]+)"', shell_probe)
    assert sentinel_match, "shell DENY_SENTINEL not found"
    kotlin_sentinel = re.search(r'DENY_SENTINEL_PLACEHOLDER\s*=\s*"([^"]+)"', kotlin_probe)
    assert kotlin_sentinel, "Kotlin DENY_SENTINEL_PLACEHOLDER not found"
    assert sentinel_match.group(1) == kotlin_sentinel.group(1), "deny sentinel placeholder mismatch"

    # Deny write probe must run once after every deny path scan so a leftover marker cannot
    # cascade across the shared task-private denyDir; host cleanup semantics must stay wired in
    # both the Kotlin parser and the host evaluator.
    deny_scan_start = shell_probe.index("for d in /workspace")
    write_probe_anchor = shell_probe.index("# Perform at most one task-private write test")
    assert deny_scan_start < write_probe_anchor, "deny write probe must follow deny scans"
    deny_scan_region = shell_probe[deny_scan_start:write_probe_anchor]
    assert ".rikka_probe_deny_write_test_" not in deny_scan_region, (
        "deny write marker must not be created during shared denyDir scans"
    )
    assert shell_probe.count(".rikka_probe_deny_write_test_") == 1, (
        "deny write marker must be tested in exactly one place"
    )
    assert "write marker cleanup failed (host layout cleanup verifies removal)" in shell_probe, (
        "shell deny write detail must describe host layout cleanup"
    )
    assert "writeCleanupByHost" in kotlin_probe, "Kotlin parser must emit writeCleanupByHost"
    assert "writeCleanupByHost" in host_probe, "host evaluator must consume writeCleanupByHost"
    assert re.search(r"hostCleanupVerified\s*=\s*cleanupVerified", kotlin_probe), (
        "Kotlin deny parser must bind host cleanup verification"
    )

    # Bridge action constants and report file names match host _common.py and manifest.
    kotlin_actions = dict(
        re.findall(r'const val ACTION_(\w+)\s*=\s*"([^"]+)"', receiver)
    )
    assert kotlin_actions == _common.ACTIONS, (
        f"action constants mismatch kotlin={kotlin_actions} host={_common.ACTIONS}"
    )
    manifest_actions = set(re.findall(r'android:name="([^"]*me\.rerere\.rikkahub\.debug\.action\.[^"]+)"', manifest))
    assert manifest_actions == set(_common.ACTIONS.values()), (
        f"manifest actions mismatch {manifest_actions}"
    )
    kotlin_reports = dict(re.findall(r'ACTION_(\w+)\s*->\s*"(result-[^"]+)"', support))
    assert kotlin_reports == _common.REPORT_FILES, (
        f"report filenames mismatch kotlin={kotlin_reports} host={_common.REPORT_FILES}"
    )

    print(
        "debug consistency selftest OK: "
        f"writable={len(probe_shell.EXPECTED_WRITABLE_PATHS)} deny={len(probe_shell.EXPECTED_DENY_PATHS)} "
        f"escape={len(probe_shell.EXPECTED_ESCAPE_PATHS)} overlays="
        f"{len(probe_shell.EXPECTED_MARKER_OVERLAYS) + len(probe_shell.EXPECTED_FORBIDDEN_OVERLAYS)} "
        f"tools={len(probe_bins)} actions={len(kotlin_actions)}"
    )
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"debug consistency selftest FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
