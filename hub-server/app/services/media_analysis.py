"""Background media analysis: scrub previews and intro/credits markers the hub makes itself.

For files the hub can open itself (``PlaybackResolver._probe_applies``: Jellyfin/Emby, Xtream VOD,
other libraries) whose source offers no scrub previews or no intro markers of its own:

- **previews** (``scrub_previews``): a BIF preview index, one 320 px frame every 10 s, kept in a
  size-capped disk cache and served through the usual ``thumbnails`` descriptor.
- **intro** (``intro_detection``): audio fingerprints of an episode's first 10 and last 5 minutes;
  per season the stretch the episodes share becomes their intro and credits ``markers``.

The queue is the ``media_analysis`` table, so the work survives restarts (an entry left running is
queued again) and is idempotent (one entry per title and kind; a finished one is not redone).
Titles are queued when played (first), when in someone's Continue Watching, and when recently
added. One job runs at a time, under ``nice``/``ionice``; it opens the file only into a free
connection of a connection-limited source and is stopped the moment a viewer, probe or recording
needs that connection (``StreamProxy.background_slot``), to be tried again later. It never uses a
viewer's session (``pin``) either.

Each kind has its own switch in Settings (``scrub_previews``, ``intro_detection``; on by default);
``GET /settings/media_analysis`` shows the administrator the queue and what is running.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
from collections.abc import Awaitable, Callable
from contextlib import AbstractAsyncContextManager
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Any

from sqlalchemy import and_, delete, func, or_, select, update

from app.infra.models import MediaAnalysis as Entry
from app.infra.models import Progress, Title
from app.services import ids, intro_detection
from app.services.errors import Conflict, NotFound
from app.services.ffmpeg_jobs import Job, Stopped
from app.services.intro_detection import EpisodePrint, Fingerprinter
from app.services.media_probe import cached_probe
from app.services.scrub_previews import INTERVAL_MS, PreviewMaker, is_hdr, preview_key

log = logging.getLogger(__name__)

PREVIEWS = "previews"
INTRO = "intro"
KINDS = (PREVIEWS, INTRO)
SWITCH = {PREVIEWS: "scrub_previews", INTRO: "intro_detection"}

# Queue order: what is being watched now, then Continue Watching, then what is new.
PLAYED = 100
CONTINUE = 50
RECENT = 10

STARTUP_DELAY_S = 60.0
SWEEP_S = 15 * 60.0
IDLE_S = 60.0
PAUSE_S = 2.0
CONTINUE_LIMIT = 40
CONTINUE_DAYS = 30
RECENT_LIMIT = 30
RECENT_DAYS = 14
# Every connection of the source was in use, or a viewer needed it mid-way: tried again this much later.
BUSY_RETRY = timedelta(minutes=10)
STOPPED_RETRY = timedelta(minutes=5)
# A failure is retried after 1 h, 4 h, then given up (the entry stays "failed").
MAX_ATTEMPTS = 3
FAILURE_BACKOFF_H = 4
# A stored result for a file whose length since changed by more than this is made again.
STALE_DURATION_MS = 5_000

# Opens one title's file for background reading; the callable stops the work (``Job.stop``).
FileOpener = Callable[[str, str, Callable[[], None]], AbstractAsyncContextManager[tuple[str, dict[str, str]]]]


@dataclass(slots=True)
class Found:
    """What the hub has made for one title: preview interval (None: no previews) and markers."""

    preview_interval_ms: int | None = None
    markers: list[dict[str, Any]] = field(default_factory=list)
    previews_state: str | None = None
    intro_state: str | None = None


def season_key(row: Title) -> str:
    season = "" if row.season_number is None else str(row.season_number)
    return f"{row.parent_ext_id or ''}|{season}"[:160]


def _now() -> datetime:
    return datetime.now(UTC)


def _duration_ms(row: Title) -> int | None:
    if row.duration_ms:
        return int(row.duration_ms)
    probe = (row.extra or {}).get("probe")
    found = probe.get("duration_ms") if isinstance(probe, dict) else None
    return int(found) if isinstance(found, int) and found > 0 else None


def _stale(entry: Entry, duration_ms: int | None) -> bool:
    stored = (entry.data or {}).get("duration_ms")
    return bool(duration_ms and isinstance(stored, int) and abs(stored - duration_ms) > STALE_DURATION_MS)


class MediaAnalysis:
    def __init__(
        self,
        db: Any,
        settings: Any,
        catalog: Any,
        *,
        previews: PreviewMaker,
        fingerprinter: Fingerprinter,
        store: Any,
        thumbnails: Any = None,
        available: bool = True,
        previews_allowed: bool = True,
    ) -> None:
        self._db = db
        self._settings = settings
        self._catalog = catalog
        self._previews = previews
        self._fingerprinter = fingerprinter
        self._store = store
        self._thumbnails = thumbnails
        # ffmpeg is installed; without it nothing is queued or offered.
        self.available = available
        # The preview cache has room (PREVIEW_CACHE_MAX_MB > 0).
        self._previews_allowed = previews_allowed
        self._task: asyncio.Task[None] | None = None
        self._wake = asyncio.Event()
        self._background: set[asyncio.Task[Any]] = set()
        self._current: dict[str, Any] | None = None
        self._last_sweep = 0.0

    # Set by the container (``PlaybackResolver.open_for_analysis`` / ``source_extras``).
    open_file: FileOpener | None = None
    source_extras: Callable[[Title], Awaitable[Any]] | None = None

    def enabled(self, kind: str) -> bool:
        if kind == PREVIEWS and not self._previews_allowed:
            return False
        return self.available and self.open_file is not None and bool(self._settings.get(SWITCH[kind]))

    # ------------------------------------------------------------------ descriptor side
    async def lookup(self, row: Title) -> Found:
        """What has been made for ``row`` and is still good. A preview the cache since dropped, or a
        result for a file whose length changed, is queued again."""
        found = Found()
        async with self._db.session() as s:
            entries = (
                await s.execute(select(Entry).where(Entry.source_id == row.source_id, Entry.ext_id == row.ext_id))
            ).scalars()
            entries = list(entries)
        duration = _duration_ms(row)
        redo: list[str] = []
        for entry in entries:
            if entry.kind == PREVIEWS:
                found.previews_state = entry.state
                if entry.state == "done":
                    good = not _stale(entry, duration) and await self._store.has(row.source_id, preview_key(row.ext_id))
                    if good:
                        found.preview_interval_ms = int((entry.data or {}).get("interval_ms") or INTERVAL_MS)
                    else:
                        redo.append(PREVIEWS)
            elif entry.kind == INTRO:
                found.intro_state = entry.state
                if entry.state == "done":
                    if _stale(entry, duration):
                        redo.append(INTRO)
                    else:
                        found.markers = [m for m in (entry.data or {}).get("markers") or [] if isinstance(m, dict)]
        redo = [k for k in redo if self.enabled(k)]
        if redo:
            await self._requeue(row, redo)
        return found

    def played(self, row: Title, *, previews: bool, intro: bool) -> None:
        """A viewer opened ``row``, a file the hub can open: queue what it lacks, first in line."""
        kinds = [k for k, wanted in ((PREVIEWS, previews), (INTRO, intro)) if wanted and self.enabled(k)]
        if intro and row.kind != "episode":
            kinds = [k for k in kinds if k != INTRO]
        if not kinds:
            return
        task = asyncio.ensure_future(self._quietly(self.request([row], kinds, PLAYED)))
        self._background.add(task)
        task.add_done_callback(self._background.discard)

    async def _quietly(self, work: Awaitable[Any]) -> None:
        try:
            await work
        except Exception as exc:
            log.info("media analysis not queued", extra={"err": type(exc).__name__})

    # ------------------------------------------------------------------ queue
    async def request(self, rows: list[Title], kinds: list[str], priority: int) -> int:
        """Queue ``kinds`` for ``rows`` (intro only for episodes). Returns how many entries are new."""
        added = 0
        now = _now()
        async with self._db.session() as s:
            for row in rows:
                for kind in kinds:
                    if kind == INTRO and row.kind != "episode":
                        continue
                    entry = (
                        await s.execute(
                            select(Entry).where(
                                Entry.source_id == row.source_id, Entry.ext_id == row.ext_id, Entry.kind == kind
                            )
                        )
                    ).scalar_one_or_none()
                    if entry is None:
                        s.add(
                            Entry(
                                source_id=row.source_id,
                                ext_id=row.ext_id,
                                kind=kind,
                                state="queued",
                                priority=priority,
                                attempts=0,
                                season_key=season_key(row) if kind == INTRO else None,
                                data={},
                                requested_at=now,
                                updated_at=now,
                            )
                        )
                        added += 1
                    elif entry.state == "queued" and entry.priority < priority:
                        entry.priority = priority
            await s.commit()
        if added:
            self._wake.set()
        return added

    async def _requeue(self, row: Title, kinds: list[str]) -> None:
        async with self._db.session() as s:
            await s.execute(
                update(Entry)
                .where(Entry.source_id == row.source_id, Entry.ext_id == row.ext_id, Entry.kind.in_(kinds))
                .values(state="queued", priority=PLAYED, attempts=0, next_try_at=None, updated_at=_now())
            )
            await s.commit()
        self._wake.set()

    async def _next(self) -> Entry | None:
        kinds = [k for k in KINDS if self.enabled(k)]
        if not kinds:
            return None
        now = _now()
        async with self._db.session() as s:
            entry = (
                await s.execute(
                    select(Entry)
                    .where(
                        Entry.state == "queued",
                        Entry.kind.in_(kinds),
                        or_(Entry.next_try_at.is_(None), Entry.next_try_at <= now),
                    )
                    # Episodes of one season are taken together: their comparison waits for all of them.
                    .order_by(Entry.priority.desc(), Entry.season_key, Entry.requested_at, Entry.id)
                    .limit(1)
                )
            ).scalar_one_or_none()
            if entry is None:
                return None
            entry.state = "running"
            entry.updated_at = now
            await s.commit()
            return entry

    async def _finish(self, entry: Entry, state: str, **values: Any) -> None:
        async with self._db.session() as s:
            await s.execute(update(Entry).where(Entry.id == entry.id).values(state=state, updated_at=_now(), **values))
            await s.commit()

    async def _retry(self, entry: Entry, after: timedelta, error: str | None = None, *, failed: bool = False) -> None:
        attempts = entry.attempts + (1 if failed else 0)
        if failed and attempts >= MAX_ATTEMPTS:
            await self._finish(entry, "failed", attempts=attempts, error=error, next_try_at=None)
            return
        await self._finish(entry, "queued", attempts=attempts, error=error, next_try_at=_now() + after)

    # ------------------------------------------------------------------ worker
    def start(self) -> None:
        if self._task is None and self.available:
            self._task = asyncio.create_task(self._run())

    async def shutdown(self) -> None:
        task, self._task = self._task, None
        if task is not None:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        for pending in list(self._background):
            pending.cancel()
        await asyncio.gather(*self._background, return_exceptions=True)

    async def _run(self) -> None:
        await asyncio.sleep(STARTUP_DELAY_S)
        await self.reset_running()
        await self._previews.clean()
        while True:
            worked = False
            try:
                if time.monotonic() - self._last_sweep >= SWEEP_S:
                    self._last_sweep = time.monotonic()
                    await self.sweep()
                worked = await self.run_once()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("media analysis pass failed", extra={"err": type(exc).__name__})
            if worked:
                await asyncio.sleep(PAUSE_S)
                continue
            self._wake.clear()
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(self._wake.wait(), IDLE_S)

    async def reset_running(self) -> None:
        """Entries a previous run left running are queued again (resumable)."""
        async with self._db.session() as s:
            await s.execute(update(Entry).where(Entry.state == "running").values(state="queued"))
            await s.commit()

    async def run_once(self) -> bool:
        """Run the next queued job, if any. True when one ran (whatever its outcome)."""
        entry = await self._next()
        if entry is None:
            return False
        row = await self._catalog.title_row(entry.source_id, entry.ext_id)
        if row is None:
            async with self._db.session() as s:
                await s.execute(delete(Entry).where(Entry.id == entry.id))
                await s.commit()
            return True
        self._current = {"kind": entry.kind, "title": row.title, "started_at": _now().isoformat()}
        try:
            if entry.kind == PREVIEWS:
                await self._make_previews(entry, row)
            else:
                await self._detect_intro(entry, row)
        except NotFound:
            await self._finish(entry, "skipped", error="not_openable")
        except Conflict:
            await self._retry(entry, BUSY_RETRY, "source_busy")
        except Stopped:
            await self._retry(entry, STOPPED_RETRY, "gave_way")
        except asyncio.CancelledError:
            with contextlib.suppress(Exception):
                await asyncio.shield(self._finish(entry, "queued"))
            raise
        except Exception as exc:
            log.info("media analysis failed", extra={"kind": entry.kind, "err": type(exc).__name__})
            backoff = timedelta(hours=FAILURE_BACKOFF_H**entry.attempts)
            await self._retry(entry, backoff, type(exc).__name__[:64], failed=True)
        finally:
            self._current = None
        return True

    async def _source_extras(self, row: Title) -> Any:
        if self.source_extras is None:
            return None
        try:
            return await self.source_extras(row)
        except Exception:
            return None  # the source could not say; its own markers then are not known to exist

    def _open(self, row: Title, job: Job) -> AbstractAsyncContextManager[tuple[str, dict[str, str]]]:
        if self.open_file is None:
            raise NotFound("file cannot be opened here")
        return self.open_file(row.source_id, row.ext_id, job.stop)

    async def _make_previews(self, entry: Entry, row: Title) -> None:
        extras = await self._source_extras(row)
        if extras is not None and getattr(extras, "preview_index_url", None):
            await self._finish(entry, "skipped", error="source_has_previews")
            return
        key = preview_key(row.ext_id)
        job = Job()
        async with self._open(row, job) as (url, headers):
            body, frames = await self._previews.make(job, url, headers, hdr=is_hdr(cached_probe(row.extra)))
        await self._store.put(row.source_id, key, body, "application/octet-stream")
        if not await self._store.has(row.source_id, key):
            raise RuntimeError("preview cache refused the file")
        if self._thumbnails is not None:
            self._thumbnails.forget(row.source_id, key)
        data = {"interval_ms": INTERVAL_MS, "frames": frames, "bytes": len(body), "duration_ms": _duration_ms(row)}
        await self._finish(entry, "done", data=data, error=None, next_try_at=None)

    async def _detect_intro(self, entry: Entry, row: Title) -> None:
        if row.kind != "episode":
            await self._finish(entry, "skipped", error="not_an_episode")
            return
        extras = await self._source_extras(row)
        if extras is not None and getattr(extras, "markers", None):
            await self._finish(entry, "skipped", error="source_has_markers")
            return
        key = season_key(row)
        await self.request(await self._season_rows(row), [INTRO], entry.priority)
        kind = self._fingerprinter.kind
        duration = _duration_ms(row)
        data = dict(entry.data or {})
        if data.get("kind") != kind or not data.get("intro") or _stale(entry, duration):
            job = Job()
            async with self._open(row, job) as (url, headers):
                intro = await self._fingerprinter.window(job, url, headers, 0, intro_detection.INTRO_WINDOW_S)
                credits: list[int] = []
                offset = 0.0
                if duration and duration / 1000 >= intro_detection.CREDITS_MIN_DURATION_S:
                    offset = duration / 1000 - intro_detection.CREDITS_WINDOW_S
                    credits = await self._fingerprinter.window(
                        job, url, headers, offset, intro_detection.CREDITS_WINDOW_S
                    )
            data = {
                "kind": kind,
                "intro": intro_detection.encode(intro),
                "credits": intro_detection.encode(credits),
                "credits_offset_s": offset,
                "duration_ms": duration,
                "markers": [],
            }
        await self._finish(entry, "fingerprinted", data=data, season_key=key, error=None, next_try_at=None)
        await self.match_season(row.source_id, key)

    async def _season_rows(self, row: Title) -> list[Title]:
        """The stored episodes of ``row``'s season."""
        season = (
            Title.season_number.is_(None) if row.season_number is None else Title.season_number == row.season_number
        )
        parent = (
            Title.parent_ext_id.is_(None) if row.parent_ext_id is None else Title.parent_ext_id == row.parent_ext_id
        )
        async with self._db.session() as s:
            rows = (
                await s.execute(
                    select(Title)
                    .where(Title.source_id == row.source_id, Title.kind == "episode", parent, season)
                    .order_by(Title.episode_number.is_(None), Title.episode_number, Title.id)
                    .limit(200)
                )
            ).scalars()
            return list(rows)

    async def match_season(self, source_id: str, key: str) -> bool:
        """Compare the season's fingerprinted episodes once none of them is still waiting to be read.
        True when the comparison ran (and every fingerprinted episode of it is done)."""
        kind = self._fingerprinter.kind
        async with self._db.session() as s:
            entries = list(
                (
                    await s.execute(
                        select(Entry).where(Entry.source_id == source_id, Entry.kind == INTRO, Entry.season_key == key)
                    )
                ).scalars()
            )
            if any(e.state in ("queued", "running") for e in entries):
                return False
            ready = [e for e in entries if e.state in ("fingerprinted", "done") and (e.data or {}).get("kind") == kind]
            if not ready:
                return False
            order = {
                ext: (num is None, num or 0)
                for ext, num in (
                    await s.execute(
                        select(Title.ext_id, Title.episode_number).where(
                            Title.source_id == source_id, Title.ext_id.in_([e.ext_id for e in ready])
                        )
                    )
                ).all()
            }
        ready.sort(key=lambda e: (order.get(e.ext_id, (True, 0)), e.id))
        prints = [
            EpisodePrint(
                key=e.ext_id,
                kind=kind,
                intro=intro_detection.decode(e.data.get("intro")),
                credits=intro_detection.decode(e.data.get("credits")),
                credits_offset_s=float(e.data.get("credits_offset_s") or 0.0),
                duration_ms=e.data.get("duration_ms"),
            )
            for e in ready
        ]
        markers = await asyncio.to_thread(intro_detection.season_markers, prints)
        async with self._db.session() as s:
            for e in ready:
                await s.execute(
                    update(Entry)
                    .where(Entry.id == e.id)
                    .values(state="done", data={**e.data, "markers": markers.get(e.ext_id, [])}, updated_at=_now())
                )
            await s.commit()
        return True

    # ------------------------------------------------------------------ what to queue
    async def sweep(self) -> int:
        """Queue Continue Watching (every profile's) and recently added titles."""
        kinds = [k for k in KINDS if self.enabled(k)]
        if not kinds:
            return 0
        now = _now()
        async with self._db.session() as s:
            refs = list(
                (
                    await s.execute(
                        select(Progress.ref_id)
                        .where(
                            Progress.completed.is_(False),
                            Progress.hidden_from_continue.is_(False),
                            Progress.position_ms > 0,
                            Progress.updated_at >= now - timedelta(days=CONTINUE_DAYS),
                            Progress.ref_id.like("lib:%"),
                        )
                        .order_by(Progress.updated_at.desc())
                        .limit(CONTINUE_LIMIT)
                    )
                ).scalars()
            )
            keys = []
            for ref in refs:
                with contextlib.suppress(ValueError):
                    h = ids.parse(ref)
                    keys.append(and_(Title.source_id == h.a, Title.ext_id == h.b))
            watching = list((await s.execute(select(Title).where(or_(*keys)))).scalars()) if keys else []
            recent = list(
                (
                    await s.execute(
                        select(Title)
                        .where(
                            Title.kind.in_(("movie", "episode", "vod")),
                            Title.added_at >= now - timedelta(days=RECENT_DAYS),
                        )
                        .order_by(Title.added_at.desc())
                        .limit(RECENT_LIMIT)
                    )
                ).scalars()
            )
        watching = [r for r in watching if r.kind in ("movie", "episode", "vod")]
        return await self.request(watching, kinds, CONTINUE) + await self.request(recent, kinds, RECENT)

    # ------------------------------------------------------------------ status
    async def status(self) -> dict[str, Any]:
        async with self._db.session() as s:
            counts = (
                await s.execute(select(Entry.kind, Entry.state, func.count()).group_by(Entry.kind, Entry.state))
            ).all()
            failures = (
                await s.execute(
                    select(Entry.kind, Entry.error, Entry.updated_at)
                    .where(Entry.state == "failed")
                    .order_by(Entry.updated_at.desc())
                    .limit(5)
                )
            ).all()
        by_kind: dict[str, dict[str, int]] = {k: {} for k in KINDS}
        for kind, state, n in counts:
            by_kind.setdefault(kind, {})[state] = int(n)
        used, cap = await self._store.usage()
        return {
            "available": self.available and self.open_file is not None,
            "fingerprint": self._fingerprinter.kind,
            "previews": {"enabled": self.enabled(PREVIEWS), "states": by_kind.get(PREVIEWS, {})},
            "intro": {"enabled": self.enabled(INTRO), "states": by_kind.get(INTRO, {})},
            "running": self._current,
            "cache_bytes": used,
            "cache_max_bytes": cap,
            "recent_failures": [
                {"kind": kind, "error": error, "at": at.isoformat() if at else None} for kind, error, at in failures
            ],
        }
