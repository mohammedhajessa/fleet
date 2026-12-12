# Android DPC production release and transition

> Current scope under D-035/036 supersedes the earlier Gate 2 hold and binary-only guidance below. v151 is reference evidence only. Use a fresh experimental build from imported source. No production signing or deployment.

**Proposed future procedure.** Owner approval is required for key creation, APK signing, provisioning changes, device transition, and production rollout. Use [the v151 test artifact](../phase-1/dpc-v151-compatibility.md) unchanged during design and approved compatibility testing. Historical experimental certificates are acceptable for development; actual installed cohorts still constrain in-place updates.

## Android production signing

```mermaid
flowchart LR
  I["Verified v151 input and payload identity"] --> A["Owner approval and offline signing"]
  K["Protected production key and encrypted offline backup"] --> A
  A --> V["Verify signature, package, signer and APK SHA-256"]
  V --> P["Generate and verify QR provisioning metadata"]
  P --> T["Approved fresh and applicable upgrade pilot"]
  T --> R["Manual release with signed APK and public manifest"]
```

1. **Identify cohorts.** Record package, admin component, current versionCode, signer/lineage and OS/OEM/owner state for approved representative devices. Separate new employee devices, previously enrolled production devices and experimental cohorts. Capture device identity and current rollout evidence without exporting secrets.
2. **Approve identity and input.** Establish the owner-controlled production key and recovery ceremony; bind it to a reviewed input APK, measured bytes and payload identity. Re-sign v151 without recompiling when source/payload compatibility is proven, and separately approve any change requiring a different APK build/versionCode. Existing same-signer releases use a monotonically increasing versionCode; a different signer with the same code is not an update path.
3. **Verify and prepare.** Follow [APK signing and checksums](apk-signing.md). Release manifest: input and output digest, signer cert fingerprint, package, receiver, code/name, schemes/lineage, supported API/OEMs, approved download URL, QR/checksum manifest, tool versions, rollout/rollback plan, known limitations and approvals. Fleet gets signed bytes plus public metadata; original/secret credentials and the signing keystore stay off the VM. Never serve a v151 asset under an unchanged v135 checksum or QR.
4. **Select permitted transition.**

   | Cohort | Allowed path after approval |
   |---|---|
   | Fresh, never enrolled | Provision approved production-signed v151 with matching QR/checksums. Validate Device Owner before treating device as managed. |
   | Installed same production signer | Backend-only move must accept existing APK and credentials. A later update requires an approved APK/code and a device-specific compatible install. |
   | Installed experimental signer | No automatic in-place conversion. Prove compatible signing lineage and newer approved APK if applicable. If impossible, obtain an explicit owner decision for staged migration or re-provisioning with data custody and enrollment continuity plans. Never reset, uninstall or re-enroll without separate scoped approval. |

5. **Accept before expanding.** Verify independent tool results and final download hash, QR mode, receiver, DNS/TLS endpoint as an existing prerequisite (external network administration is outside scope). On scoped pilot devices confirm saved identity, signer, management role, English assignment prompt, host binding, wake/degraded recovery, command/ack, policy/schedule, remote/file/APK workflows, OEM restrictions and existing client continuity after backend cutover. Negative tests: wrong signer/hash, changed receiver/version regressions, expired/invalid enrollment and lost wake. For Device Owner, replacing/uninstalling the DPC can disrupt management or require approved reset/re-provisioning depending on device/OS; validate fallback before committing.
6. **Release and recovery.** Separate APK production approval from server build/deploy approvals. Record exact approved APK, provisioning artifact and compatibility window; stage initial small cohort and operator stop/rollback criteria. Restoring old server files/metadata does not downgrade installed APKs. Do not publish an incompatible APK or restore an older signer as an assumed rollback; keep back-compat contracts for already-updated devices. Test offline signing key recovery and certificate fingerprint continuity periodically using owner-approved drills.

Production signer, procurement, fleet matrix, exception policy for Employee ID wording and fallback pacing, and actual production device evidence remain owner decisions; none was executed during Phase 1.
