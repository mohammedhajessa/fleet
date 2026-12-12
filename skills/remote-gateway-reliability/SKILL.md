---
name: remote-gateway-reliability
description: Design reliable WebSocket wake signaling, durable command delivery, remote sessions, and fair file transport.
---
# Remote Gateway Reliability

Use for WebSockets, wake signaling, commands, remote sessions, or file transport.

Core invariants:
1. Persist every durable command before sending wake.
2. Wake is a hint, not the command store.
3. Lost WebSocket/wake messages must not lose commands.
4. Devices retrieve pending commands after reconnect.
5. Use unique IDs, idempotency, expiry, retry state, and audit records.
6. Separate control-plane priority from bulk transfer.
7. Apply bounded queues, concurrency, timeouts, and backpressure.
8. Authenticate and authorize every remote session.
9. Audit session creation, control actions, and file access.

Test duplicate, delayed, lost, and out-of-order messages; Gateway restart; device reconnect; pending commands; concurrent sessions; and file-transfer starvation.

Do not store durable command state only in Redis or process memory.

**Output:** protocol contract, sequence/state diagrams, failure matrix, metrics, tests, and operational limits.
