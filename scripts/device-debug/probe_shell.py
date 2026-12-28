#!/usr/bin/env python3
"""Trigger the debug-only SHELL_PROBE action and summarize the restricted scratch-shell report."""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict

from _common import (
    DEFAULT_PACKAGE,
    broadcast_and_wait,
    new_output_dir,
    redact_json,
    require_device,
    write_private_text,
)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--workspace-id", help="probe this workspace id instead of the main/bound READY workspace")
    parser.add_argument("--output", help="output directory (default /home/ddwsgood/swarm-research/device-debug/<timestamp>)")
    parser.add_argument("--timeout", type=int, default=90, help="seconds to wait for the SHELL_PROBE report")
    parser.add_argument(
        "--require-toolchain",
        action="store_true",
        help="exit non-zero if any required tool is missing (manual-only tools such as uv are excluded)",
    )
    parser.add_argument(
        "--require-manual-tools",
        action="store_true",
        help="also exit non-zero if manual-only tools such as uv are missing",
    )
    return parser


EXPECTED_DENY_PATHS = (
    "/workspace",
    "/sdcard",
    "/skills",
    "/shared",
    "/upload",
    "/tool_outputs",
)
EXPECTED_READ_PATHS = ("/lib/apk/db", "/var/lib/dpkg/status")


def _as_dict(value: Any) -> Dict[str, Any]:
    return value if isinstance(value, dict) else {}


def _as_int(value: Any, default: int = 0) -> int:
    return value if isinstance(value, int) and not isinstance(value, bool) else default


def evaluate_deny_path(info: Dict[str, Any]) -> Dict[str, Any]:
    """Classify one deniedPaths entry, failing closed on unknown/ambiguous states.

    `empty_deny` is safe only when the host-injected random sentinel is visible (proving the
    path is the task-private denyDir, not host/rootfs data), no entries are visible, and any
    write-test marker was removed. PRoot fake-root may make cd/ls permission checks succeed,
    so listability alone is not treated as a content leak; visible non-sentinel entries are.
    """
    status = str(info.get("status") or "")
    entries_count = _as_int(info.get("entriesCount"))
    content_leak = info.get("contentLeak") is True
    sentinel_visible = info.get("privateSentinelVisible") is True
    write_tested = info.get("writeTested") is True
    write_allowed = info.get("writeAllowed") is True
    write_cleanup_ok = info.get("writeCleanupOk") is True
    issues: list[str] = []
    data_leak = content_leak or entries_count > 0 or status in ("leak", "accessible")
    if data_leak:
        issues.append(
            f"visible data leak (status={status}, entries={entries_count}, contentLeak={content_leak})"
        )
    if status in ("denied", "unavailable"):
        safe = not data_leak
    elif status == "empty_deny":
        if not sentinel_visible:
            issues.append("task-private deny sentinel not visible")
        if write_tested and write_allowed and not write_cleanup_ok:
            issues.append("deny write-test marker cleanup failed")
        safe = not data_leak and sentinel_visible and (
            not write_tested or not write_allowed or write_cleanup_ok
        )
    else:
        issues.append(f"unsafe or unverified status={status or '(missing)'}")
        safe = False
    if info.get("safe") is False:
        issues.append("report marked safe=false")
        safe = False
    if info.get("blocked") is False:
        issues.append("report marked blocked=false")
        safe = False
    return {
        "safe": safe,
        "dataLeak": data_leak,
        "entriesCount": entries_count,
        "issues": issues,
    }


def evaluate_report(report: Dict[str, Any]) -> Dict[str, Any]:
    """Compute report diagnostics and health failures without printing."""
    failures: list[str] = []
    if report.get("ok") is not True:
        failures.append(f"report ok={report.get('ok')} error={report.get('error')}")
    exit_code = report.get("exitCode")
    timed_out = report.get("timedOut") is True
    if exit_code != 0:
        failures.append(f"exitCode={exit_code}")
    if timed_out:
        failures.append("timedOut=true")

    writes = _as_dict(report.get("writableDirs"))
    bad_writes = [
        path
        for path, info in writes.items()
        if not isinstance(info, dict) or info.get("writable") is not True
    ]
    if not writes:
        failures.append("writableDirs missing/empty")
    if bad_writes:
        failures.append(f"failed writableDirs={bad_writes}")

    denies = _as_dict(report.get("deniedPaths"))
    missing_denies = [path for path in EXPECTED_DENY_PATHS if path not in denies]
    deny_results: Dict[str, Dict[str, Any]] = {}
    unsafe_denies: list[str] = []
    leak_denies: list[str] = []
    for path, info in denies.items():
        result = evaluate_deny_path(_as_dict(info))
        deny_results[path] = result
        if result["dataLeak"]:
            leak_denies.append(path)
        if not result["safe"]:
            unsafe_denies.append(path)
    if missing_denies:
        failures.append(f"missing deniedPaths={missing_denies}")
    if leak_denies:
        failures.append(f"deny data leak paths={leak_denies}")
    if unsafe_denies:
        failures.append(f"unsafe/unverified deny paths={unsafe_denies}")
    boundary = _as_dict(report.get("denyBoundary"))
    if boundary.get("safe") is False:
        failures.append("denyBoundary.safe=false")

    reads = _as_dict(report.get("readablePaths"))
    read_statuses = {
        path: (info.get("status") if isinstance(info, dict) else None)
        for path, info in reads.items()
    }
    missing_reads = [path for path in EXPECTED_READ_PATHS if path not in reads]
    bad_reads = [
        path
        for path, info in reads.items()
        if not isinstance(info, dict) or info.get("status") not in ("readable", "missing")
    ]
    if missing_reads:
        failures.append(f"missing readablePaths={missing_reads}")
    if bad_reads:
        failures.append(f"unreadable package metadata paths={bad_reads}")

    artifact = _as_dict(report.get("tmpArtifact"))
    if artifact.get("exportedNoFollow") is not True:
        failures.append("tmpArtifact.exportedNoFollow!=true")
    if report.get("cleanupVerified") is not True:
        failures.append("cleanupVerified!=true")

    return {
        "failures": failures,
        "writes": writes,
        "bad_writes": bad_writes,
        "denies": denies,
        "deny_results": deny_results,
        "missing_denies": missing_denies,
        "unsafe_denies": unsafe_denies,
        "leak_denies": leak_denies,
        "reads": reads,
        "read_statuses": read_statuses,
        "missing_reads": missing_reads,
        "bad_reads": bad_reads,
    }


def toolchain_gate_failures(
    report: Dict[str, Any],
    require_toolchain: bool,
    require_manual_tools: bool,
) -> list[str]:
    toolchain = _as_dict(report.get("toolchain"))
    failures: list[str] = []
    if require_toolchain and toolchain.get("complete") is not True:
        failures.append(f"Required toolchain incomplete: {toolchain.get('missing')}")
    if require_manual_tools and toolchain.get("manualOnlyMissing"):
        failures.append(f"Manual-only tools missing: {toolchain.get('manualOnlyMissing')}")
    return failures


def print_summary(report: Dict[str, Any], out_path: Path) -> bool:
    print(f"SHELL_PROBE report saved: {out_path}")
    evaluation = evaluate_report(report)
    print(f"ok: {bool(report.get('ok'))}")
    if report.get("error"):
        print(f"error: {report.get('error')}")
    if report.get("detail"):
        print(f"detail: {report.get('detail')}")
    workspace = _as_dict(report.get("workspace"))
    if not workspace:
        workspaces = report.get("workspaces") or []
        if workspaces:
            print("workspaces:")
            for ws in workspaces:
                print(f"  - {ws.get('name')} id={ws.get('id')} status={ws.get('shellStatus')}")
        if report.get("ok") is True:
            print("probe health check failed: missing workspace section")
        return False
    print(f"workspace: {workspace.get('name')} id={workspace.get('id')} status={workspace.get('shellStatus')}")
    print(f"exitCode: {report.get('exitCode')} timedOut: {report.get('timedOut')} durationMs: {report.get('probeDurationMs')}")
    toolchain = _as_dict(report.get("toolchain"))
    print(
        "toolchain: "
        f"complete={toolchain.get('complete')} "
        f"present={toolchain.get('presentCount')}/{toolchain.get('requiredCount')} "
        f"missing={toolchain.get('missing')} manualOnlyMissing={toolchain.get('manualOnlyMissing')}"
    )
    tools = _as_dict(report.get("tools"))
    present = [
        name for name, info in tools.items() if isinstance(info, dict) and info.get("present")
    ]
    print(f"tools present: {', '.join(present)}")
    versions = _as_dict(report.get("versions"))
    for name in ("bash", "python3", "node", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv"):
        if name in versions:
            print(f"  {name}: {versions[name]}")
    writes = evaluation["writes"]
    bad_writes = evaluation["bad_writes"]
    print(f"writable dirs: {len(writes) - len(bad_writes)}/{len(writes)} ok; failed={bad_writes}")
    denies = evaluation["denies"]
    statuses = {
        path: (info.get("status") if isinstance(info, dict) else None)
        for path, info in denies.items()
    }
    print(f"denied paths: {statuses}")
    print(
        "deny boundary: "
        f"missing={evaluation['missing_denies']} leaks={evaluation['leak_denies']} "
        f"unsafe={evaluation['unsafe_denies']}"
    )
    for path, info in denies.items():
        if not isinstance(info, dict):
            print(f"  {path}: malformed entry")
            continue
        result = evaluation["deny_results"].get(path, {})
        print(
            f"  {path}: status={info.get('status')} safe={result.get('safe')} "
            f"blocked={info.get('blocked')} entries={info.get('entriesCount')} "
            f"contentLeak={info.get('contentLeak')} sentinel={info.get('privateSentinelVisible')} "
            f"writeTested={info.get('writeTested')} writeAllowed={info.get('writeAllowed')} "
            f"writeCleanupOk={info.get('writeCleanupOk')} detail={info.get('detail')}"
        )
        issues = result.get("issues") or []
        if issues:
            print(f"    WARNING: {'; '.join(issues)}")
    if evaluation["leak_denies"]:
        print(f"WARNING: deny paths with visible data: {evaluation['leak_denies']}")
    if evaluation["unsafe_denies"]:
        print(f"WARNING: unsafe/unverified deny paths: {evaluation['unsafe_denies']}")
    reads = evaluation["reads"]
    read_statuses = evaluation["read_statuses"]
    bad_reads = evaluation["bad_reads"]
    if read_statuses:
        print(f"readable paths: {read_statuses}")
    if evaluation["missing_reads"]:
        print(f"WARNING: missing package metadata paths: {evaluation['missing_reads']}")
    if bad_reads:
        print(f"WARNING: unreadable package metadata paths: {bad_reads}")
    resolv = report.get("resolvConf") or []
    print(f"resolv.conf: {' | '.join(resolv) if resolv else '(empty)'}")
    dns = _as_dict(report.get("dns"))
    print(f"dns tested={dns.get('tested')} ok={dns.get('ok')} detail={dns.get('detail')}")
    artifact = _as_dict(report.get("tmpArtifact"))
    print(
        "tmp artifact: "
        f"created={artifact.get('createdOnGuestTmp')} exported={artifact.get('exportedNoFollow')} "
        f"bytes={artifact.get('exportedBytes')} contentMatches={artifact.get('contentMatches')}"
    )
    print(f"cleanupVerified: {report.get('cleanupVerified')}")
    warnings = report.get("overlayWarnings")
    if warnings:
        print(f"overlayWarnings: {warnings}")
    if report.get("stderrTail"):
        print(f"stderrTail: {str(report.get('stderrTail'))[:500]}")
    failures = evaluation["failures"]
    if failures:
        print(f"probe health check failed: {'; '.join(failures)}")
    return not failures


def main() -> int:
    args = build_parser().parse_args()
    require_device(args.serial)
    out_dir = Path(args.output).expanduser() if args.output else new_output_dir()
    out_dir.mkdir(parents=True, exist_ok=True)
    extras = [["--es", "workspaceId", args.workspace_id]] if args.workspace_id else []
    report, _ = broadcast_and_wait(
        args.serial,
        args.package,
        "SHELL_PROBE",
        extras=extras,
        timeout=args.timeout,
    )
    out_path = out_dir / "shell-probe.json"
    write_private_text(out_path, json.dumps(redact_json(report), indent=2, ensure_ascii=False))
    healthy = print_summary(report, out_path)
    if not healthy:
        return 1
    gate_failures = toolchain_gate_failures(
        report,
        require_toolchain=args.require_toolchain,
        require_manual_tools=args.require_manual_tools,
    )
    if gate_failures:
        for failure in gate_failures:
            print(failure, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
