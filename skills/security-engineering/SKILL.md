---
name: security-engineering
description: Apply threat modeling, least privilege, secure authorization, secret handling, and security review to Fleet customizations.
---
# Security Engineering

Use for authentication, authorization, enrollment tokens, remote control, file/APK access, secrets, container hardening, or licensing review.

1. Identify assets, actors, trust boundaries, entry points, and abuse cases.
2. Separate authentication from authorization.
3. Enforce server-side authorization on every sensitive operation.
4. Apply least privilege to DB users, containers, and service credentials.
5. Protect enrollment tokens/device credentials; define expiry and rotation.
6. Protect remote sessions and file transfer with explicit authorization and audit.
7. Validate file type, size, path, and ownership.
8. Test path traversal, IDOR, replay, and privilege escalation.
9. Keep secrets out of source, images, logs, and reports.
10. Review dependencies and container images.
11. Document mitigations and residual risks.

Licensing: do not implement a mechanism that grants Fleet paid entitlements without valid authorization. Custom-platform permissions remain separate from Fleet Premium.

**Output:** threat model, controls, tests, findings, severity, remediation, and residual risk.
