---
name: android-dpc-engineering
description: Maintain Android Device Owner enrollment, policies, communication, and APK upgrade compatibility safely.
---
# Android DPC Engineering

Use for DPC, Gradle, Device Owner, enrollment, policy, heartbeat, commands, or APK release tasks.

1. Inspect application ID, signing references, version code, variants, min/target SDK, and device matrix.
2. Preserve Employee ID-only enrollment; do not request employee name.
3. Preserve English enrollment prompt.
4. Preserve current Device Owner and kiosk flows.
5. Check Android API and OEM differences for every policy.
6. Keep protocol contracts synchronized with backend and Gateway.
7. Make command execution idempotent and report status.
8. Test restart, offline/reconnect, lost wake, and pending-command retrieval.
9. Validate APK upgrade compatibility and signing identity.
10. Never expose signing keys or credentials.

**Output:** changed components, SDK/device compatibility, build/test results, APK identity implications, protocol changes, and device-test evidence.

**Never:** change package ID or signing identity without an approved migration plan.
