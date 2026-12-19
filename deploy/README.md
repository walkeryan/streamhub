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
docker run -d --name streamhub -p 8787:8787 \
  -v "$PWD/config:/config" --tmpfs /transcode \
  -e SECRET_KEY="$(openssl rand -hex 32)" \
  streamhub
```

Health: `docker inspect -f '{{.State.Health.Status}}' streamhub` (checks `GET /api/v1/health` every 30 s).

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
| `METRICS_TOKEN` | none | Turns on `/metrics` for Prometheus, which must send it as a Bearer token. See below. |

Volumes: `/config` (persistent state, back it up) and `/transcode` (scratch, use tmpfs).
Optional device: `/dev/dri` for VA-API. The entrypoint adds the app user to the render node's group automatically.
Port: `8787`.

If the container is started with `--user`, the entrypoint skips ID remapping and runs the command as that user directly.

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
