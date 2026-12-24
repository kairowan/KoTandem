# Tutorial 06: Observability, Hot Reload & Zero-JVM Native Deployment

Shipping features is only half the story — running reliably in production matters just as much. This chapter covers KoTandem's offline config preflight, zero-downtime hot reload, sanitized observability, local diagnostics, and single-binary native deployment.

## 1. Layered Configuration & Offline Startup Preflight

KoTandem loads declarative `config/application.yaml`, layering `application-{env}.yaml` and development `application-local.yaml`, with environment variables taking highest precedence. Secrets are enforced via `${ENV_NAME}` placeholders:

```yaml
kotandem:
  application:
    environment: production
  server:
    host: 0.0.0.0
    port: 8080
    maxRequestBytes: 65536
  datasource:
    default:
      driver: postgresql
      connection: ${KOTANDEM_POSTGRES}
      pool:
        maximumSize: 16
        acquireTimeoutMillis: 5000
        reloadIntervalMillis: 15000
```

Validate configuration syntax and module boot ordering offline before rollout (no DB connection, no port bind, never prints secrets):

```sh
KOTANDEM_ENV=production ./backend.kexe --check-config --config /etc/kotandem/application.yaml
```

## 2. Live Configuration & Connection Pool Hot Reload

When `reloadIntervalMillis` is configured, the native server polls configuration changes without restarting:

- **Database pool hot reload**: adjust `maximumSize`, `acquireTimeoutMillis`, `idleTimeoutMillis`, `maxLifetimeMillis`, and `transaction.timeoutMillis` live. Candidate pools are validated before taking new traffic, old pools drain in-flight transactions and streams gracefully, and invalid candidates safely keep the existing pool active.
- **OTLP endpoint hot swap**: telemetry export destinations can also be rotated dynamically.

## 3. Structured Logs, Metrics & Sanitized Audit

Built-in `Monitoring` and `SqlTelemetry` exporters provide production-ready visibility by default:

- **Structured JSON Lines logs**: emit `rpc.completed`, `sql.slow`, `transaction.completed`, and `sync.closed` events with **strict field whitelisting** so tokens, passwords, SQL text, and user payloads never leak into logs.
- **Prometheus & OTLP/HTTP batch export**: plug directly into OpenTelemetry Collector and Prometheus scrapers.
- **Health probes**: built-in `/health/live` and `/health/ready` endpoints for systemd, Nginx, and Kubernetes.

During development or incident triage, launch the read-only local console:

```sh
python3 tools/dev_console.py --port 8080 --events events.jsonl --offline profiles.json
```

Or paste logs / offline JSON directly into the [Online Debugger → Dev Console tab](../../../debugger/?lang=en) (100% browser-local parsing, zero uploads).

## 4. Zero-JVM Single-Binary Packaging & Rollout

Build a self-contained native release bundle for your target platform (`linuxX64`, `linuxArm64`, or `macosArm64`):

```sh
./build.sh package linuxX64
```

The output is a minimal native directory containing the compiled `backend.kexe`, sample `config/`, SQL migration scripts, and preflight checklists. Target servers require **no JDK / JRE** — pair with the `systemd` and `nginx` templates in `deploy/README.md` for zero-JVM rollout and clean rollback.

---

🎉 **Congratulations on completing all 6 hands-on tutorials!**
Explore next:
- [Full-Stack Project Initializer](../../../initializer/?lang=en) — customize presets & preview generated files visually
- [Online Debugger & Contract Explorer](../../../debugger/?lang=en) — test RPC / HTTP / WebSocket & analyze logs in the browser
- [14-Page Vector Architecture Gallery](../../../architecture/?lang=en) — inspect module boundaries and compile-time pipelines
- [Complete Technical Reference](../../guide/reference.md) — full environment variables, CLI flags, and verification scripts
