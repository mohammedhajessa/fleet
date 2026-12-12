#!/usr/bin/env bash
# Build a committed tree in fresh scratch. Signing is a separate offline step.
set -euo pipefail
cd "$(dirname "$0")/.."
job=${1:?supply an absolute fresh scratch directory outside Git}
[[ "$job" == /* && ! -e "$job" ]]
mkdir -m 700 "$job"
mkdir "$job"/{gradle,dpc}
git archive HEAD:android-dpc | tar -xf - -C "$job/dpc"
git rev-parse HEAD:android-dpc > "$job/tree"
image=$(cat tooling/android-image.id)
docker run --rm -u "$(id -u):$(id -g)" -v "$job/gradle:/cache" -v "$job/dpc:/work" -w /work "$image" \
  gradle --no-daemon --max-workers=3 -PfleetDpcUnsigned=true assembleRelease testDebugUnitTest testReleaseUnitTest lintDebug lintRelease
