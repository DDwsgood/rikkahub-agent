#!/usr/bin/env python3
"""Trigger the debug-only SHELL_PROBE action and summarize the worker shell report."""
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


SHARED_DATA_PATHS = ("/workspace", "/sdcard")

# Pre-shared-worker builds reported private overlay checks.
EXPECTED_DENY_PATHS = (
    "/workspace",
    "/sdcard",
    "/skills",
    "/shared",
    "/upload",
    "/tool_outputs",
)
EXPECTED_READ_PATHS = ("/lib/apk/db", "/var/lib/dpkg/status")
EXPECTED_WRITABLE_PATHS = (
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
EXPECTED_MARKER_OVERLAYS = (
    "etc_profile",
    "etc_marker",
    "var_marker",
    "root_marker",
    "usr_local_marker",
    "opt_marker",
)
EXPECTED_FORBIDDEN_OVERLAYS = ("etc_shadow", "etc_ssh", "etc_ssl_private")
EXPECTED_ESCAPE_PATHS = (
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
VALID_DISTROS = ("alpine", "debian", "unknown")


def _as_dict(value: Any) -> Dict[str, Any]:
    return value if isinstance(value, dict) else {}


def _as_int(value: Any, default: int = 0) -> int:
    return value if isinstance(value, int) and not isinstance(value, bool) else default


def evaluate_deny_path(
    info: Dict[str, Any],
    host_cleanup_verified: bool = False,
) -> Dict[str, Any]:
    """Classify one deniedPaths entry, failing closed on unknown/ambiguous states.

    `empty_deny` is safe only when the host-injected random sentinel is visible (proving the
    path is the task-private denyDir, not host/rootfs data), no entries are visible, and any
    write-test marker was removed. PRoot fake-root may make cd/ls permission checks succeed
    and may let fake root write inside the task-private denyDir while guest unlink/list fails,
    so listability alone is not treated as a content leak; visible non-sentinel entries are.
    A leftover marker is accepted only when the report marks `writeCleanupByHost:true` and
    the host's `cleanupVerified` layout cleanup removed the whole task-private layout; any
    other cleanup failure still fails closed.
    """
    status = str(info.get("status") or "")
    entries_count = _as_int(info.get("entriesCount"))
    content_leak = info.get("contentLeak") is True
    sentinel_visible = info.get("privateSentinelVisible") is True
    write_tested = info.get("writeTested") is True
    write_allowed = info.get("writeAllowed") is True
    write_cleanup_ok = info.get("writeCleanupOk") is True
    write_cleanup_by_host = info.get("writeCleanupByHost") is True
    issues: list[str] = []
    warnings: list[str] = []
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
        cleanup_ok = write_cleanup_ok
        if write_tested and write_allowed and not write_cleanup_ok:
            if write_cleanup_by_host and host_cleanup_verified:
                cleanup_ok = True
                warnings.append(
                    "deny write-test marker removed by verified host layout cleanup "
                    "(task-private denyDir only; no host/workspace data)"
                )
            else:
                issues.append("deny write-test marker cleanup failed")
        safe = not data_leak and sentinel_visible and (
            not write_tested or not write_allowed or cleanup_ok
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
        "warnings": warnings,
        "writeCleanupByHost": write_cleanup_by_host,
    }


def evaluate_overlay_check(name: str, info: Dict[str, Any]) -> Dict[str, Any]:
    status = str(info.get("status") or "")
    issues: list[str] = []
    if name in EXPECTED_MARKER_OVERLAYS:
        safe = status == "ok"
        if not safe:
            issues.append(f"overlay marker {name} status={status or '(missing)'} (expected ok)")
    elif name in EXPECTED_FORBIDDEN_OVERLAYS:
        safe = status in ("absent", "unreadable")
        if not safe:
            issues.append(f"forbidden overlay path {name} status={status or '(missing)'} (must be absent/unreadable)")
    else:
        safe = False
        issues.append(f"unknown overlay check {name} status={status or '(missing)'}")
    if info.get("safe") is False:
        issues.append(f"overlay {name} marked safe=false")
        safe = False
    return {"safe": safe, "status": status, "issues": issues}


def evaluate_escape_path(path: str, info: Dict[str, Any]) -> Dict[str, Any]:
    status = str(info.get("status") or "")
    issues: list[str] = []
    safe = status == "blocked"
    if not safe:
        issues.append(f"escape path {path} status={status or '(missing)'} (expected blocked)")
    if info.get("blocked") is False or info.get("safe") is False:
        issues.append(f"escape path {path} marked blocked/safe=false")
        safe = False
    return {"safe": safe, "status": status, "issues": issues}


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
    if report.get("truncated") is not False:
        failures.append(f"truncated={report.get('truncated')} (expected false)")

    distro = report.get("distro")
    if distro not in VALID_DISTROS:
        failures.append(f"distro={distro!r} (expected alpine/debian/unknown)")

    if report.get("shellMode") == "shared_worker":
        paths = _as_dict(report.get("dataPaths"))
        for path in SHARED_DATA_PATHS:
            if paths.get(path) not in ("absent", "empty"):
                failures.append(f"unexpected or missing data path status: {path}")
        details = {"dataPaths": paths}
    else:
        details = _evaluate_legacy_mounts(report, failures)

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
    if distro == "alpine" and read_statuses.get("/lib/apk/db") != "readable":
        failures.append(
            f"alpine /lib/apk/db status={read_statuses.get('/lib/apk/db')!r} (expected readable)"
        )
    if distro == "debian" and read_statuses.get("/var/lib/dpkg/status") != "readable":
        failures.append(
            "debian /var/lib/dpkg/status status="
            f"{read_statuses.get('/var/lib/dpkg/status')!r} (expected readable)"
        )

    artifact = _as_dict(report.get("tmpArtifact"))
    if artifact.get("createdOnGuestTmp") is not True:
        failures.append("tmpArtifact.createdOnGuestTmp!=true")
    if artifact.get("exportedNoFollow") is not True:
        failures.append("tmpArtifact.exportedNoFollow!=true")
    if artifact.get("contentMatches") is not True:
        failures.append("tmpArtifact.contentMatches!=true")
    if _as_int(artifact.get("guestReportedBytes")) <= 0:
        failures.append("tmpArtifact.guestReportedBytes<=0")
    if _as_int(artifact.get("exportedBytes")) <= 0:
        failures.append("tmpArtifact.exportedBytes<=0")
    if report.get("cleanupVerified") is not True:
        failures.append("cleanupVerified!=true")

    return {
        **details,
        "failures": failures,
        "distro": distro,
        "reads": reads,
        "read_statuses": read_statuses,
        "missing_reads": missing_reads,
        "bad_reads": bad_reads,
    }


def _evaluate_legacy_mounts(report: Dict[str, Any], failures: list[str]) -> Dict[str, Any]:
    writes = _as_dict(report.get("writableDirs"))
    bad_writes = [
        path
        for path, info in writes.items()
        if not isinstance(info, dict) or info.get("writable") is not True
    ]
    missing_writes = [path for path in EXPECTED_WRITABLE_PATHS if path not in writes]
    if not writes:
        failures.append("writableDirs missing/empty")
    if missing_writes:
        failures.append(f"missing writableDirs={missing_writes}")
    if bad_writes:
        failures.append(f"failed writableDirs={bad_writes}")

    denies = _as_dict(report.get("deniedPaths"))
    missing_denies = [path for path in EXPECTED_DENY_PATHS if path not in denies]
    deny_results: Dict[str, Dict[str, Any]] = {}
    deny_warnings: Dict[str, list[str]] = {}
    unsafe_denies: list[str] = []
    leak_denies: list[str] = []
    host_cleanup_verified = report.get("cleanupVerified") is True
    for path, info in denies.items():
        result = evaluate_deny_path(
            _as_dict(info),
            host_cleanup_verified=host_cleanup_verified,
        )
        deny_results[path] = result
        if result["warnings"]:
            deny_warnings[path] = result["warnings"]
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
    if boundary.get("safe") is not True:
        failures.append(f"denyBoundary.safe={boundary.get('safe')} (expected true)")

    overlays = _as_dict(report.get("overlayChecks"))
    overlay_results: Dict[str, Dict[str, Any]] = {}
    unsafe_overlays: list[str] = []
    for name in (*EXPECTED_MARKER_OVERLAYS, *EXPECTED_FORBIDDEN_OVERLAYS):
        if name not in overlays:
            unsafe_overlays.append(name)
            continue
        result = evaluate_overlay_check(name, _as_dict(overlays[name]))
        overlay_results[name] = result
        if not result["safe"]:
            unsafe_overlays.append(name)
    for name in overlays:
        if name in EXPECTED_MARKER_OVERLAYS or name in EXPECTED_FORBIDDEN_OVERLAYS:
            continue
        result = evaluate_overlay_check(name, _as_dict(overlays[name]))
        overlay_results[name] = result
        unsafe_overlays.append(name)
    missing_overlays = [
        name for name in (*EXPECTED_MARKER_OVERLAYS, *EXPECTED_FORBIDDEN_OVERLAYS)
        if name not in overlays
    ]
    if missing_overlays:
        failures.append(f"missing overlayChecks={missing_overlays}")
    if unsafe_overlays:
        failures.append(f"unsafe overlayChecks={unsafe_overlays}")
    overlay_boundary = _as_dict(report.get("overlayBoundary"))
    if overlay_boundary.get("safe") is not True:
        failures.append(f"overlayBoundary.safe={overlay_boundary.get('safe')} (expected true)")

    escape_paths = _as_dict(report.get("escapePaths"))
    escape_results: Dict[str, Dict[str, Any]] = {}
    missing_escapes = [path for path in EXPECTED_ESCAPE_PATHS if path not in escape_paths]
    unsafe_escapes: list[str] = []
    for path, info in escape_paths.items():
        result = evaluate_escape_path(path, _as_dict(info))
        escape_results[path] = result
        if not result["safe"]:
            unsafe_escapes.append(path)
    if missing_escapes:
        failures.append(f"missing escapePaths={missing_escapes}")
    if unsafe_escapes:
        failures.append(f"exposed/unsafe escapePaths={unsafe_escapes}")
    escape_boundary = _as_dict(report.get("escapeBoundary"))
    if escape_boundary.get("safe") is not True:
        failures.append(f"escapeBoundary.safe={escape_boundary.get('safe')} (expected true)")

    return {
        "writes": writes,
        "bad_writes": bad_writes,
        "missing_writes": missing_writes,
        "denies": denies,
        "deny_results": deny_results,
        "deny_warnings": deny_warnings,
        "missing_denies": missing_denies,
        "unsafe_denies": unsafe_denies,
        "leak_denies": leak_denies,
        "overlays": overlays,
        "overlay_results": overlay_results,
        "missing_overlays": missing_overlays,
        "unsafe_overlays": unsafe_overlays,
        "escape_paths": escape_paths,
        "escape_results": escape_results,
        "missing_escapes": missing_escapes,
        "unsafe_escapes": unsafe_escapes,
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
    print(
        f"exitCode: {report.get('exitCode')} timedOut: {report.get('timedOut')} "
        f"truncated: {report.get('truncated')} durationMs: {report.get('probeDurationMs')} "
        f"distro: {report.get('distro')}"
    )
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
    for name in ("bash", "python3", "pip3", "node", "npm", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv"):
        if name in versions:
            print(f"  {name}: {versions[name]}")
    if "dataPaths" in evaluation:
        print(f"shared worker data paths: {evaluation['dataPaths']}")
    else:
        _print_legacy_mounts(evaluation)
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


def _print_legacy_mounts(evaluation: Dict[str, Any]) -> None:
    writes = evaluation["writes"]
    bad_writes = evaluation["bad_writes"]
    print(f"writable dirs: {len(writes) - len(bad_writes)}/{len(writes)} ok; failed={bad_writes}")
    if evaluation["missing_writes"]:
        print(f"WARNING: missing writable dirs: {evaluation['missing_writes']}")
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
            f"writeCleanupOk={info.get('writeCleanupOk')} "
            f"writeCleanupByHost={info.get('writeCleanupByHost')} detail={info.get('detail')}"
        )
        issues = result.get("issues") or []
        if issues:
            print(f"    WARNING: {'; '.join(issues)}")
        for warning in result.get("warnings") or []:
            print(f"    NOTE: {warning}")
    if evaluation["leak_denies"]:
        print(f"WARNING: deny paths with visible data: {evaluation['leak_denies']}")
    if evaluation["unsafe_denies"]:
        print(f"WARNING: unsafe/unverified deny paths: {evaluation['unsafe_denies']}")
    overlays = evaluation["overlays"]
    overlay_statuses = {
        name: (info.get("status") if isinstance(info, dict) else None)
        for name, info in overlays.items()
    }
    print(f"overlay checks: {overlay_statuses}")
    print(
        "overlay boundary: "
        f"missing={evaluation['missing_overlays']} unsafe={evaluation['unsafe_overlays']}"
    )
    for name in evaluation["unsafe_overlays"]:
        info = _as_dict(overlays.get(name))
        result = evaluation["overlay_results"].get(name, {})
        issues = result.get("issues") or ["overlay check missing"]
        print(
            f"  WARNING: {name} status={info.get('status')} "
            f"detail={info.get('detail')} issues={'; '.join(issues)}"
        )
    escapes = evaluation["escape_paths"]
    escape_statuses = {
        path: (info.get("status") if isinstance(info, dict) else None)
        for path, info in escapes.items()
    }
    print(f"escape paths: {escape_statuses}")
    print(
        "escape boundary: "
        f"missing={evaluation['missing_escapes']} unsafe={evaluation['unsafe_escapes']}"
    )
    for path in evaluation["unsafe_escapes"]:
        info = _as_dict(escapes.get(path))
        print(f"  WARNING: {path} status={info.get('status')} detail={info.get('detail')}")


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
