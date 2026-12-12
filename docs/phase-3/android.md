# Experimental Android build

D-036 supersedes earlier release guidance. Use versionCode 152, versionName 1.0.0, application ID com.fleet.dpc and the existing receiver. Import commit 0454f50 preserves the working source. Commit 1feb4b6 changes only versionCode. No Kotlin, XML or protocol changes were made. Source parity with the historical v151 binary has never been established. The Assignment-To label, unbounded unhealthy-wake fallback, kiosk and policy behavior still need physical verification. Preserve employee identifiers and enrollments.

## Build and verification

Run from the repository root with Git, Bash, Python 3 and Docker. Use the local builder content ID in `tooling/android-image.id`. Its source recipe and SDK checksums are in `tooling/android-builder/`. On a new machine import the exact approved builder image, or rebuild the pinned recipe after SDK license review and verify the resulting toolchain before approving a new image ID. A rebuilt image can have a different ID. No production runtime service uses this builder.

1. Choose a new absolute scratch directory outside Git. Run `bash scripts/android-build.sh "$JOB"`. Gradle resolves dependencies from the declared repositories in an isolated cache. No signing material is mounted.
2. Keep the experimental PKCS12 file and its password file in a restricted directory outside Git with filenames experimental.p12 and password. Use alias experiment. Supply no production credentials. Run `bash scripts/android-check.sh "$JOB" "$TEST_KEYS"`. This checks source tree identity and alignment, signs offline and verifies APK signatures, metadata and ZIP integrity. Inspect lint and JUnit results before accepting any artifact.
3. Keep the verified APK and manifest under ignored artifacts/ in the project. Track only sanitized provenance. Recompute the signed hash after any new build. Signer, timestamp and dependency resolution can affect byte identity.

## Compatibility limits

The release build uses the source default system trust profile and embedded configuration verification public key. No managed CA or server-side private key is imported. Validate trust and signed handoff against the intended test environment. APK signing is independent of configuration signing.

The new experimental certificate has no established lineage to the historical signer. A higher versionCode alone cannot authorize an in-place replacement. Treat this as a fresh lab installation candidate only. Do not uninstall, reset or reprovision enrolled devices. Require approved cohort-specific upgrade and rollback evidence covering Device Owner, Profile Owner, existing credentials, pending work, offline recovery and OEM/API differences. Production signing requires a separate decision.
