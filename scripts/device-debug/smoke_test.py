#!/usr/bin/env python3
"""Trigger the debug-only MODEL_SEARCH_SMOKE action using the imported settings' model/search."""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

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
    parser.add_argument("--model-id", help="modelId to smoke-test instead of the current chat model")
    parser.add_argument("--output", help="output directory (default /home/ddwsgood/swarm-research/device-debug/<timestamp>)")
    parser.add_argument("--timeout", type=int, default=180, help="seconds to wait for the smoke report")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    require_device(args.serial)
    out_dir = Path(args.output).expanduser() if args.output else new_output_dir()
    out_dir.mkdir(parents=True, exist_ok=True)
    extras = [["--es", "modelId", args.model_id]] if args.model_id else []
    report, _ = broadcast_and_wait(
        args.serial,
        args.package,
        "MODEL_SEARCH_SMOKE",
        extras=extras,
        timeout=args.timeout,
    )
    out_path = out_dir / "model-search-smoke.json"
    write_private_text(out_path, json.dumps(redact_json(report), indent=2, ensure_ascii=False))
    print(f"MODEL_SEARCH_SMOKE report saved: {out_path}")
    print(f"ok: {report.get('ok')}")
    print(
        "modelOk={} searchOk={} modelId={} providerType={} searchType={}".format(
            report.get("modelOk"),
            report.get("searchOk"),
            report.get("modelId"),
            report.get("providerType"),
            report.get("searchType"),
        )
    )
    if report.get("modelError"):
        print(f"modelError: {report.get('modelError')}")
    if report.get("searchError"):
        print(f"searchError: {report.get('searchError')}")
    if report.get("error"):
        print(f"error: {report.get('error')} detail={report.get('detail')}")
    return 0 if report.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
