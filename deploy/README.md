# StreamHub deployment

Files in this directory:

| File | Purpose |
| --- | --- |
| `Dockerfile` | Multi-stage image: builds `web-app` with Node 22, runs `hub-server` on Python 3.12 with ffmpeg and VA-API. |
| `entrypoint.sh` | Maps `PUID`/`PGID`, grants `/dev/dri` access, fixes `/config` ownership, sets `TZ`, then drops privileges with `gosu`. |
| `Dockerfile.dockerignore` | Build-context exclusions (BuildKit reads it next to the Dockerfile). |
| `docker-compose.yml` | Single-service compose file. |
| `unraid-template.xml` | Unraid Community Applications template. |

## Build

Run from the repository root. The build context must be the root because the image needs `hub-server/`, `web-app/`, `design/` and `contracts/`.

```bash
docker build -f deploy/Dockerfile -t streamhub .
```

Run the image:

```bash
docker run -d --name streamhub -p 8787:8787 -p 8788:8788 \
  -v "$PWD/config:/config" --tmpfs /transcode \
  -e SECRET_KEY="$(openssl rand -hex 32)" \
  streamhub
```

Health: `docker inspect -f '{{.State.Health.Status}}' streamhub` (checks `GET /api/v1/ready` every 30 s; it answers 503 when the database or the `/config` or `/transcode` folders stop working, and Unraid shows the container as unhealthy). `GET /api/v1/health` still answers 200 with a `degraded` status for people reading it.

Publish (CI does this on pushes to `main` and on version tags):

```bash
docker build -f deploy/Dockerfile -t ghcr.io/walkeryan/streamhub:latest .
docker push ghcr.io/walkeryan/streamhub:latest
```

## Runtime configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `PUID` / `PGID` | `1000` / `1000` | Numeric IDs the app runs as. Unraid usually uses `99` / `100`. |
| `TZ` | `Etc/UTC` | Applied at start, for example `America/New_York`. |
| `SECRET_KEY` | none | Required. Signs tokens and encrypts source credentials. |
| `TMDB_API_KEY` | none | Optional. Can also be set in the UI. |
| `ADMIN_PASSWORD` | none | Optional. Otherwise set on first run. |
| `FORWARDED_ALLOW_IPS` | `127.0.0.1` | Proxies allowed to set `X-Forwarded-*`: addresses, subnets, or the name of a proxy container on the same Docker network. |
| `XAI_API_KEY` | none | Optional. Generated helmet art for football matchup cards (about 6 cents per image). See `docs/SPORTS_MATCHUP_CARDS.md`. |
| `MATCHUP_ART_DAILY_LIMIT` | `100` | Matchup art requests per UTC day. |
| `SPORTS_FACTS_ENABLED` | `true` | `false` stops the public scoreboard lookups behind the matchup cards. |
| `HTTPS_ENABLED` | `true` | The pinned HTTPS home route on `HTTPS_PORT` (default `8788`). See `docs/DEPLOYING-THE-UNIFIED-HUB.md`. |
| `LOOP_STALL_WARN_S` | `1.0` | The server logs `event loop blocked ... in <file:line>` when one piece of work holds it longer than this. `GET /api/v1/system/loop` (admin) shows recent lag and the last stall. |
| `BACKUP_ENABLED` | `true` | Daily checked backups of the database and `secret.key`, plus one before every schema upgrade. |
| `BACKUP_DIR` | `/config/backups` | Where backups go. Copy this folder off the box (the `ops/` sidecar can). |
| `BACKUP_KEEP` / `BACKUP_KEEP_PRE_MIGRATE` | `7` / `3` | Daily and manual backups kept, and pre-upgrade backups kept, separately. |
| `BACKUP_HOUR_UTC` | `4` | Hour of the daily backup. |
| `ALERT_WEBHOOK_URL` | none | Optional. Posted `{"text": "..."}` when a backup fails. Works with Slack, Discord (`/slack` suffix), ntfy and most chat webhooks. |
| `METRICS_TOKEN` | none | Turns on `/metrics` for Prometheus, which must send it as a Bearer token. See below. |

Volumes: `/config` (persistent state, back it up) and `/transcode` (scratch, use tmpfs).
Optional device: `/dev/dri` for VA-API. The entrypoint adds the app user to the render node's group automatically.
Ports: `8787` (HTTP) and `8788` (HTTPS home route, self-signed certificate pinned by the TV app; LAN only).

If the container is started with `--user`, the entrypoint skips ID remapping and runs the command as that user directly.

## Backups and rollback

StreamHub writes a checked copy of its database (SQLite `VACUUM INTO`, then `PRAGMA integrity_check`)
together with `secret.key` into `BACKUP_DIR` every day, and again before it upgrades the database
schema. If that pre-upgrade backup fails, the upgrade is not run and the container does not start,
so a bad release never touches your data. `GET /api/v1/system/backups` lists them and
`POST /api/v1/system/backups` makes one now (admin only).

Each backup is a folder with `streamhub.db`, `secret.key` and `manifest.json` (app version, schema
revision, SHA-256). Keep `secret.key` with the database: without it the saved source passwords
cannot be read.

To roll back a bad release:

1. Stop the container.
2. Pin the previous image instead of `latest`: a version tag such as `ghcr.io/walkeryan/streamhub:1.4.0`,
   or the commit tag `ghcr.io/walkeryan/streamhub:sha-<short sha>`.
3. If the bad release upgraded the schema, restore its `pre-migrate` backup:

   ```bash
   docker run --rm -v /mnt/user/appdata/streamhub:/config ghcr.io/walkeryan/streamhub:<tag> \
     python -m app.services.backups list
   docker run --rm -v /mnt/user/appdata/streamhub:/config ghcr.io/walkeryan/streamhub:<tag> \
     python -m app.services.backups restore <backup folder name>
   ```

   The restore checks the backup's integrity and checksum first, and moves the current database and
   key aside as `*.before-restore-<time>` rather than deleting them.
4. Start the container.

## Metrics and alerts

Set `METRICS_TOKEN` to a long random string (for example `openssl rand -hex 32`) and `/metrics` answers in the Prometheus text format. Without it, `/metrics` is off.

```yaml
# prometheus.yml
rule_files:
  - streamhub-alerts.yml
scrape_configs:
  - job_name: streamhub
    metrics_path: /metrics
    authorization:
      credentials: <the METRICS_TOKEN>
    static_configs:
      - targets: ["streamhub:8787"]
```

`deploy/prometheus/streamhub-alerts.yml` alerts when the hub stops answering or keeps restarting, a source's sync or guide refresh keeps failing or goes stale, a recording fails, or a source keeps failing to open streams. Route them with Alertmanager to wherever you want to hear about them.

What it reports: sync and guide refresh results per source, recordings by state and failures in the last day, open streams, failed stream opens per source, and the hub's version and start time. Labels hold source ids and fixed words, never titles or addresses.

## Verification

- `hadolint deploy/Dockerfile` is clean (DL3008 for unpinned apt packages is suppressed inline with a reason).
- `docker compose -f deploy/docker-compose.yml config` validates with `SECRET_KEY` set.
- `unraid-template.xml` is well-formed XML.
