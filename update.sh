#!/usr/bin/env bash
# Fleet Platform Manual Update Engine Entry Point (No CI/CD, No Auto-Deploy)
#   ./update.sh check
#   ./update.sh prepare --version <fleet-version> --approve-prepare <REF> --out <dir>
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec python3 "$REPO_ROOT/update-engine/update.py" "$@"
