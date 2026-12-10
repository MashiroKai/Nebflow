# Local OnlyOffice Document Server (Stand Office Editor)

Stand supports full-featured in-browser editing for `.pptx`, `.docx`, and `.xlsx` via a local **OnlyOffice Document Server** container, with automatic graceful fallback to local read-only preview when OnlyOffice is not running.

## 1. Quick Start (Docker Desktop — Windows / macOS / Linux)

```bash
docker compose -f deploy/onlyoffice/docker-compose.yml up -d
```

Verify it is healthy:

```bash
curl http://127.0.0.1:8080/healthcheck
# Expected: true
```

## 2. Configure Stand (`nebflow.json` or Environment / JVM Props)

Add the `onlyoffice` section to your data root `nebflow.json` (e.g. `~/.stand/nebflow.json`) so Stand's CSP dynamically allows the local OnlyOffice origin:

```json
{
  "onlyoffice": {
    "url": "http://127.0.0.1:8080",
    "jwtSecret": ""
  }
}
```

Or pass via environment variables / JVM system properties:

| Setting | `nebflow.json` key | Env var | JVM `-D` prop | Default |
|---|---|---|---|---|
| Enabled | `onlyoffice.enabled` | `STAND_ONLYOFFICE_ENABLED` | `stand.onlyoffice.enabled` | `true` |
| Local URL | `onlyoffice.url` | `STAND_ONLYOFFICE_URL` | `stand.onlyoffice.url` | `http://127.0.0.1:8080` |
| JWT Secret | `onlyoffice.jwtSecret` | `STAND_ONLYOFFICE_JWT_SECRET` | `stand.onlyoffice.jwtSecret` | *(none)* |
| Callback Base | `onlyoffice.callbackBaseUrl` | `STAND_ONLYOFFICE_CALLBACK_BASE_URL` | `stand.onlyoffice.callbackBaseUrl` | `http://host.docker.internal:<port>` |

> **Security:** Only loopback origins (`127.0.0.1`, `localhost`, `[::1]`) are accepted for `onlyoffice.url` and CSP `frame-src` / `script-src`. External origins are rejected.

## 3. Enabling JWT (Recommended)

```bash
ONLYOFFICE_JWT_ENABLED=true ONLYOFFICE_JWT_SECRET=your-local-secret \
  docker compose -f deploy/onlyoffice/docker-compose.yml up -d
```

Set the same `jwtSecret` in `nebflow.json` under `"onlyoffice": { "jwtSecret": "your-local-secret" }`.

## 4. `host.docker.internal` & Linux Notes

- **Windows / macOS Docker Desktop**: `host.docker.internal` resolves automatically to the host machine where Stand is running.
- **Linux**: `docker-compose.yml` includes `extra_hosts: ["host.docker.internal:host-gateway"]`. Make sure Stand's gateway port is reachable from the `docker0`/bridge interface, or run OnlyOffice with `--network host` and set `onlyoffice.callbackBaseUrl` to `http://127.0.0.1:<port>`.
