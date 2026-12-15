# Monitoring Stack

This folder spins up the observability toolchain (MinIO, Mimir, Loki, Grafana, Alloy).

## Prerequisites

- Docker / Docker Compose v2
- Start Traefik to create `web`, and make sure the shared internal `observability` network exists (see [Docker deployment](../README.md)). Monitoring uses it but does not manage it.
- Keep the upstream `minio/minio:latest` image available locally. Both MinIO and bucket setup use it without pulling from Docker Hub. On a fresh host, load it from a trusted image archive and verify that it includes the client: `docker run --rm --pull=never --network none --entrypoint /usr/bin/mc minio/minio:latest --version`.
- The blue and green application services join the observability network with deployment-specific aliases
- `kyc` exposes `/actuator/prometheus` on port `8084`

## Quick start

```sh
cd docker/monitoring
# Start storage + monitoring plane
docker compose --env-file .env_live up -d minio createbuckets mimir loki alloy grafana
```

Grafana is available through Traefik at `https://<GRAFANA_DOMAIN>:8443`.

## What runs here

| Service  | Purpose                                  |
|----------|-------------------------------------------|
| MinIO    | S3-compatible storage backend for Mimir   |
| Mimir    | Long-term Prometheus-compatible metrics   |
| Loki     | Central log store                         |
| Alloy    | Agent scraping metrics + receiving logs   |
| Grafana  | Dashboards, log exploration, alerting     |
| Peppol alert relay | Adds a redacted Loki log preview and Explore link to import and send alerts |

Alloy scrapes the blue and green application services through deployment-specific aliases and remote-writes into Mimir with tenant `1`. Logs pushed to `http://alloy:3200/loki/api/v1/push` are forwarded into Loki.

## Dashboards & datasources

Grafana is pre-provisioned with:

- Datasources: Loki + Mimir (`docker/monitoring/grafana/provisioning/datasources`)
- Dashboards: `KYC Service Overview` (`docker/monitoring/grafana/dashboards`)

Files under `grafana/dashboards` are automatically loaded into the *KYC* folder.

## Peppol import and send alerts

Grafana has two separate warnings for failures recorded in the last 15 minutes:

| Alert | What it covers | Explore filter |
|-------|----------------|----------------|
| **Peppol invoice import failures** | Inbox transport failures are reported starting with the third consecutive failed poll per access point; a successful poll resets the count. Other poll failures and individual download, import or acknowledgement failures are reported immediately. Failed downloads stay unacknowledged and other inbox items continue. | `{source="proxy"} |= "PEPPOL_IMPORT_FAILED"` |
| **Peppol invoice send failures** | Operational failures where sending is deferred or the outcome is unknown, including authorization retries and failed delivery-status checks. Terminal failures are stored on the invoice for the user and are not logged or sent to Discord. | `{source="proxy"} |= "PEPPOL_OUTBOUND_FAILED"` |

Both use the Peppol alert relay and the existing Discord webhook; other alerts still go directly through `ops-discord`. The relay adds an Explore link and up to five matching entries from the last 15 minutes. The preview shows only UTC timestamps and mapped reasons, never IDs, raw logs or invoice data. If Loki is unavailable, the warning and link still go out.

1. Set `DISCORD_WEBHOOK_URL` and `PEPPOL_ALERT_RELAY_TOKEN` in `docker/monitoring/.env_live`. Run `openssl rand -hex 32` and paste its output as the token value. Monitoring Compose passes the same token to Grafana and the relay; the proxy and app do not need either secret. An unset token disables relay delivery.
2. Deploy the updated proxy and enable its `loki` profile alongside the existing profiles, so operator logs reach Alloy on port `3202`. Without Loki logs, the metrics can still fire but there will be no entries to preview.
3. From `docker/monitoring`, apply the monitoring changes with `docker compose --env-file .env_live up -d peppol-alert-relay grafana`. Restart Grafana if its provisioning files changed without a container recreation.

## Validating data flow

1. Start monitoring stack (above)
2. Start the blue or green application stack
3. Hit any KYC endpoint to generate metrics/logs
4. Grafana → Explore → Loki (`{source="kyc"}`) to see logs
5. Grafana → Dashboards → *KYC* → *KYC Service Overview* to see Micrometer counters
