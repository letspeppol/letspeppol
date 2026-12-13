# Docker deployment

Traefik creates `web`, and Database creates the internal `database` network. The shared `observability` network is provisioned separately so a Monitoring redeploy cannot replace it while the application stacks are attached.

On a fresh host, or after a Docker state reset if the network is missing, create it before starting Monitoring or the application stacks:

```sh
docker network create --driver bridge --internal observability
```

On an existing host, reuse the network in place. Check it with `docker network inspect --format 'driver={{.Driver}} internal={{.Internal}}' observability` (expected: `driver=bridge internal=true`). Compose does not enforce these properties on external networks. If they differ, plan a separate migration rather than removing the network or disconnecting running services during an update.

Start the stacks in dependency order:

```sh
docker compose --env-file docker/traefik/.env_live -f docker/traefik/docker-compose.yml up -d
docker compose --env-file docker/database/.env_live -f docker/database/docker-compose.yml up -d
docker compose --env-file docker/monitoring/.env_live -f docker/monitoring/docker-compose.yml up -d
docker compose --env-file docker/green/.env_live -f docker/green/docker-compose.yml up -d
```

Port `8443` binds to localhost by default. Set `INTERNAL_BIND_ADDRESS` in the Traefik environment to the host's Tailscale address when Grafana and Adminer should be reachable from the tailnet.

## Large Recommand inbox documents

The proxy buffers Recommand responses up to `RECOMMAND_MAX_RESPONSE_BYTES` (default: `134217728`, or 128 MiB). The app's proxy client uses `PROXY_MAX_RESPONSE_BYTES`, which defaults to the same value in Compose so a document imported by the proxy can also reach the app. These limits apply to encoded JSON, not the raw attachment. Check both containers' memory budgets before increasing them: decoding JSON and validating the embedded UBL can take more memory than the response size. Deploy the updated proxy and app together.

The Recommand poll itself runs without a database transaction. Each invoice import runs in its own transaction and is acknowledged to Recommand only after it commits. A document that exceeds the limit is logged by its Recommand ID and left unread; the invoices before and after it can still be imported. An import that rolls back removes the backup file it just created. If the import committed but acknowledgement failed, the next poll checks the stored document by its Recommand ID and recipient and acknowledges it without fetching the UBL again. A backup file alone is not proof of a committed import.
