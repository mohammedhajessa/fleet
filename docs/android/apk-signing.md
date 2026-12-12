# Android APK signing — future production procedure

> Current scope under D-035/036 supersedes the earlier Gate 2 hold and binary-only guidance below. v151 is reference evidence only. Use a fresh experimental build from imported source. No production signing or deployment.

**Design only.** No keys, keystores, signed files or APK builds were created here. The selected experimental binary and verified metadata are in the [v151 contract](../phase-1/dpc-v151-compatibility.md). Production signing is a future release requirement; it does not block Phase 1 review.

## What identifies the application

- An APK signature binds APK contents to a private key. The public key validates the signature. The X.509 certificate contains the public key and identity metadata; self-signed is normal for Android package signing. Android update identity is based on the signing certificate(s) and supported signing lineage, not trust in a public CA or a matching certificate subject.
- `com.fleet.dpc`, its admin receiver, versionCode and manifest permissions are separate from signature identity. Devices use these in installation/provisioning and management. APK signing is also separate from TLS, Fleet's DB/encryption identity, and the DPC's embedded public key for signed configuration updates.
- Java Keystore (`JKS`) is a Java-specific format; PKCS#12 (`.p12`) is a standard password-protected container for private keys and certificate chains. Use PKCS#12 unless custody tooling requires JKS. Preserve the file, alias, certificate fingerprint, key algorithm, custody and recovery metadata. Export certificates by alias without exporting private keys.

## Approved ceremony and verification commands

Examples for a later approved release on a controlled offline signing workstation with reviewed JDK and Android SDK build-tools (e.g. the available approved build-tools 36.0.0 recipe). Do not use a production runtime, project checkout, or Docker image to store/use the key. Use interactive passphrase prompts; never supply passwords as command arguments, record terminal input or copy them into logs. Paths below are placeholders; the working directory is private and outside Git. Set certificate identity, key alias and validity with the owner.

```bash
# Create once, only after approval. Use a new protected path and preserve the original.
keytool -genkeypair -alias fleet-dpc-production -keyalg RSA -keysize 3072 \
  -sigalg SHA256withRSA -validity 9125 -storetype PKCS12 \
  -keystore fleet-dpc-production.p12

# Public certificate only; default export is DER (omit -rfc).
keytool -exportcert -alias fleet-dpc-production \
  -keystore fleet-dpc-production.p12 -file fleet-dpc-production.der
keytool -printcert -file fleet-dpc-production.der
```

Re-signing can preserve APK source/compiled code and versionCode when distribution to fresh devices is authorized. Use a copy of the exact reviewed v151 input; prefer the matching unsigned original if its DEX, resources and manifest can be shown equivalent. A pre-signed input may be signed to a *new output* after checking the signing tool replaces old signing blocks/certificate(s); do not use multi-signer options to fake an update lineage. Refuse a changed payload identity. Check alignment first; if needed align a disposable working input before signing, according to SDK tool guidance and native library requirements. Do not edit the archive after signing.

```bash
# After approved input equivalence/identity checks and alignment on a working copy:
apksigner sign --ks fleet-dpc-production.p12 --ks-key-alias fleet-dpc-production \
  --min-sdk-version 24 --v2-signing-enabled true --v3-signing-enabled true \
  --out fleet-dpc-v151-production.apk approved-working-input.apk

apksigner verify --verbose --print-certs --min-sdk-version 24 \
  fleet-dpc-v151-production.apk
aapt2 dump badging fleet-dpc-v151-production.apk
sha256sum fleet-dpc-v151-production.apk fleet-dpc-production.der
```

Check `apksigner` exit zero, expected signer count/lineage, verified schemes for the supported API range, package/admin, manifest flags, versionCode and captured digest. Also inspect decoded manifest for expected receiver and Android policy metadata; `dump badging` alone does not establish admin registration. Match the DER hash to the reported certificate SHA-256. Verify DEX/resources/manifest by ZIP entry hash against the approved input; packaging/alignment/signature records may change. Test Android SDK/OEM matrix with the exact bytes, independent of host tools. Raw checksum or cert metadata alone is not signature verification.

## Provisioning checksums and distribution

Android provisioning's `EXTRA_PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM` hashes the **final APK bytes**, while `EXTRA_PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM` hashes the Android signing certificate/signature representation as specified by Android (use verified DER cert for the accepted single signer). Values are URL-safe Base64 digests (verify exact encoding/padding and SDK/provisioner expectations against [DevicePolicyManager](https://developer.android.com/reference/android/app/admin/DevicePolicyManager)). Use SHA-256 for the supported v151 API range; older platform rules are outside this baseline. Hex from `sha256sum` is recorded for artifact integrity, not pasted directly into QR extras. Verify the actual QR/provisioning manifest, receiver/package, download location and whichever checksum extras the approved flow uses. Recalculate checksums whenever APK bytes or signer change.

## Custody and recovery

Use owner-controlled offline storage, narrow access, encrypted offline backups in independent locations and separated password/recovery custody. Track separate inventory entries for keystore, public certificate, alias, backup integrity, approval and signing logs containing no secrets. Test offline recovery to verify alias, public certificate and a disposable signature against the expected key; no copy to Fleet, Git, CI, or Docker images. Lost key or exposed key is an incident, not permission to roll out an incompatible replacement. Fleet receives the signed APK and public release metadata only from this workflow.

Do not assume arbitrary key rotation is supported. A valid proof-of-rotation lineage must be signed by the necessary keys, supported by the Android SDK, signing scheme and OS/install channel, and tested at every deployed API level. `apksigner rotate` and its rotation-min-SDK options do not make unrelated certificates compatible and may require retaining older keys for older OS versions. For unchanged production signer use monotonically increasing versionCode for future releases; same number or same versionName does not establish allowed upgrade. See [production-release.md](production-release.md).

Authoritative sources: [Android apksigner](https://developer.android.com/tools/apksigner), [Android v3 signing and lineage](https://source.android.com/docs/security/features/apksigning/v3), [Java keytool](https://docs.oracle.com/en/java/javase/21/docs/specs/man/keytool.html).
