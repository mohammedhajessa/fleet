#!/usr/bin/env python3
"""Dispatcher for `./update.sh check` and `./update.sh prepare`."""
from __future__ import annotations

from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check as check_mod
import prepare as prepare_mod


def usage() -> None:
    print(
        "Usage:\n"
        "  ./update.sh check [--target <version>] [--out <dir>] [--offline]\n"
        "  ./update.sh prepare --version <fleet-version> --approve-prepare <APPROVAL_REF> --out <dir> [options]\n"
    )


def main(argv: list[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    if not args or args[0] in ("-h", "--help"):
        usage()
        return 0
    sub, rest = args[0], args[1:]
    if sub == "check":
        return check_mod.main(rest)
    if sub == "prepare":
        return prepare_mod.main(rest)
    print(f"ERROR: unknown subcommand: {sub}", file=sys.stderr)
    usage()
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
