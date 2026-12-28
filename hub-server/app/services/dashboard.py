"""The administrator's dashboard (``GET /system/dashboard``): who is watching what and how, how each
source is doing, and the server's recent warnings and errors.

Everything here is read from what the hub already keeps: the stream registry (``app.services.streams``)
for playback, the ``source`` rows and their ``sync_run`` history for source health, and the
in-memory ring of redacted log records (``app.infra.logging.recent_errors``) for errors. Nothing is
stored for it, and a restart starts the error list afresh.

A stream is listed while the registry counts it (activity in the last 30 seconds). Its ``mode`` is
the playback descriptor's: ``direct`` (the player fetches from the source itself, so the hub sees
only its progress reports), ``proxy`` (passed through this server as it is), ``hls`` (converted to
HLS here, the video copied or encoded) or ``handoff`` (opened in another app: listed for ten
minutes after, since the hub cannot see what happens there). A title that is never named outside
the profile that asked for it (an adult title) is listed without its name or id.

``people`` lists every user, the ones who play nothing too; a person's streams are the ``sessions``
with their ``user_id``. The owner's controls are here as well: stop one stream, stop every stream
of one user, and send a short message to a screen, a person or everyone (``app.services.inbox``).
A stop names the stream by its dashboard id, which names nothing, and is not a ban.
"""

from __future__ import annotations

import hashlib
import logging
from collections.abc import Callable, Iterable
from datetime import datetime, timedelta
from typing import Any

from sqlalchemy import select

from app.domain.entities import SourceType
from app.infra.logging import RecentErrors, recent_errors, redact_text
from app.infra.models import AuthSession, Profile, Source, SyncRun, User, utcnow
from app.services.errors import NotFound
from app.services.network import is_home
from app.services.streams import Delivery, Handoff, StreamRecord

log = logging.getLogger(__name__)

# Runs read per source to count its failures in a row (``sync_run`` keeps 14 days).
RUNS_PER_SOURCE = 20
MESSAGE_MAX = 300
JOBS = ("catalog", "epg")


def _clip(text: str | None, size: int = MESSAGE_MAX) -> str | None:
    if not text:
        return None
    text = redact_text(str(text))
    return text if len(text) <= size else text[: size - 1] + "…"


def _key(*parts: str) -> str:
    """A stable id for a row that names nothing: the auth session id is the device's revocation handle."""
    return hashlib.sha256("\x1f".join(parts).encode()).hexdigest()[:16]


def _source_of(ref: str) -> str | None:
    """The source in a ``lib:<source>:<ext>`` or ``ch:<source>:<ext>`` id."""
    kind, _, rest = ref.partition(":")
    source, sep, _ = rest.partition(":")
    return source if kind in ("lib", "ch") and sep and source else None


def run_health(runs: Iterable[SyncRun]) -> dict[str, Any]:
    """The newest finished run of one job and how many finished runs failed in a row before an ok one.

    ``runs`` newest first. A run still going is skipped: it has no result yet.
    """
    last: SyncRun | None = None
    failures = 0
    counting = True
    for run in runs:
        if run.status == "running" or run.finished_at is None:
            continue
        if last is None:
            last = run
        if counting:
            if run.status == "error":
                failures += 1
            else:
                counting = False
    if last is None:
        return {"status": None, "started_at": None, "finished_at": None, "message": None, "consecutive_failures": 0}
    return {
        "status": last.status,
        "started_at": last.started_at,
        "finished_at": last.finished_at,
        "message": _clip(last.message),
        "consecutive_failures": failures,
    }


class AdminDashboard:
    def __init__(
        self,
        db: Any,
        streams: Any,
        sources: Any,
        sync: Any,
        active: Any,
        home_networks: Callable[[], str],
        errors: RecentErrors = recent_errors,
        *,
        proxy: Any = None,
        inbox: Any = None,
    ) -> None:
        self._db = db
        self._streams = streams
        self._sources = sources
        self._sync = sync
        self._active = active
        # The networks that count as home now, the household's public address included when known.
        self._home_networks = home_networks
        self.errors = errors
        self._proxy = proxy
        self._inbox = inbox

    async def snapshot(self) -> dict[str, Any]:
        records: list[StreamRecord] = self._streams.everyone()
        handoffs: list[Handoff] = self._streams.handoffs()
        rows = {row.id: row for row in await self._sources.list()}
        users: dict[str, str] = {}
        profiles: dict[str, str] = {}
        devices: dict[str, AuthSession] = {}
        user_ids = {r.user_id for r in records} | {h.user_id for h in handoffs}
        profile_ids = {r.profile_id for r in records} | {h.profile_id for h in handoffs}
        session_ids = {r.session_id for r in records} | {h.session_id for h in handoffs}
        runs: dict[tuple[str, str], list[SyncRun]] = {}
        everyone: list[Any] = []
        profile_of: dict[str, str] = {}
        async with self._db.session() as s:
            people_query: Any = select(User.id, User.display_name, User.status, User.last_seen_at)
            everyone = list((await s.execute(people_query)).all())
            owned_query: Any = select(Profile.id, Profile.user_id)
            profile_of = {uid: pid for pid, uid in (await s.execute(owned_query)).all() if uid}
            if user_ids:
                found = await s.execute(select(User.id, User.display_name).where(User.id.in_(user_ids)))
                users = {uid: name for uid, name in found.all()}
            if profile_ids:
                found = await s.execute(select(Profile.id, Profile.name).where(Profile.id.in_(profile_ids)))
                profiles = {pid: name for pid, name in found.all()}
            if session_ids:
                found_sessions = await s.execute(select(AuthSession).where(AuthSession.sid.in_(session_ids)))
                devices = {row.sid: row for row in found_sessions.scalars()}
            for source_id in rows:
                for job in JOBS:
                    found_runs = await s.execute(
                        select(SyncRun)
                        .where(SyncRun.source_id == source_id, SyncRun.job == job)
                        .order_by(SyncRun.id.desc())
                        .limit(RUNS_PER_SOURCE)
                    )
                    runs[(source_id, job)] = list(found_runs.scalars())
        networks = self._home_networks()
        open_screens: dict[str, int] = self._inbox.open_by_user() if self._inbox is not None else {}

        def where(address: str | None, home: bool | None, device: AuthSession | None) -> tuple[str | None, bool | None]:
            if address is None and device is not None:
                address, home = device.ip, None
            if home is None and address:
                home = is_home(address, networks)
            return address, home

        def who(user_id: str, profile_id: str, session_id: str) -> dict[str, Any]:
            device = devices.get(session_id)
            return {
                "user_id": user_id,
                "user_name": users.get(user_id),
                "profile_id": profile_id,
                "profile_name": profiles.get(profile_id),
                "device_kind": device.kind if device is not None else None,
                "device_label": device.label if device is not None else None,
            }

        def source(source_id: str | None) -> dict[str, Any]:
            row = rows.get(source_id or "")
            return {
                "source_id": source_id,
                "source_name": row.name if row is not None else None,
                "source_type": row.type if row is not None else None,
            }

        sessions: list[dict[str, Any]] = []
        for r in records:
            # Every stream the resolver admits says how it is delivered; one without is served as it is.
            delivery = r.delivery or Delivery(mode="direct")
            address, home = where(r.address, r.home, devices.get(r.session_id))
            sessions.append(
                {
                    "id": _key("stream", r.user_id, r.session_id, r.ref),
                    **who(r.user_id, r.profile_id, r.session_id),
                    "client": r.client,
                    "content_id": r.ref if r.title is not None else None,
                    "title": r.title,
                    "kind": r.kind,
                    **source(delivery.source_id or _source_of(r.ref)),
                    "mode": delivery.mode,
                    "video": delivery.video,
                    "video_codec": delivery.codec,
                    "height": delivery.height,
                    "source_height": delivery.source_height,
                    "max_bitrate_kbps": delivery.max_kbps,
                    "handoff_service": None,
                    "address": address,
                    "at_home": home,
                    "started_at": r.since,
                    "idle_s": int(self._streams.last_seen(r)),
                    "can_stop": True,
                }
            )
        for h in handoffs:
            address, home = where(h.address, h.home, devices.get(h.session_id))
            sessions.append(
                {
                    "id": _key("handoff", h.user_id, h.session_id, h.ref),
                    **who(h.user_id, h.profile_id, h.session_id),
                    "client": None,
                    "content_id": h.ref,
                    "title": h.title,
                    "kind": None,
                    **source(None),
                    "mode": "handoff",
                    "video": None,
                    "video_codec": None,
                    "height": None,
                    "source_height": None,
                    "max_bitrate_kbps": None,
                    "handoff_service": h.service,
                    "address": address,
                    "at_home": home,
                    "started_at": h.since,
                    "idle_s": None,
                    # Opened in another app: the hub has no hand on it.
                    "can_stop": False,
                }
            )
        return {
            "generated_at": utcnow(),
            "sessions": sessions,
            "people": [
                {
                    "user_id": uid,
                    "name": name,
                    "profile_id": profile_of.get(uid),
                    "status": status,
                    "last_seen_at": last_seen,
                    "screens_open": open_screens.get(uid, 0),
                }
                for uid, name, status, last_seen in sorted(everyone, key=lambda row: (str(row[1]).casefold(), row[0]))
            ],
            "sources": [
                self._source_health(row, runs)
                for row in sorted(rows.values(), key=lambda row: (row.priority, row.name.casefold()))
                if row.type != SourceType.STREAMING_SERVICE.value
            ],
            "errors": self.errors.snapshot(),
            "errors_dropped": self.errors.dropped,
            "errors_capacity": self.errors.capacity,
        }

    def find_stream(self, stream_id: str) -> StreamRecord | None:
        """The active stream behind a dashboard row's id (``sessions[].id``); a hand-off is none."""
        for record in self._streams.everyone():
            if _key("stream", record.user_id, record.session_id, record.ref) == stream_id:
                found: StreamRecord = record
                return found
        return None

    async def _stop(self, record: StreamRecord) -> None:
        """End one stream: its tokens die first, then its player is told, then its source connection goes."""
        direct = self._streams.stop(record)
        if self._inbox is not None:
            ids = [record.ref, *sorted(record.aliases)]
            self._inbox.note_stop(record.user_id, record.session_id, ids, direct=direct)
        if self._proxy is not None:
            await self._proxy.stop_viewer(record.profile_id, record.session_id, record.ref)

    async def stop_stream(self, stream_id: str) -> int:
        """Stop one stream. The viewer may start it again: this is not a ban."""
        record = self.find_stream(stream_id)
        if record is None:
            raise NotFound("That stream has already ended.", code="stream_not_found")
        await self._stop(record)
        # Who was stopped, never what they were watching.
        log.info("owner stopped stream", extra={"user": record.user_id, "count": 1})
        return 1

    async def _require_user(self, user_id: str) -> None:
        async with self._db.session() as s:
            if await s.get(User, user_id) is None:
                raise NotFound("user not found")

    async def stop_user(self, user_id: str) -> int:
        """Stop every stream one user plays, on every device; how many."""
        await self._require_user(user_id)
        records = [r for r in self._streams.everyone() if r.user_id == user_id]
        for record in records:
            await self._stop(record)
        if records:
            log.info("owner stopped stream", extra={"user": user_id, "count": len(records)})
        return len(records)

    async def send_message(
        self,
        sender_profile_id: str,
        text: str,
        user_id: str | None = None,
        stream_id: str | None = None,
        *,
        sender_session_id: str | None = None,
    ) -> dict[str, Any]:
        """Put a short message on one screen (``stream_id``), on a user's screens, or on everyone's.

        The device it is sent from is not one of the screens.
        """
        session_id: str | None = None
        if stream_id is not None:
            record = self.find_stream(stream_id)
            if record is None:
                raise NotFound("That stream has already ended.", code="stream_not_found")
            # For the person who plays it, not for whoever has that device next.
            session_id, user_id = record.session_id, record.user_id
        elif user_id is not None:
            await self._require_user(user_id)
        async with self._db.session() as s:
            sender = await s.get(Profile, sender_profile_id)
            from_name = sender.name if sender is not None else None
        sent: dict[str, Any] = self._inbox.send(
            text, from_name, user_id=user_id, session_id=session_id, sender_session_id=sender_session_id
        )
        return {"id": sent["id"], "expires_at": sent["expires_at"], "screens": sent["screens"]}

    def _source_health(self, row: Source, runs: dict[tuple[str, str], list[SyncRun]]) -> dict[str, Any]:
        catalog = run_health(runs.get((row.id, "catalog"), []))
        epg = run_health(runs.get((row.id, "epg"), []))
        next_sync: datetime | None = None
        if row.enabled and row.last_sync is not None:
            next_sync = row.last_sync + timedelta(hours=self._sync.refresh_hours(row))
        return {
            "id": row.id,
            "name": row.name,
            "type": row.type,
            "enabled": bool(row.enabled),
            "status": row.status,
            "syncing": self._sync.is_running(row.id),
            "last_sync": row.last_sync,
            "next_sync": next_sync,
            "last_error": _clip(row.last_error),
            "catalog": catalog,
            "epg": epg,
            "consecutive_failures": max(catalog["consecutive_failures"], epg["consecutive_failures"]),
            "connections_in_use": self._active.count(row.id),
            "max_connections": self._sources.max_connections(row),
        }
