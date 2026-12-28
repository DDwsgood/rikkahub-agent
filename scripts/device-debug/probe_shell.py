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


def print_summary(report: Dict[str, Any], out_path: Path) -> bool:
    print(f"SHELL_PROBE report saved: {out_path}")
    ok = bool(report.get("ok"))
    print(f"ok: {ok}")
    if not ok:
        print(f"error: {report.get('error')}")
        if report.get("detail"):
            print(f"detail: {report.get('detail')}")
        workspaces = report.get("workspaces") or []
        if workspaces:
            print("workspaces:")
            for ws in workspaces:
                print(f"  - {ws.get('name')} id={ws.get('id')} status={ws.get('shellStatus')}")
        return False
    workspace = report.get("workspace", {})
    print(f"workspace: {workspace.get('name')} id={workspace.get('id')} status={workspace.get('shellStatus')}")
    print(f"exitCode: {report.get('exitCode')} timedOut: {report.get('timedOut')} durationMs: {report.get('probeDurationMs')}")
    toolchain = report.get("toolchain", {})
    print(
        "toolchain: "
        f"present={toolchain.get('presentCount')}/{toolchain.get('requiredCount')} "
        f"missing={toolchain.get('missing')} manualOnlyMissing={toolchain.get('manualOnlyMissing')}"
    )
    tools = report.get("tools", {})
    present = [name for name, info in tools.items() if info.get("present")]
    print(f"tools present: {', '.join(present)}")
    versions = report.get("versions", {})
    for name in ("bash", "python3", "node", "git", "rg", "fd", "jq", "curl", "ssh", "zip", "uv"):
        if name in versions:
            print(f"  {name}: {versions[name]}")
    writes = report.get("writableDirs", {})
    bad_writes = [path for path, info in writes.items() if not info.get("writable")]
    print(f"writable dirs: {len(writes) - len(bad_writes)}/{len(writes)} ok; failed={bad_writes}")
    denies = report.get("deniedPaths", {})
    accessible = [path for path, info in denies.items() if info.get("status") == "accessible"]
    statuses = {path: info.get("status") for path, info in denies.items()}
    print(f"denied paths: {statuses}")
    if accessible:
        print(f"WARNING: accessible deny paths: {accessible}")
    reads = report.get("readablePaths", {})
    read_statuses = {path: info.get("status") for path, info in reads.items()}
    bad_reads = [
        path
        for path, info in reads.items()
        if info.get("status") not in ("readable", "missing")
    ]
    if read_statuses:
        print(f"readable paths: {read_statuses}")
    if bad_reads:
        print(f"WARNING: unreadable package metadata paths: {bad_reads}")
    resolv = report.get("resolvConf") or []
    print(f"resolv.conf: {' | '.join(resolv) if resolv else '(empty)'}")
    dns = report.get("dns", {})
    print(f"dns tested={dns.get('tested')} ok={dns.get('ok')} detail={dns.get('detail')}")
    artifact = report.get("tmpArtifact", {})
    print(
        "tmp artifact: "
        f"created={artifact.get('createdOnGuestTmp')} exported={artifact.get('exportedNoFollow')} "
        f"bytes={artifact.get('exportedBytes')} contentMatches={artifact.get('contentMatches')}"
    )
    print(f"cleanupVerified: {report.get('cleanupVerified')}")
    if report.get("stderrTail"):
        print(f"stderrTail: {report.get('stderrTail')[:500]}")
    exit_code = report.get("exitCode")
    timed_out = report.get("timedOut") is True
    healthy = (
        not accessible
        and not bad_writes
        and not bad_reads
        and exit_code == 0
        and not timed_out
        and artifact.get("exportedNoFollow") is True
        and report.get("cleanupVerified") is True
    )
    if not healthy:
        print(
            "probe health check failed: "
            f"exitCode={exit_code} timedOut={timed_out} badWrites={bad_writes} "
            f"badReads={bad_reads} accessible={accessible}"
        )
    return healthy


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
    toolchain = report.get("toolchain", {})
    if args.require_toolchain and not toolchain.get("complete"):
        missing = toolchain.get("missing")
        print(f"Required toolchain incomplete: {missing}", file=sys.stderr)
        return 1
    if args.require_manual_tools and toolchain.get("manualOnlyMissing"):
        missing_manual = toolchain.get("manualOnlyMissing")
        print(f"Manual-only tools missing: {missing_manual}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
