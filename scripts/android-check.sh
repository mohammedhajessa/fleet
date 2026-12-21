#!/usr/bin/env bash
# Supply the experimental keystore only to the offline Android tools.
set -euo pipefail
cd "$(dirname "$0")/.."
job=${1:?absolute build directory}
keys=${2:?absolute directory with experimental.p12 and password}
[[ $(git rev-parse HEAD:android-dpc) == "$(cat "$job/tree")" ]]
release="$job/dpc/app/build/outputs/apk/release/app-release-unsigned.apk"
test -f "$release"
mkdir "$job/verified"
docker run --rm --network none -u "$(id -u):$(id -g)" \
  -v "$keys:/keys:ro" -v "$release:/unsigned.apk:ro" -v "$job/verified:/out" \
  "$(cat tooling/android-image.id)" bash -euc '
  cd /opt/android-sdk/build-tools/36.0.0
  ./zipalign -c 4 /unsigned.apk
  apk=/out/fleet-dpc-153-experimental.apk
  ./apksigner sign --ks /keys/experimental.p12 --ks-key-alias experiment --ks-pass file:/keys/password --out "$apk" /unsigned.apk
  ./apksigner verify --verbose --print-certs "$apk" > /out/signature.txt
  grep -Fxq "Number of signers: 1" /out/signature.txt
  grep -Fxq "Signer #1 certificate SHA-256 digest: 879bb251ebbb4c1d2741a0185577042778f90982d62723ebbaa64969dcd31f17" /out/signature.txt
  ./zipalign -c 4 "$apk"
  ./aapt dump badging "$apk" > /out/badging.txt
  ./aapt dump xmltree "$apk" AndroidManifest.xml > /out/manifest.txt
  cat /out/signature.txt
  head -4 /out/badging.txt'
python3 - "$job/verified" <<'PY'
from pathlib import Path
import sys, zipfile, hashlib
root=Path(sys.argv[1])
apk=next(root.glob('*.apk'))
with zipfile.ZipFile(apk) as z:
    assert z.testzip() is None and len(z.namelist()) == len(set(z.namelist()))
meta=(root/'badging.txt').read_text()
assert all(x in meta for x in ["name='com.fleet.dpc'", "versionCode='153'", "versionName='1.0.0'", "sdkVersion:'24'", "targetSdkVersion:'34'"])
assert 'com.fleet.dpc.feature.devicepolicy.FleetDeviceAdminReceiver' in (root/'manifest.txt').read_text()
sig=(root/'signature.txt').read_text()
assert all(f'Verified using v{i} scheme' in sig and any(f'using v{i} scheme' in s and s.endswith('true') for s in sig.splitlines()) for i in [2,3])
print(hashlib.sha256(apk.read_bytes()).hexdigest(),apk.name)
PY
