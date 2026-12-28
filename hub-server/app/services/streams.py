"""Who is streaming what, and the check every ``/stream/{token}`` request passes.

``StreamRegistry`` keeps one record per (user, signed-in device, title) from the moment playback
is resolved. A record is *active* while it is younger than ``RECENT_S`` or showed activity in the
last ``RECENT_S``: a playlist, segment or bytes served through the proxy, or a progress report from
the player (the only sign of life of a stream the client plays straight from its source). The
user's ``max_streams`` limit counts active records, ``SessionsService.now_playing`` lists them.

Each record also says how the stream reaches its player (``Delivery``: direct from the source,
through the proxy, converted to HLS, with the video copied or encoded) and from which address it
was asked for, for the administrator's dashboard. A hand-off to another app is no stream: it is
only remembered for a few minutes (``handoffs``) and never counts against a limit.

A device plays one thing at a time, and players ask for the next title before they report the
previous one stopped. So a resolve is only refused for streams on the user's *other* devices; on
the same device the new stream takes the place of the oldest one when the limit would be exceeded,
and the replaced stream's grant stops being served. Two panes of a multiview are two streams.

The owner can stop one stream (``stop``). Its record goes, and tokens issued before the stop are
refused with ``stream_stopped`` for as long as they live; the same title is refused on that device
for ``STOP_HOLD_S`` so that a player's own retry does not start it again. It is not a ban.

``GrantGuard`` re-validates the viewer behind a grant: session not revoked, user active, user
version current (``AuthService.validate``). A positive answer is reused for ``VALID_TTL_S``, so a
revocation or suspension cuts a running stream within that time plus one segment or one second of
passthrough. What the routes need to know about that viewer (may they be served away from home,
are they under a rating ceiling) is remembered with the answer, so no request asks twice.
"""

from __future__ import annotations

import logging
import time
from collections import deque
from collections.abc import AsyncIterator, Callable, Iterator
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any

from sqlalchemy import select

from app.infra.metrics import METRICS
from app.infra.models import Profile, utcnow
from app.proxy.stream_proxy import UpstreamRefused
from app.services.content_policy import restricts
from app.services.errors import BadGateway, Conflict, Forbidden, ServiceError, Unauthorized

log = logging.getLogger(__name__)

RECENT_S = 30.0
# A record nobody touched for this long is dropped; its grant re-creates it if it comes back.
FORGET_S = 600.0
# After the owner stops a stream, the same title is refused on that device for this long, so a
# player's automatic retry does not start it again. After it the viewer may start it again.
STOP_HOLD_S = 10.0
# How long a stop is remembered: as long as a stream token lives (the container sets it from the settings).
STOPPED_KEEP_S = 6 * 3600.0
OWNER_STOPPED = "The owner stopped this stream."
# A direct stream the owner stopped is not listed for this long: its player learns of the stop from
# its inbox, within about ten seconds. A progress report after that means it still plays.
DIRECT_STOP_GRACE_S = 20.0
VALID_TTL_S = 3.0
GUARD_INTERVAL_S = 1.0
MAX_VALID = 4096
# Hand-offs to another app are listed this long after they were opened, and at most this many.
HANDOFF_SHOWN_S = 600.0
MAX_HANDOFFS = 50

# How a source turns away one connection too many: forbidden, throttled, unavailable, or it just
# hangs up (None). ffmpeg names 429 and 5xx only by their class on some versions.
LIMIT_REFUSALS = {None, "403", "429", "503", "4XX", "5XX"}

Key = tuple[str, str, str]  # user id, auth session id, content ref

# Streams one resolve asks for at once: 2 while the panes of a multiview are being resolved.
_slots: ContextVar[int] = ContextVar("stream_slots", default=1)
# The id the client asked to play; its progress reports name that, not what it resolved to.
requested_ref: ContextVar[str | None] = ContextVar("requested_ref", default=None)


def is_recording(grant: Any) -> bool:
    """A grant for a finished recording (``rec:<id>``): a file of this server's, not a source's stream."""
    return grant.kind == "recording" and str(grant.content_ref or "").startswith("rec:")


@contextmanager
def panes(count: int) -> Iterator[None]:
    """Resolve ``count`` streams that play side by side on one device."""
    token = _slots.set(count)
    try:
        yield
    finally:
        _slots.reset(token)


async def source_busy(
    c: Any, source_id: str, profile_id: str, message: str = "Source connection limit is occupied."
) -> Conflict:
    """``source_busy`` for the profile that was turned away, naming who holds the source's connections.

    ``active`` lists the streams this server is running on the source: the profile's name, what it
    is watching and since when. A title the refused profile may not open itself is left unnamed.
    ``c`` is the container, or anything with its ``db``, ``proxy``, ``sources`` and ``content_policy``.
    """
    source = await c.sources.get(source_id)
    viewers = c.proxy.active_viewers(source_id)
    names: dict[str, str] = {}
    if viewers:
        async with c.db.session() as session:
            wanted = {v.profile_id for v in viewers}
            rows = (await session.execute(select(Profile).where(Profile.id.in_(wanted)))).scalars()
            names = {row.id: row.name for row in rows}
    active = []
    for viewer in viewers:
        named = viewer.title is not None
        if named and viewer.ref and viewer.profile_id != profile_id:
            try:
                await c.content_policy.require(profile_id, viewer.ref)
            except ServiceError:
                named = False
        active.append(
            {
                "profile_name": names.get(viewer.profile_id),
                "title": viewer.title if named else None,
                "kind": viewer.kind if named else None,
                "since": viewer.since.isoformat(),
            }
        )
    limit = c.sources.max_connections(source)
    return Conflict(message, code="source_busy", extra={"active": active, "limit": limit})


async def open_failed(
    c: Any, source_id: str, profile_id: str, exc: Exception, maximum: int | None, message: str
) -> ServiceError:
    """The error for an upstream that did not open: ``source_busy`` when the source's limit explains it."""
    if (
        isinstance(exc, UpstreamRefused)
        and exc.status in LIMIT_REFUSALS
        and c.proxy.refused_at_limit(source_id, maximum)
    ):
        METRICS.inc("streamhub_stream_open_failures_total", source=source_id, reason="busy")
        return await source_busy(c, source_id, profile_id, "The source refused another connection.")
    METRICS.inc("streamhub_stream_open_failures_total", source=source_id, reason="upstream")
    # Why the 502: the error's kind and the source's HTTP status only (its text can hold an address).
    status = exc.status if isinstance(exc, UpstreamRefused) else None
    log.info("stream did not open", extra={"err": type(exc).__name__, "upstream_status": status, "source": source_id})
    return BadGateway(message)


@dataclass(frozen=True, slots=True)
class Delivery:
    """How one stream reaches its player: the descriptor's ``mode`` and, for HLS, what is done to the video.

    ``video`` is ``copy`` (remuxed as it is), ``transcode`` (encoded by this server) or ``canvas``
    (drawn for the canvas player); None for a stream served as it is. ``height`` and ``max_kbps``
    say what an encode is held to, where known; ``source_height`` is the file's own height.
    ``live_transcode``: a live channel the source asks this server to encode (``transcode_hw``).
    """

    mode: str
    video: str | None = None
    codec: str | None = None
    source_height: int | None = None
    height: int | None = None
    max_kbps: int | None = None
    live_transcode: bool = False
    source_id: str | None = None

    @classmethod
    def plan(
        cls,
        mode: str,
        *,
        video: str | None = None,
        codec: str | None = None,
        source_height: int | None = None,
        max_height: int | None = None,
        max_kbps: int | None = None,
        hevc: str | None = None,
        live_transcode: bool = False,
        source_id: str | None = None,
    ) -> Delivery:
        """From what the resolver planned (a ``WebVod`` or a grant's fields).

        HLS with no plan for the video is a live channel remuxed as it is (``copy``), unless the
        source has this server encode it (``live_transcode``).
        """
        if live_transcode:
            video = video or "transcode"
        elif mode == "hls" and not video:
            video = "copy"
        if video == "transcode":
            codec = "hevc" if hevc else "h264"
        elif video == "canvas":
            codec = None
        encoded = video in ("transcode", "canvas")
        height: int | None = None
        if video == "copy":
            height = source_height
        elif encoded:
            height = min(max_height, source_height) if max_height and source_height else max_height or source_height
        return cls(
            mode=mode,
            video=video or None,
            codec=codec if video else None,
            source_height=source_height,
            height=height,
            max_kbps=max_kbps if encoded else None,
            live_transcode=live_transcode,
            source_id=source_id or None,
        )

    @classmethod
    def of_grant(cls, grant: Any) -> Delivery:
        """From a ``StreamGrant``: what a stream served through this server was issued as."""
        mode = str(getattr(grant, "mode", "") or "proxy")
        canvas = bool(getattr(grant, "canvas", False))
        video = getattr(grant, "vod_video", None) or ("canvas" if canvas else None)
        return cls.plan(
            mode,
            video=video,
            codec=getattr(grant, "vod_codec", None),
            source_height=getattr(grant, "vod_height", None),
            max_height=getattr(grant, "max_height", None),
            max_kbps=getattr(grant, "max_kbps", None),
            hevc=getattr(grant, "hevc", None),
            live_transcode=bool(getattr(grant, "transcode", False)) and mode == "hls" and video is None,
            source_id=str(getattr(grant, "source_id", "") or "") or None,
        )


@dataclass(slots=True)
class Handoff:
    """A title opened in another app: the hub sees the start and nothing after it."""

    user_id: str
    profile_id: str
    session_id: str
    ref: str
    title: str | None
    service: str | None
    address: str | None
    home: bool
    since: datetime
    at: float


@dataclass(slots=True)
class StreamRecord:
    user_id: str
    profile_id: str
    session_id: str
    ref: str
    title: str | None  # absent for adult titles, as in the grant
    kind: str | None
    client: str | None
    since: datetime
    started: float
    seen: float
    aliases: set[str] = field(default_factory=set)
    # A newer stream on the same device took this one's place under the user's limit.
    replaced: bool = False
    # From an IPTV source (Xtream, M3U): counted again under the user's ``max_iptv_streams``.
    iptv: bool = False
    # How it is delivered (see ``Delivery``); None until the resolver or a grant says.
    delivery: Delivery | None = None
    # The client address playback was asked from and whether that is the home network
    # (``note_address``), when the router recorded them.
    address: str | None = None
    home: bool | None = None
    # When the owner stopped it, for a stream the hub cannot cut (``StreamRegistry.stop``).
    stopping: float | None = None

    @property
    def key(self) -> Key:
        return (self.user_id, self.session_id, self.ref)


class StreamRegistry:
    def __init__(
        self,
        db: Any = None,
        *,
        clock: Callable[[], float] = time.monotonic,
        wall: Callable[[], float] = time.time,
        stopped_keep_s: float = STOPPED_KEEP_S,
    ) -> None:
        self._db = db
        self.clock = clock
        # The wall clock: stops are compared with the issue time inside a stream token.
        self.wall = wall
        self.stopped_keep_s = stopped_keep_s
        # Streams the owner stopped: (user, device, title) -> when, in wall-clock milliseconds.
        self._stopped: dict[Key, int] = {}
        self._records: dict[Key, StreamRecord] = {}
        # Streams that are not playback, by user id: recordings holding a source connection of their own.
        self.external: list[Callable[[str], list[StreamRecord]]] = []
        # Told the content ref of every stream resolved (background analysis gives way to it).
        self.on_admit: list[Callable[[str], None]] = []
        # Told the user, the device and the ids of every stream resolved: a stop notice that
        # device has not taken yet is about the stream before it (``DeviceInbox.forget_stops``).
        self.on_start: list[Callable[[str, str, set[str]], None]] = []
        # Sources seen to be IPTV, so a grant that comes back after its record was forgotten is
        # counted as IPTV again (``touch``).
        self._iptv_sources: set[str] = set()
        self._handoffs: deque[Handoff] = deque(maxlen=MAX_HANDOFFS)

    def _live(self, record: StreamRecord, now: float) -> bool:
        if record.replaced or record.stopping is not None:
            return False
        return now - record.started < RECENT_S or now - record.seen < RECENT_S

    def _prune(self, now: float) -> None:
        if len(self._records) > 256:
            self._records = {k: r for k, r in self._records.items() if now - max(r.started, r.seen) < FORGET_S}

    def source_active(self, source_id: str) -> bool:
        """Anyone is playing something of this source now, through the hub or straight from it."""
        now = self.clock()
        prefixes = (f"lib:{source_id}:", f"ch:{source_id}:")
        return any(
            self._live(r, now) and any(ref.startswith(prefixes) for ref in (r.ref, *r.aliases))
            for r in self._records.values()
        )

    def active(self, user_id: str) -> list[StreamRecord]:
        """The user's streams with recent activity, longest-running first."""
        now = self.clock()
        found = [r for r in self._records.values() if r.user_id == user_id and self._live(r, now)]
        for source in self.external:
            found += source(user_id)
        return sorted(found, key=lambda r: r.since)

    async def conflict(self, active: list[StreamRecord], limit: int) -> Conflict:
        """``user_stream_limit``, naming what is already playing in the shape ``source_busy`` uses."""
        names: dict[str, str] = {}
        if self._db is not None and active:
            async with self._db.session() as s:
                wanted = {r.profile_id for r in active}
                rows = await s.execute(select(Profile.id, Profile.name).where(Profile.id.in_(wanted)))
                names = {pid: name for pid, name in rows.all()}
        return self._conflict(active, limit, names)

    @staticmethod
    def _conflict(active: list[StreamRecord], limit: int, names: dict[str, str]) -> Conflict:
        listed = [
            {"profile_name": names.get(r.profile_id), "title": r.title, "kind": r.kind, "since": r.since.isoformat()}
            for r in active
        ]
        plural = "stream" if limit == 1 else "streams"
        return Conflict(
            f"This account can play {limit} {plural} at a time. Stop another one first.",
            code="user_stream_limit",
            extra={"active": listed, "limit": limit},
        )

    async def iptv_conflict(self, active: list[StreamRecord], limit: int) -> Conflict:
        """``user_iptv_limit``: the shape of ``user_stream_limit``, for the user's IPTV allowance."""
        names: dict[str, str] = {}
        if self._db is not None and active:
            async with self._db.session() as s:
                wanted = {r.profile_id for r in active}
                rows = await s.execute(select(Profile.id, Profile.name).where(Profile.id.in_(wanted)))
                names = {pid: name for pid, name in rows.all()}
        return self._iptv_conflict(active, limit, names)

    @staticmethod
    def _iptv_conflict(active: list[StreamRecord], limit: int, names: dict[str, str]) -> Conflict:
        listed = [
            {"profile_name": names.get(r.profile_id), "title": r.title, "kind": r.kind, "since": r.since.isoformat()}
            for r in active
        ]
        playing = ", ".join(r.title for r in active if r.title)
        plural = "stream" if limit == 1 else "streams"
        message = f"You're using all {limit} of your live TV {plural}"
        message += f": {playing}." if playing else "."
        return Conflict(
            message + " Stop one first.", code="user_iptv_limit", extra={"active": listed, "limit": limit, "iptv": True}
        )

    def iptv_elsewhere(self, user_id: str, session_id: str) -> list[StreamRecord]:
        """The user's active IPTV streams on their other devices."""
        return [r for r in self.active(user_id) if r.iptv and r.session_id != session_id]

    async def require_iptv(self, user_id: str, session_id: str, limits: Any) -> None:
        """403 ``iptv_disabled`` or 409 ``user_iptv_limit`` before an IPTV stream is resolved.

        As with ``require_slot``, only the user's other devices count: on this device the new stream
        takes the place of the one it was playing.
        """
        if limits is None or not user_id:
            return
        if not limits.iptv:
            raise Forbidden("Live TV isn't enabled for your account.", code="iptv_disabled")
        cap = limits.max_iptv_streams
        if cap:
            elsewhere = self.iptv_elsewhere(user_id, session_id)
            if len(elsewhere) + _slots.get() > cap:
                raise await self.iptv_conflict(elsewhere, cap)

    async def require_slot(self, user_id: str, session_id: str, limit: int | None, *, slots: int = 1) -> None:
        """409 when the user's other devices already use every stream the limit allows."""
        if not limit or not user_id:
            return
        elsewhere = [r for r in self.active(user_id) if r.session_id != session_id]
        if len(elsewhere) + max(slots, _slots.get()) > limit:
            raise await self.conflict(elsewhere, limit)

    def admit(
        self,
        user_id: str,
        profile_id: str,
        session_id: str,
        ref: str,
        *,
        title: str | None,
        kind: str | None,
        client: str | None,
        limit: int | None,
        iptv: bool = False,
        source_id: str | None = None,
        iptv_limit: int | None = None,
        delivery: Delivery | None = None,
    ) -> StreamRecord:
        """Record a resolved stream. Resolving the same title on the same device again is the same stream."""
        now = self.clock()
        self._prune(now)
        key = (user_id, session_id, ref)
        others = [r for r in self.active(user_id) if r.key != key]
        slots = _slots.get()
        if limit:
            elsewhere = [r for r in others if r.session_id != session_id]
            if len(elsewhere) + slots > limit:  # lost a race since ``require_slot``
                raise self._conflict(elsewhere, limit, {})
        if iptv and iptv_limit:
            elsewhere = [r for r in others if r.iptv and r.session_id != session_id]
            if len(elsewhere) + slots > iptv_limit:  # lost a race since ``require_iptv``
                raise self._iptv_conflict(elsewhere, iptv_limit, {})
        if iptv and source_id:
            self._iptv_sources.add(source_id)
        record = self._records.get(key)
        if record is None or not self._live(record, now):
            record = StreamRecord(user_id, profile_id, session_id, ref, title, kind, client, utcnow(), now, now)
            self._records[key] = record
        record.title, record.kind, record.client, record.seen = title, kind, client, now
        record.iptv = iptv
        if delivery is not None:
            record.delivery = delivery
        alias = requested_ref.get()
        if alias and alias != ref:
            record.aliases.add(alias)
        for listener in list(self.on_admit):
            try:
                listener(ref)
            except Exception:  # a listener never fails a playback
                pass
        for started in list(self.on_start):
            try:
                started(user_id, session_id, {ref, *record.aliases})
            except Exception:  # nor does this one
                pass
        if limit and slots == 1:
            # What this device was playing before gives way, oldest first.
            here = [r for r in others if r.session_id == session_id and r.key in self._records]
            for old in here[: max(0, len(others) + 1 - limit)]:
                old.replaced = True
        if iptv and iptv_limit and slots == 1:
            # The same for the IPTV allowance: this device's older IPTV stream gives way.
            mine = [r for r in self.active(user_id) if r.iptv and r.key != key]
            here = [r for r in mine if r.session_id == session_id and r.key in self._records]
            for old in here[: max(0, len(mine) + 1 - iptv_limit)]:
                old.replaced = True
        return record

    def touch(
        self, user_id: str, grant: Any, limit: int | None, iptv_limit: int | None = None
    ) -> tuple[list[StreamRecord], bool] | None:
        """Note activity on a grant's stream. Returns what blocks it when it may not (re)start, else None.

        The flag is True when the IPTV allowance blocks it rather than the stream limit.

        A stream that went quiet (paused, or replaced on its device) gave its place up; it only
        comes back while the user is under the limit, and an IPTV stream only while they are also
        under their IPTV allowance.
        """
        now = self.clock()
        key = (user_id, str(grant.session_id or ""), str(grant.content_ref or ""))
        record = self._records.get(key)
        if record is not None and self._live(record, now):
            record.seen = now
            if record.delivery is None:
                record.delivery = Delivery.of_grant(grant)
            return None
        iptv = record.iptv if record is not None else self.is_iptv(grant)
        others = [r for r in self.active(user_id) if r.key != key]
        if limit and len(others) >= limit:
            return others, False
        if iptv and iptv_limit:
            mine = [r for r in others if r.iptv]
            if len(mine) >= iptv_limit:
                return mine, True
        if record is None:
            record = StreamRecord(
                user_id, grant.profile_id, key[1], key[2], grant.title, grant.kind, grant.client, utcnow(), now, now
            )
            record.iptv = iptv
            self._records[key] = record
        if record.delivery is None:
            record.delivery = Delivery.of_grant(grant)
        record.replaced, record.stopping, record.seen = False, None, now
        return None

    def is_iptv(self, grant: Any) -> bool:
        return str(getattr(grant, "source_id", "") or "") in self._iptv_sources

    def _named(self, user_id: str, session_id: str, ref: str) -> list[StreamRecord]:
        return [
            r
            for r in self._records.values()
            if r.user_id == user_id and r.session_id == session_id and (r.ref == ref or ref in r.aliases)
        ]

    def heartbeat(self, user_id: str, session_id: str, ref: str) -> None:
        """A player reported progress: its stream is alive even when no bytes pass through this server."""
        now = self.clock()
        for record in self._named(user_id, session_id, ref):
            if record.stopping is not None:
                if now - record.stopping < DIRECT_STOP_GRACE_S:
                    continue  # its player has not had the time to learn of the stop yet
                # It did not obey: it still plays, so it is listed again and can be stopped again.
                record.stopping = None
            if not record.replaced:
                record.seen = now

    def release(self, user_id: str, session_id: str, ref: str) -> None:
        """The player stopped: the stream no longer counts."""
        for record in self._named(user_id, session_id, ref):
            self._records.pop(record.key, None)

    def stop(self, record: StreamRecord) -> bool:
        """The owner stopped this one stream: it no longer counts, and its tokens stop being served.

        Kept in memory only, so a restart forgets it. Not a ban: a stream started after the stop
        (and after ``STOP_HOLD_S``) plays.

        True for a direct stream. The hub serves no bytes of it, so it only ends when its player
        obeys. Its record is kept, unlisted: if the player still reports progress after
        ``DIRECT_STOP_GRACE_S`` the stream is listed again (``heartbeat``).
        """
        at = int(self.wall() * 1000)
        oldest = at - int(self.stopped_keep_s * 1000)
        self._stopped = {key: when for key, when in self._stopped.items() if when >= oldest}
        for ref in (record.ref, *record.aliases):
            self._stopped[(record.user_id, record.session_id, ref)] = at
        if record.delivery is None or record.delivery.mode == "direct":
            record.stopping = self.clock()
            return True
        self._records.pop(record.key, None)
        return False

    def _stopped_at(self, user_id: str, session_id: str, ref: str) -> int | None:
        at = self._stopped.get((user_id, session_id, ref))
        if at is not None and self.wall() * 1000 - at > self.stopped_keep_s * 1000:
            del self._stopped[(user_id, session_id, ref)]
            return None
        return at

    def stopped(self, user_id: str, grant: Any) -> bool:
        """The grant is for a stream the owner stopped after the grant's token was issued."""
        if not self._stopped:
            return False
        at = self._stopped_at(user_id, str(grant.session_id or ""), str(grant.content_ref or ""))
        if at is None:
            return False
        issued = getattr(grant, "issued_ms", None)
        return issued is None or issued <= at

    def held(self, user_id: str, session_id: str, ref: str) -> bool:
        """The owner stopped this title on this device less than ``STOP_HOLD_S`` ago."""
        if not self._stopped:
            return False
        at = self._stopped_at(user_id, session_id, ref)
        return at is not None and self.wall() * 1000 - at < STOP_HOLD_S * 1000

    def clear_served(self) -> None:
        """Every stream this server serves was stopped ("Stop all streams"): none of them counts any more.

        A stream played straight from its source was not stopped (the server cannot), so it stays
        counted. One that comes back is counted again when it is resolved or asked for.
        """
        self._records = {
            key: record
            for key, record in self._records.items()
            if record.delivery is not None and record.delivery.mode not in ("hls", "proxy")
        }

    def note_address(self, user_id: str, session_id: str, ref: str, address: str | None, home: bool) -> None:
        """Where a stream was just resolved from (the playback router knows it, the resolver not)."""
        for record in self._named(user_id, session_id, ref):
            record.address, record.home = address, home

    def note_handoff(
        self,
        user_id: str,
        profile_id: str,
        session_id: str,
        ref: str,
        *,
        title: str | None,
        service: str | None,
        address: str | None,
        home: bool,
    ) -> None:
        """A title was opened in another app. Listed for ``HANDOFF_SHOWN_S``; never a stream, never limited."""
        now = self.clock()
        same = (user_id, session_id, ref)
        kept = [h for h in self._handoffs if (h.user_id, h.session_id, h.ref) != same]
        self._handoffs.clear()
        self._handoffs.extend(kept)
        handoff = Handoff(user_id, profile_id, session_id, ref, title, service, address, home, utcnow(), now)
        self._handoffs.append(handoff)

    def handoffs(self) -> list[Handoff]:
        """Hand-offs opened in the last ``HANDOFF_SHOWN_S``, oldest first."""
        now = self.clock()
        return [h for h in self._handoffs if now - h.at < HANDOFF_SHOWN_S]

    def everyone(self) -> list[StreamRecord]:
        """Every user's playback streams with recent activity, longest-running first (recordings left out)."""
        now = self.clock()
        return sorted((r for r in self._records.values() if self._live(r, now)), key=lambda r: r.since)

    def last_seen(self, record: StreamRecord) -> float:
        """Seconds since the stream last showed activity."""
        return max(0.0, self.clock() - record.seen)

    def now_playing(self, user_id: str) -> list[dict[str, Any]]:
        return [
            {"id": r.ref, "title": r.title, "kind": r.kind, "since": r.since, "client": r.client}
            for r in self.active(user_id)
        ]


@dataclass(frozen=True, slots=True)
class Validated:
    """A viewer the guard validated, as of ``at``. Any change to these moves the user's version."""

    at: float
    user_id: str
    max_streams: int | None
    iptv: bool  # may play IPTV streams at all
    max_iptv_streams: int | None
    remote: bool  # holds ``remote.access``: served away from the home network too
    rated: bool  # under a rating ceiling: every segment is checked, and nothing sent is cacheable


class GrantGuard:
    """The viewer check and the content policy, for every request made with a stream grant."""

    def __init__(
        self, auth: Any, content_policy: Any, streams: StreamRegistry, *, clock: Callable[[], float] = time.monotonic
    ) -> None:
        self._auth = auth
        self._policy = content_policy
        self._streams = streams
        self.clock = clock
        # (profile, profile version, session, user version) -> the last positive answer
        self._valid: dict[tuple[str, int, str, int], Validated] = {}

    async def viewer(self, grant: Any) -> Validated:
        """401 unless the session, the user and the user version the grant was issued to still stand."""
        if not grant.session_id or grant.profile_version is None or grant.user_version is None:
            raise Unauthorized("Start playback again.", code="session_revoked")
        key = (str(grant.profile_id), int(grant.profile_version), str(grant.session_id), int(grant.user_version))
        now = self.clock()
        held = self._valid.get(key)
        if held is None or now - held.at >= VALID_TTL_S:
            self._valid.pop(key, None)
            state = await self._auth.validate(*key)
            user = state.identity.user
            if grant.user_id and grant.user_id != user.id:
                raise Unauthorized("Start playback again.", code="session_revoked")
            if len(self._valid) >= MAX_VALID:
                self._valid = {k: v for k, v in self._valid.items() if now - v.at < VALID_TTL_S}
            identity = state.identity
            held = self._valid[key] = Validated(
                now,
                str(user.id),
                identity.limits.max_streams,
                identity.limits.iptv,
                identity.limits.max_iptv_streams,
                "remote.access" in identity.permissions,
                restricts(identity.limits),
            )
        if not held.iptv and self._streams.is_iptv(grant):
            raise Forbidden("Live TV isn't enabled for your account.", code="iptv_disabled")
        if self._streams.stopped(held.user_id, grant):
            # Before ``touch``: that would count the stopped stream again.
            raise Forbidden(OWNER_STOPPED, code="stream_stopped")
        blocking = self._streams.touch(held.user_id, grant, held.max_streams, held.max_iptv_streams)
        if blocking is not None:
            active, by_iptv = blocking
            if by_iptv:
                raise await self._streams.iptv_conflict(active, held.max_iptv_streams or 0)
            raise await self._streams.conflict(active, held.max_streams or 0)
        return held

    async def require_grant(self, grant: Any) -> Validated:
        viewer = await self.viewer(grant)
        if is_recording(grant):
            # No source stands behind a recording. Who may see it was decided when the grant was
            # issued, and a change to that moves the user's version, which was just checked.
            if self._policy.enabled:
                await self._policy.require(grant.profile_id, grant.content_ref)
            return viewer
        await self._policy.require_grant(grant, self._auth)
        return viewer

    async def guard_stream(self, grant: Any, stream: AsyncIterator[bytes]) -> AsyncIterator[bytes]:
        """Pass ``stream`` on, checking the grant again about once a second while bytes flow."""
        last_check: float | None = None
        try:
            async for chunk in stream:
                now = self.clock()
                if last_check is None or now - last_check >= GUARD_INTERVAL_S:
                    await self.require_grant(grant)
                    last_check = now
                yield chunk
        finally:
            close = getattr(stream, "aclose", None)
            if close is not None:
                await close()

    async def require_segment(self, grant: Any, path: Path, manifest: Path) -> Validated:
        if is_recording(grant):
            return await self.require_grant(grant)
        viewer = await self.viewer(grant)
        await self._policy.require_segment(grant, self._auth, path, manifest)
        return viewer
