#!/usr/bin/env bash
# Fleet Platform Approval-2-Gated Deployment & Schema-Aware Rollback Entry Point
#   ./deploy.sh --release <manifest-or-dir> --env-file <path> --approve-deploy <REF> ...
#   ./deploy.sh --rollback --release <prev-manifest> --env-file <path> --approve-rollback <REF> ...
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec python3 "$REPO_ROOT/update-engine/deploy.py" "$@"
