"""What /metrics reports, read fresh at each scrape: syncs, guide refreshes, recordings and streams.

Read from the database and the stream proxy, so no other part of the hub has to report to it.
"""

from __future__ import annotations

from datetime import datetime, timedelta
from typing import Any

from sqlalchemy import func, select

from app.domain.entities import SourceStatus
from app.infra.metrics import METRICS, Family, Sample, labels
from app.infra.models import Recording, Source, SyncRun, utcnow
from app.infra.settings import APP_VERSION

WINDOW = timedelta(hours=24)
BROKEN = (SourceStatus.ERROR.value, SourceStatus.UNAUTHENTICATED.value)


def _ts(at: datetime | None) -> float:
    return at.timestamp() if at is not None else 0.0


async def collect(c: Any) -> list[Family]:
    now = utcnow()
    since = now - WINDOW
    async with c.db.session() as s:
        sources = (await s.execute(select(Source.id, Source.type, Source.enabled, Source.status))).all()
        last_ids = (
            (
                await s.execute(
                    select(func.max(SyncRun.id))
                    .where(SyncRun.finished_at.is_not(None))
                    .group_by(SyncRun.source_id, SyncRun.job)
                )
            )
            .scalars()
            .all()
        )
        last = (
            (
                await s.execute(select(SyncRun.source_id, SyncRun.job, SyncRun.status).where(SyncRun.id.in_(last_ids)))
            ).all()
            if last_ids
            else []
        )
        ok_at = (
            await s.execute(
                select(SyncRun.source_id, SyncRun.job, func.max(SyncRun.finished_at))
                .where(SyncRun.status == "ok")
                .group_by(SyncRun.source_id, SyncRun.job)
            )
        ).all()
        failures = (
            await s.execute(
                select(SyncRun.source_id, SyncRun.job, func.count())
                .where(SyncRun.status == "error", SyncRun.finished_at >= since)
                .group_by(SyncRun.source_id, SyncRun.job)
            )
        ).all()
        running = (await s.execute(select(func.count()).where(SyncRun.status == "running"))).scalar_one()
        by_state = (await s.execute(select(Recording.state, func.count()).group_by(Recording.state))).all()
        failed_recent = (
            await s.execute(
                select(func.count()).where(
                    Recording.state == "failed", Recording.ends_at >= since, Recording.ends_at <= now
                )
            )
        ).scalar_one()

    def key(source_id: str | None, job: str) -> tuple[tuple[str, str], ...]:
        return labels(source=source_id or "", job=job)

    stats = c.proxy.stats
    upstreams: dict[str, int] = stats.get("shared_upstreams", {})
    families = [
        Family("streamhub_up", "gauge", "1 while the hub answers.", (Sample("streamhub_up", 1),)),
        Family(
            "streamhub_build_info",
            "gauge",
            "The running version.",
            (Sample("streamhub_build_info", 1, labels(version=APP_VERSION)),),
        ),
        Family(
            "streamhub_process_start_time_seconds",
            "gauge",
            "When the hub started, as a Unix time.",
            (Sample("streamhub_process_start_time_seconds", METRICS.started_at),),
        ),
        Family(
            "streamhub_source_enabled",
            "gauge",
            "1 for each source that is on, 0 for one that is off.",
            tuple(
                Sample("streamhub_source_enabled", int(on), labels(source=sid, type=kind))
                for sid, kind, on, _ in sources
            ),
        ),
        Family(
            "streamhub_source_error",
            "gauge",
            "1 when a source is in error, or its sign-in no longer works.",
            tuple(
                Sample("streamhub_source_error", int(status in BROKEN), labels(source=sid, type=kind))
                for sid, kind, _, status in sources
            ),
        ),
        Family(
            "streamhub_sync_last_ok",
            "gauge",
            "1 when the last finished run of a job (catalog, epg, cleanup) succeeded, 0 when it failed.",
            tuple(Sample("streamhub_sync_last_ok", int(status == "ok"), key(sid, job)) for sid, job, status in last),
        ),
        Family(
            "streamhub_sync_last_success_timestamp_seconds",
            "gauge",
            "When a job last succeeded, as a Unix time.",
            tuple(
                Sample("streamhub_sync_last_success_timestamp_seconds", _ts(at), key(sid, job))
                for sid, job, at in ok_at
            ),
        ),
        Family(
            "streamhub_sync_failures_24h",
            "gauge",
            "Failed runs of a job in the last 24 hours.",
            tuple(Sample("streamhub_sync_failures_24h", n, key(sid, job)) for sid, job, n in failures),
        ),
        Family(
            "streamhub_sync_running", "gauge", "Sync jobs running now.", (Sample("streamhub_sync_running", running),)
        ),
        Family(
            "streamhub_recordings",
            "gauge",
            "Recordings by state.",
            tuple(Sample("streamhub_recordings", n, labels(state=state)) for state, n in sorted(by_state)),
        ),
        Family(
            "streamhub_recordings_failed_24h",
            "gauge",
            "Recordings that failed among those that ended in the last 24 hours.",
            (Sample("streamhub_recordings_failed_24h", failed_recent),),
        ),
        Family(
            "streamhub_streams_shared_upstreams",
            "gauge",
            "Live upstream connections shared between viewers.",
            (Sample("streamhub_streams_shared_upstreams", len(upstreams)),),
        ),
        Family(
            "streamhub_streams_viewers",
            "gauge",
            "Viewers on shared live upstreams.",
            (Sample("streamhub_streams_viewers", sum(upstreams.values())),),
        ),
        Family(
            "streamhub_streams_hls_sessions",
            "gauge",
            "HLS sessions the hub is producing.",
            (Sample("streamhub_streams_hls_sessions", int(stats.get("hls_sessions", 0))),),
        ),
    ]
    return [*families, *METRICS.families()]
