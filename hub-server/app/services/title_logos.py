"""Clear logos (title treatments) on tiles: the same logo a title's page shows, on Home, browse and their heroes.

A title page picks its logo from TMDB (English or text-less first), else from fanart.tv while a key
is set (``CatalogService._tmdb_detail``). Library tiles are built from stored rows and carried no
logo, so the heroes fell back to the name in type. Every logo chosen is now kept in ``title_logo``
per TMDB title, and ``annotate`` stamps it on the finished payload, after any listing cache, the
way request state is added:

- **A title page** stores what it chose (``record``), so its tiles have it from then on.
- **Home, browse and shelves** (``annotate``) fill each tile without a logo from the stored ones.
  A title not looked at yet, or whose answer has expired, is queued for the background worker; the
  few titles Home features first (``wait_for``) are looked up at once, for ``WAIT_S`` at most, and a
  slower answer finishes in the background for the next visit. Home never waits longer.
- **The worker** takes one queued title at a time, every ``PAUSE_S``, featured titles first. It asks
  TMDB's details (cached for days by the adapter) and, only when TMDB has no logo and a fanart.tv key
  is set, fanart.tv, at most ``FANART_PER_HOUR`` times an hour. Every ``SWEEP_S`` it also queues the
  newest library titles, so a fresh Home already has them.

A found logo is kept ``FOUND_TTL``; "no logo anywhere" is remembered for ``MISSING_TTL`` so the same
title is not asked about on every Home. Without a fanart.tv key only TMDB is asked, and the title is
looked at again once a key is set (``fanart_asked``). A failed request is not remembered as "no
logo": that title is left alone for ``RETRY_AFTER`` and tried again.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
from collections import deque
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING, Any

from sqlalchemy import select, tuple_
from sqlalchemy.dialects.sqlite import insert

from app.infra.db import Database
from app.infra.models import Title, TitleLogo
from app.services import ids

if TYPE_CHECKING:
    from app.services.catalog import CatalogService

log = logging.getLogger(__name__)

Key = tuple[str, int]  # ("movie" | "tv", TMDB id)

FOUND_TTL = timedelta(days=30)
MISSING_TTL = timedelta(days=7)
RETRY_AFTER = timedelta(hours=1)
# How long Home waits for the logos of the titles it features first.
WAIT_S = 0.8
LOOKUP_TIMEOUT_S = 8.0
# Home's hero titles plus the first tiles of its first row (a TV opens on the first poster).
FIRST_ROW_TILES = 3
QUEUE_LIMIT = 2000
PAUSE_S = 0.25
IDLE_S = 60.0
STARTUP_DELAY_S = 90.0
SWEEP_S = 6 * 3600.0
SWEEP_LIMIT = 300
FANART_PER_HOUR = 300
FEATURED = 1  # queue priority: before what a row merely lists
LISTED = 0
_TOP_LEVEL = ids.MOVIE_KINDS + ids.SHOW_KINDS


def _now() -> datetime:
    return datetime.now(UTC)


def _aware(value: datetime) -> datetime:
    return value if value.tzinfo is not None else value.replace(tzinfo=UTC)


@dataclass(slots=True, frozen=True)
class Stored:
    logo: str | None
    source: str | None
    fanart_asked: bool
    expires_at: datetime


def _tmdb_key(ref: str) -> Key | None:
    parts = ref.split(":")
    if len(parts) == 3 and parts[0] == "tmdb" and parts[1] in ("movie", "tv") and parts[2].isdigit():
        return parts[1], int(parts[2])
    return None


def featured_ids(home: dict[str, Any]) -> list[str]:
    """The tiles Home shows first: its hero, then the first few of its first row."""
    hero = [str(t.get("id")) for t in home.get("hero") or [] if isinstance(t, dict)]
    rows = home.get("rows") or []
    first = rows[0].get("tiles") or [] if rows and isinstance(rows[0], dict) else []
    return hero + [str(t.get("id")) for t in first[:FIRST_ROW_TILES] if isinstance(t, dict)]


class TitleLogos:
    def __init__(self, db: Database, catalog: CatalogService) -> None:
        self._db = db
        self._catalog = catalog
        self._queue: dict[Key, int] = {}
        self._inflight: dict[Key, asyncio.Task[None]] = {}
        self._retry: dict[Key, datetime] = {}
        self._fanart_spent: deque[float] = deque()
        self._wake = asyncio.Event()
        self._task: asyncio.Task[None] | None = None
        self._last_sweep = 0.0

    # ------------------------------------------------------------------ store
    async def stored(self, keys: Iterable[Key]) -> dict[Key, Stored]:
        wanted = list(dict.fromkeys(keys))
        found: dict[Key, Stored] = {}
        async with self._db.session() as s:
            for start in range(0, len(wanted), 400):
                chunk = wanted[start : start + 400]
                rows = await s.execute(
                    select(TitleLogo).where(tuple_(TitleLogo.media_type, TitleLogo.tmdb_id).in_(chunk))
                )
                for row in rows.scalars():
                    found[(row.media_type, row.tmdb_id)] = Stored(
                        row.logo, row.source, bool(row.fanart_asked), _aware(row.expires_at)
                    )
        return found

    async def fanart_logo(self, media_type: str, tmdb_id: int) -> str | None:
        """The fanart.tv logo kept for one title, expired or not (an old logo is still that title's logo)."""
        entry = (await self.stored([(media_type, tmdb_id)])).get((media_type, tmdb_id))
        return entry.logo if entry and entry.source == "fanart" else None

    async def record(
        self,
        media_type: str,
        tmdb_id: int,
        logo: str | None,
        source: str | None,
        *,
        fanart_asked: bool,
        now: datetime | None = None,
    ) -> None:
        """Keep the logo chosen for a title (``None``: none anywhere that was asked)."""
        if media_type not in ("movie", "tv") or tmdb_id <= 0:
            return
        now = now or _now()
        values = {
            "media_type": media_type,
            "tmdb_id": tmdb_id,
            "logo": logo,
            "source": source if logo else None,
            "fanart_asked": fanart_asked,
            "fetched_at": now,
            "expires_at": now + (FOUND_TTL if logo else MISSING_TTL),
        }
        stmt = insert(TitleLogo).values(values)
        stmt = stmt.on_conflict_do_update(
            index_elements=["media_type", "tmdb_id"],
            set_={k: stmt.excluded[k] for k in ("logo", "source", "fanart_asked", "fetched_at", "expires_at")},
        )
        async with self._db.session() as s:
            await s.execute(stmt)
            await s.commit()
        self._queue.pop((media_type, tmdb_id), None)
        self._retry.pop((media_type, tmdb_id), None)

    def _fanart_on(self) -> bool:
        fanart = self._catalog.fanart
        return bool(fanart is not None and fanart.enabled)

    def _due(self, entry: Stored | None, now: datetime) -> bool:
        if entry is None or entry.expires_at <= now:
            return True
        # Remembered as "no logo" before a fanart.tv key was set: worth asking fanart.tv now.
        return entry.logo is None and not entry.fanart_asked and self._fanart_on()

    # ------------------------------------------------------------------ tiles
    async def annotate(self, payload: Any, *, wait_for: Iterable[str] = ()) -> Any:
        """Stamp the stored logo on every film or series tile in ``payload`` that has none.

        Titles not looked at yet are queued; those among ``wait_for`` are looked up now, for
        ``WAIT_S`` at most. ``payload`` is changed in place (a copy out of the listing cache).
        """
        tiles: list[tuple[dict[str, Any], str]] = []

        def collect(value: Any) -> None:
            if isinstance(value, list):
                for item in value:
                    collect(item)
            elif isinstance(value, dict):
                ref = value.get("id")
                if (
                    isinstance(ref, str)
                    and isinstance(value.get("sources"), list)
                    and value.get("kind") in _TOP_LEVEL
                    and not value.get("logo")
                ):
                    tiles.append((value, ref))
                for item in value.values():
                    if isinstance(item, list | dict):
                        collect(item)

        collect(payload)
        if not tiles:
            return payload
        keys = await self._keys_for([ref for _, ref in tiles])
        if not keys:
            return payload
        now = _now()
        stored = await self.stored(keys.values())
        featured = {keys[ref] for ref in wait_for if ref in keys}
        # Without a metadata provider nothing can be looked up; what is stored still shows.
        looking = bool(getattr(self._catalog.meta, "enabled", False))
        due = [key for key in dict.fromkeys(keys.values()) if looking and self._due(stored.get(key), now)]
        urgent = [key for key in due if key in featured and self._may_try(key, now)]
        for key in due:
            if key not in urgent:
                self._enqueue(key, FEATURED if key in featured else LISTED)
        if urgent:
            tasks = [self._lookup(key) for key in urgent]
            await asyncio.wait(tasks, timeout=WAIT_S)
            stored.update(await self.stored(urgent))
        for tile, ref in tiles:
            entry = stored.get(keys[ref]) if ref in keys else None
            if entry is not None and entry.logo:
                tile["logo"] = entry.logo
        return payload

    async def _keys_for(self, refs: list[str]) -> dict[str, Key]:
        """The TMDB title behind each tile id: its own ``tmdb:`` id, or the stored row of a ``lib:`` one."""
        keys: dict[str, Key] = {}
        lib: dict[tuple[str, str], str] = {}
        for ref in refs:
            key = _tmdb_key(ref)
            if key is not None:
                keys[ref] = key
                continue
            try:
                parsed = ids.parse(ref)
            except ValueError:
                continue
            if parsed.scheme == "lib":
                lib[(parsed.a, parsed.b)] = ref
        if lib:
            pairs = list(lib)
            async with self._db.session() as s:
                for start in range(0, len(pairs), 400):
                    chunk = pairs[start : start + 400]
                    rows = await s.execute(
                        select(Title.source_id, Title.ext_id, Title.kind, Title.tmdb_id).where(
                            tuple_(Title.source_id, Title.ext_id).in_(chunk), Title.tmdb_id > 0
                        )
                    )
                    for source_id, ext_id, kind, tmdb_id in rows.all():
                        media_type = ids.tmdb_type_for_kind(kind)
                        if media_type and tmdb_id:
                            keys[lib[(source_id, ext_id)]] = (media_type, int(tmdb_id))
        return keys

    # ------------------------------------------------------------------ lookups
    def _may_try(self, key: Key, now: datetime) -> bool:
        until = self._retry.get(key)
        return until is None or until <= now

    def _enqueue(self, key: Key, priority: int) -> None:
        if key in self._inflight:
            return
        current = self._queue.get(key)
        if current is not None:
            if priority > current:
                self._queue[key] = priority
            return
        if len(self._queue) >= QUEUE_LIMIT:
            return
        self._queue[key] = priority
        self._wake.set()

    def _lookup(self, key: Key) -> asyncio.Task[None]:
        """The one lookup of ``key`` in flight, started now if there is none."""
        task = self._inflight.get(key)
        if task is None:
            self._queue.pop(key, None)
            task = asyncio.create_task(self._resolve(key))
            self._inflight[key] = task
            task.add_done_callback(lambda _: self._inflight.pop(key, None))
        return task

    def _fanart_allowed(self) -> bool:
        clock = time.monotonic()
        while self._fanart_spent and clock - self._fanart_spent[0] > 3600:
            self._fanart_spent.popleft()
        if len(self._fanart_spent) >= FANART_PER_HOUR:
            return False
        self._fanart_spent.append(clock)
        return True

    async def _resolve(self, key: Key) -> None:
        try:
            await self._resolve_now(key)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.warning("logo lookup failed", extra={"tmdb": f"{key[0]}:{key[1]}", "err": type(exc).__name__})
            self._retry[key] = _now() + RETRY_AFTER

    async def _resolve_now(self, key: Key) -> None:
        """TMDB's logo for one title, else fanart.tv's, stored either way; a failure is tried again later."""
        media_type, tmdb_id = key
        meta_provider = self._catalog.meta
        if not getattr(meta_provider, "enabled", False):
            return
        try:
            async with asyncio.timeout(LOOKUP_TIMEOUT_S):
                meta = await meta_provider.details(media_type, tmdb_id)
        except Exception as exc:
            log.info("logo lookup failed", extra={"tmdb": f"{media_type}:{tmdb_id}", "err": type(exc).__name__})
            meta = None
        if meta is None or meta.media_type != media_type or meta.tmdb_id != tmdb_id:
            self._retry[key] = _now() + RETRY_AFTER
            return
        if meta.logo:
            await self.record(media_type, tmdb_id, meta.logo, "tmdb", fanart_asked=False)
            return
        fanart = self._catalog.fanart
        ext = meta.tmdb_id if media_type == "movie" else meta.tvdb_id
        if fanart is None or not fanart.enabled:
            await self.record(media_type, tmdb_id, None, None, fanart_asked=False)
            return
        if not ext:
            # fanart.tv knows a series by its TheTVDB id only: there is nothing to ask it.
            await self.record(media_type, tmdb_id, None, None, fanart_asked=True)
            return
        if not self._fanart_allowed():
            self._retry[key] = _now() + RETRY_AFTER
            return
        try:
            async with asyncio.timeout(LOOKUP_TIMEOUT_S):
                art = await fanart.artwork(media_type, ext, strict=True)
        except Exception as exc:
            log.info("fanart logo lookup failed", extra={"tmdb": f"{media_type}:{tmdb_id}", "err": type(exc).__name__})
            self._retry[key] = _now() + RETRY_AFTER
            return
        logo = art.get("logo") if isinstance(art, dict) else None
        await self.record(media_type, tmdb_id, logo, "fanart" if logo else None, fanart_asked=True)

    # ------------------------------------------------------------------ worker
    def _next(self, now: datetime) -> Key | None:
        best: Key | None = None
        for key, priority in self._queue.items():
            if not self._may_try(key, now):
                continue
            if best is None or priority > self._queue[best]:
                best = key
                if priority >= FEATURED:
                    break
        return best

    async def run_once(self) -> bool:
        """Look up the next queued title that is still due. False when there is none."""
        now = _now()
        while (key := self._next(now)) is not None:
            self._queue.pop(key, None)
            if not self._due((await self.stored([key])).get(key), now):
                continue  # a title page stored it meanwhile
            await self._lookup(key)
            return True
        return False

    async def sweep(self, limit: int = SWEEP_LIMIT) -> int:
        """Queue the newest library films and series with no logo looked up yet. Returns how many."""
        from app.services.adult import general_audience

        async with self._db.session() as s:
            rows = await s.execute(
                select(Title.kind, Title.tmdb_id)
                .where(Title.kind.in_(_TOP_LEVEL), Title.tmdb_id > 0, general_audience())
                .order_by(Title.added_at.desc().nulls_last(), Title.id.desc())
                .limit(limit * 2)
            )
            keys = list(
                dict.fromkeys(
                    (ids.tmdb_type_for_kind(kind) or "movie", int(tmdb_id)) for kind, tmdb_id in rows.all() if tmdb_id
                )
            )[:limit]
        now = _now()
        stored = await self.stored(keys)
        due = [key for key in keys if self._due(stored.get(key), now)]
        for key in due:
            self._enqueue(key, LISTED)
        return len(due)

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._run())

    async def shutdown(self) -> None:
        task, self._task = self._task, None
        if task is not None:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        pending = list(self._inflight.values())
        for lookup in pending:
            lookup.cancel()
        await asyncio.gather(*pending, return_exceptions=True)

    async def _run(self) -> None:
        await asyncio.sleep(STARTUP_DELAY_S)
        while True:
            worked = False
            try:
                if getattr(self._catalog.meta, "enabled", False):
                    if time.monotonic() - self._last_sweep >= SWEEP_S or not self._last_sweep:
                        self._last_sweep = time.monotonic()
                        await self.sweep()
                    worked = await self.run_once()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("logo pass failed", extra={"err": type(exc).__name__})
            if worked:
                await asyncio.sleep(PAUSE_S)
                continue
            self._wake.clear()
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(self._wake.wait(), IDLE_S)
