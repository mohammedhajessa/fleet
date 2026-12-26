# Fleet Platform — Production Docker Runtime (`deployment/`)

Single-VM production runtime built for official Fleet **v4.96.0** (`74050d0ebf40a13febb3b1a1d9273072a9a9a9a0`) plus isolated custom modules, Remote Gateway, MySQL 8.4, and Redis 7.4.

> **Scope boundaries:** No Nginx/reverse proxy, no OpenBao/external secrets-manager client, no CI/CD, no `:latest` tags, and **never** run `docker compose down -v`.

---

## 1. Service Map & Port Requirements

| Service | Image Source | Network(s) | Published Host Port | Healthcheck |
|---|---|---|---|---|
| `fleet` | Custom (`deployment/docker/fleet.Dockerfile`) | `ingress`, `data`, `transport` | `${FLEET_BIND_ADDRESS:-127.0.0.1}:${FLEET_PORT:-8080}:8080` (**HTTPS**) | Built-in static `/usr/local/bin/fleet-healthcheck` (`https://127.0.0.1:8080/healthz`) |
| `remote-gateway` | Custom `FROM scratch` (`deployment/docker/remote-gateway.Dockerfile`) | `transport` (internal only) | **None** | Built-in `remote-gateway -healthcheck` (`https://127.0.0.1:8443/healthz`) |
| `mysql` | Official `mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00` | `data` (internal only) | **None** | `mysql SELECT 1` |
| `redis` | Official `redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe` | `data` (internal only) | **None** | `redis-cli ping` |

---

## 2. Persistent Volumes (Outside Git)

| Volume | Mount Path | Contents |
|---|---|---|
| `mysql_data` | `/var/lib/mysql` | `fleet_core` (Fleet-owned) and `fleet_custom` (Custom-owned) databases |
| `redis_data` | `/data` | Fleet Redis AOF state |
| `dpc_apps` | `/var/lib/fleet-dpc-apps` | Uploaded managed Android APK artifacts (owned by UID `1000:1000`) |

---

## 3. Company IAM (OpenBao) Certificate Handoff & End-to-End TLS

Fleet Platform contains **zero OpenBao integration**. Your company's IAM team issues TLS certificates externally and places the PEM files on the VM outside Git (for example under `/etc/fleet-platform/tls/`):

| Variable | Purpose | Permissions |
|---|---|---|
| `FLEET_TLS_CERT_FILE` / `FLEET_TLS_KEY_FILE` | Fleet HTTPS server certificate & private key | Readable by UID `1000` (`chgrp 1000`, `chmod 640` for key, `644` for cert) |
| `GATEWAY_TLS_CERT_FILE` / `GATEWAY_TLS_KEY_FILE` | Internal Remote Gateway TLS cert (**must include SAN `DNS:remote-gateway`**) | Readable by UID `1000` |
| `GATEWAY_CA_CERT_FILE` | CA certificate verifying `GATEWAY_TLS_CERT_FILE` | Readable by UID `1000` (`644`) |

**Certificate renewal:** When IAM replaces the PEM files on the VM host, run `deployment/scripts/preflight.sh --env-file /etc/fleet-platform/.env` and restart only the affected container (`docker compose --env-file ... -f deployment/compose.yaml restart fleet` or `remote-gateway`). Zero image rebuild and zero database downtime.

---

## 4. Enterprise Reverse Proxy Requirements (External Infrastructure Team)

Because Fleet Platform's Android DPC RFC 9421 signing verification and Wake sockets require **`r.TLS != nil`** end-to-end, any external reverse proxy or load balancer placed in front of Fleet **must**:

1. **Forward over HTTPS** (`proxy_pass https://<fleet-vm>:8080`, never plain `http://`).
2. **Preserve the lowercase `Host` header** matching the enrolled Fleet domain (required for RFC 9421 `@authority` signature verification).
3. **Allow WebSocket upgrades** (`Upgrade`, `Connection: upgrade`) on `/remote/ws/*` (Wake, Remote Control, Remote Files) with long read/send timeouts (e.g., `3600s`) and request/response buffering disabled for large APK uploads and streaming file downloads.
4. **Forward `X-Forwarded-For`** so Fleet records real device Public IPs.

---

## 5. Build, Preflight, Migrate, and Start Workflow

```bash
# 1. Build reproducible production images (build machine, never deploys)
./deployment/scripts/build-images.sh \
  --release v4.96.0-rc1 \
  --out /var/lib/fleet-platform/builds/v4.96.0-rc1 \
  --apk /var/lib/fleet-platform/dpc/fleet-dpc-release.apk \
  --dashboard /path/to/dashboard-deps \
  --go /path/to/go \
  --go-cache /path/to/go-cache

# 2. Prepare /etc/fleet-platform/.env (chmod 600) from deployment/.env.example
#    and run fail-closed preflight verification:
./deployment/scripts/preflight.sh --env-file /etc/fleet-platform/.env

# 3. Initialize/migrate fleet_core and fleet_custom with least-privilege grants:
./deployment/scripts/prepare-db.sh --env-file /etc/fleet-platform/.env

# 4. Start all 4 production services (only after explicit deployment approval):
docker compose --env-file /etc/fleet-platform/.env -f deployment/compose.yaml up -d --wait
```
