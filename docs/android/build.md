# Experimental Android build

D-036 established the experimental v152 baseline. Import commit 0454f50 preserves the working source; commit 1feb4b6 changed only versionCode. Source parity with the historical v151 binary has never been established. The P4-04 candidate is versionCode 153, versionName 1.0.0, application ID `com.fleet.dpc` and retains the existing receiver. D-055 authorizes a separate local signing identity for v153 and later builds.

## Build and verification

Run from the repository root with Git, Bash, Python 3 and Docker. Use the local builder content ID in `tooling/android-image.id`. Its source recipe and SDK checksums are in `tooling/android-builder/`. On a new machine import the exact approved builder image, or rebuild the pinned recipe after SDK license review and verify the resulting toolchain before approving a new image ID. A rebuilt image can have a different ID. No production runtime service uses this builder.

1. Choose a new absolute scratch directory outside Git. Run `bash scripts/android-build.sh "$JOB"`. Gradle resolves dependencies from the declared repositories in an isolated cache. No signing material is mounted.
2. Inspect lint and JUnit results. For the D-055 signing identity, on the offline Windows signing workstation run `pwsh -File scripts/android-sign-local.ps1 -UnsignedApk <unsigned-apk> -OutputApk <new-apk-path>`. It uses the SDK Build Tools 36.0.0 from `ANDROID_SDK_ROOT`, validates the package and version, and publishes the signed APK only after signature, certificate and alignment verification. `scripts/android-check.sh` remains the separate verifier for the original v152 signing identity if it is recovered.
3. Keep the verified APK and manifest under ignored artifacts/ in the project. Track only sanitized provenance. Recompute the signed hash after any new build. Signer, timestamp and dependency resolution can affect byte identity.

## Compatibility limits

The release build uses the source default system trust profile and embedded configuration verification public key. No managed CA or server-side private key is imported. Validate trust and signed handoff against the intended test environment. APK signing is independent of configuration signing.

The installed OPD2415 v152 uses a different signer. A D-055 APK cannot update that installation, even with a higher versionCode. Keep the existing installation and enrollment intact. Provisioning with the D-055 identity is for devices explicitly authorized for new enrollment; it does not migrate Host #4.

## Local signer custody

- PKCS#12: `secrets/android-signing/fleet-dpc-local.p12`, ignored by Git and restricted to the Windows signing account. Alias: `fleet-dpc-local`. Certificate SHA-256: `bb7ac04b37293ca071bc1c97568f4a467e96a8f6b3dca07b72fbf53d409d42a7`.
- Passphrase: `%LOCALAPPDATA%\FleetPlatform\android-signing\password.dpapi`, protected by Windows DPAPI for the signing account and a restricted filesystem ACL. It is unlocked only on the signing workstation and passed to the signing process without writing plaintext to disk or printing it.
- Back up the encrypted PKCS#12 to encrypted offline storage. Keep a recoverable copy of its passphrase separately in an existing password vault or on a separate encrypted offline medium; transfer it directly from the signing account without console output, logs, or plaintext temporary files. The DPAPI file alone is not a portable backup. On a replacement workstation, restore the keystore and protect the recovered passphrase with that signing account's DPAPI. Before using the restored key, verify the certificate fingerprint above and sign and verify a disposable unsigned build.

## Phase 3 evidence

The [release manifest](android-release-manifest.json) identifies the APK stored at `artifacts/android/152/fleet-dpc-152-experimental.apk`. The adjacent release-manifest.json is byte-identical to the tracked manifest. The checks directory retains local SDK output and lint reports. A Git-only copy requires the signed artifact separately. Keep the experimental signer outside the repository and restrict access.

- The 1,403,300-byte APK passed apksigner v2/v3 with one RSA 3072 test certificate, zipalign, Python ZIP CRC and duplicate-name checks, aapt package, SDK and receiver checks. No assertion of v1, v4 or production trust.
- The archived standalone v151 signer starts with 47e148be. The new fingerprint starts with 879bb251. Version and signer differ. Both manifest dumps disallow cleartext. Only 152 explicitly references xml/fleet_system_trust, which selects system trust anchors. Test private CA requirements separately before any lab rollout.
- A read-only DEX string-table comparison found 23,246 distinct entries in v151, all present in v152 plus fleet_system_trust. Both had the same eight literal paths for bootstrap, enroll, heartbeat, results, catalog, file device, wake registration and wake. This cannot prove identical control flow, dynamically constructed URLs, receiver behavior or runtime parity.
- Debug and release each passed 758 JVM tests with zero failures, errors or skips. Each lint report has zero errors and 43 warnings, including API-level, identifier handling, old target SDK and resource findings. Gradle also warned about deprecated calls and absent Platform Tools. Review findings before any deployment decision. No source cleanup was attempted.
- A second Gradle invocation with the same private cache and project, network disabled, added `--offline -PfleetDpcUnsigned=true assembleDebugAndroidTest`. Instrumentation packaging succeeded. No device or emulator tests ran.

## Lint triage for 152

The retained debug and release XML reports have identical rule, location and flagged source sets. The 43 findings per variant are grouped below. Paths refer to android-dpc/app/src/main unless stated otherwise. No warning was suppressed. These are source observations and proposed device checks.

| Count | Review and required follow-up |
|---:|---|
| 4 | HardwareIds. EnrollmentWorker.kt:270–277 uses ANDROID_ID with a build fingerprint hash fallback and reads serial information. Different devices may share a build fingerprint. Never bind a host or authorize solely by these values. Test collisions and missing identifiers. TelephonyInventoryCollector.kt:34,44 reads line and SIM identifiers. Review collection need, role limits, retention and redaction before rollout. Test restricted and SIM-less devices. |
| 1 | DataExtractionRules. AndroidManifest.xml:95 disables backup but provides no explicit extraction rules. Verify cloud and device-transfer exclusions for credentials, policy state and pending results on API 31+ across OEMs. Keep signer transitions blocked until proven. |
| 4 | Autofill. activity_main.xml:139,163,187,309 covers URL, token, assignment and search. Token masking via textPassword does not establish autofill exclusion. Test save prompts and unintended reuse with managed autofill providers. |
| 2 | SelectedPhotoAccess. Manifest lines 66–67 request image and video access. Verify partial, denied and revoked grants on Android 14 against FileRootsReporter and actual file results. Never infer all-files access from media permission. |
| 16 | InlinedApi. Check API 24–34 for charging evidence, permission flags, screenshot errors, password complexity, Bluetooth restrictions, provisioning modes and all-files intents. PasswordPolicy.kt:95–99 guards the complexity getter, but a default value cannot prove a device policy. SettingsCommandHandler.kt:42 has an alternate settings path. Test absence of both screens. |
| 4 | Two UseRequiresApi findings in OwnerUserRestrictions.kt:95–97, one ObsoleteSdkInt in CommandExecutor.kt:507 and one UnusedAttribute in fleet_accessibility_service.xml:19. Verify caller guards, unsupported capture status and policy failure reporting on older devices. |
| 2 | UsableSpace. ApkDownload.kt:12 uses usableSpace and reserves 128 MiB. Exercise low storage, interrupted writes, cleanup and digest validation. |
| 3 | OldTargetApi, GradleDependency and NewerVersionAvailable concern SDK 34 and OkHttp 4.12.0. Review API behavior, dependencies and advisories separately before changing pinned inputs. Version notices alone do not prove a vulnerability. |
| 7 | Overdraw, four UnusedResources, MonochromeLauncherIcon and SetTextI18n are presentation or maintenance issues. Defer cleanup until an authorized Android revision. |

B-011 owns the device checks. Require separate approval for client changes. Backend privacy and collision controls can be tested independently with synthetic identities.
