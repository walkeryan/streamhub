"""Critic and audience ratings for the title page (Rotten Tomatoes, IMDb, Metacritic…), from MDBList.

Only the title page asks (``GET /titles/{id}``): never home, browse, search or a tile. The free
MDBList tier allows about 1,000 requests a day, so every answer is kept in ``title_ratings``:

- **Fresh** (before ``expires_at``): returned from the database, no request.
- **Stale**: the stored scores are returned at once and one refresh runs in the background; the
  next visit sees it.
- **Never asked**: one request, waited for at most ``WAIT_S``. A slower answer is not abandoned: it
  finishes in the background and is stored, and this visit goes out without ratings.

A title is kept for ``TTL`` (a week), or ``RECENT_TTL`` (a day) while it came out within
``RECENT_DAYS``, when its scores are still moving. A title MDBList does not know is remembered
the same way, so it is not asked about on every visit.

Failures never reach the page. A refused key or a rate limit pauses every request until the time
the provider gave (``RatingsUnavailable.retry_at``); any other failure leaves that one title alone
for ``RETRY_AFTER``. ``DAILY_BUDGET`` caps the requests this server makes per UTC day below the
free allowance, whatever happens; saving a new key (``reset``) lifts a pause.
"""

from __future__ import annotations

import asyncio
import logging
from dataclasses import asdict
from datetime import UTC, date, datetime, timedelta
from typing import Any

from sqlalchemy.dialects.sqlite import insert

from app.domain.entities import RatingsLookup
from app.domain.ports import RatingsProvider, RatingsUnavailable
from app.infra.db import Database
from app.infra.models import TitleRatings

log = logging.getLogger(__name__)

TTL = timedelta(days=7)
RECENT_TTL = timedelta(days=1)
RECENT_DAYS = 60
# How long the title page waits for a title asked about for the first time.
WAIT_S = 1.5
RETRY_AFTER = timedelta(hours=1)
# Below the free tier's 1,000 a day, which the owner's account may also spend elsewhere.
DAILY_BUDGET = 800
# The order a page lists them in.
ORDER = ("rt_critics", "rt_audience", "imdb", "metacritic", "letterboxd", "trakt", "tmdb")


def ttl_for(released: str | None, today: date) -> timedelta:
    """A week; a day for a title out within the last ``RECENT_DAYS`` days, or not out yet."""
    try:
        day = date.fromisoformat(str(released)[:10]) if released else None
    except ValueError:
        day = None
    if day is not None and (today - day).days <= RECENT_DAYS:
        return RECENT_TTL
    return TTL


def _ordered(rows: list[Any]) -> list[dict[str, Any]]:
    ratings = [r for r in rows if isinstance(r, dict) and r.get("source") in ORDER]
    return sorted(ratings, key=lambda r: ORDER.index(r["source"]))


class RatingsService:
    def __init__(self, db: Database, provider: RatingsProvider) -> None:
        self._db = db
        self._provider = provider
        self._inflight: dict[tuple[str, int], asyncio.Task[list[dict[str, Any]] | None]] = {}
        self._paused_until: datetime | None = None
        self._retry: dict[tuple[str, int], datetime] = {}
        self._spent: tuple[date, int] = (date.min, 0)

    @property
    def enabled(self) -> bool:
        return self._provider.enabled

    def reset(self) -> None:
        """A new key was saved: whatever the old one was refused for no longer applies."""
        self._paused_until = None
        self._retry.clear()

    async def shutdown(self) -> None:
        tasks = list(self._inflight.values())
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)

    async def for_title(
        self, media_type: str, tmdb_id: int, released: str | None = None, *, now: datetime | None = None
    ) -> list[dict[str, Any]]:
        """The scores for one title (``movie`` or ``tv``), best known now; ``[]`` when there are none."""
        if media_type not in ("movie", "tv") or tmdb_id <= 0 or not self._provider.enabled:
            return []
        now = now or datetime.now(UTC)
        async with self._db.session() as s:
            row = await s.get(TitleRatings, (media_type, tmdb_id))
            stored = (list(row.ratings or []), row.expires_at) if row is not None else None
        if stored is not None and stored[1] > now:
            return _ordered(stored[0])
        task = self._refresh(media_type, tmdb_id, released, now)
        if stored is not None:
            # Stale: what is known now, and a fresh answer for the next visit.
            return _ordered(stored[0])
        if task is None:
            return []
        try:
            fresh = await asyncio.wait_for(asyncio.shield(task), WAIT_S)
        except TimeoutError:
            return []
        return _ordered(fresh or [])

    def _refresh(
        self, media_type: str, tmdb_id: int, released: str | None, now: datetime
    ) -> asyncio.Task[list[dict[str, Any]] | None] | None:
        """The one request for this title in flight (started now if allowed), else ``None``."""
        key = (media_type, tmdb_id)
        if key in self._inflight:
            return self._inflight[key]
        if self._paused_until is not None and now < self._paused_until:
            return None
        if key in self._retry and now < self._retry[key]:
            return None
        day, spent = self._spent
        if day != now.date():
            day, spent = now.date(), 0
        if spent >= DAILY_BUDGET:
            return None
        self._spent = (day, spent + 1)
        task = asyncio.create_task(self._fetch(media_type, tmdb_id, released, now))
        self._inflight[key] = task
        task.add_done_callback(lambda _: self._inflight.pop(key, None))
        return task

    async def _fetch(
        self, media_type: str, tmdb_id: int, released: str | None, now: datetime
    ) -> list[dict[str, Any]] | None:
        """Ask the provider and store the answer. ``None`` when it could not answer."""
        key = (media_type, tmdb_id)
        try:
            found: RatingsLookup | None = await self._provider.ratings(media_type, tmdb_id)
        except RatingsUnavailable as exc:
            if exc.retry_at is not None:
                self._paused_until = exc.retry_at
            else:
                self._retry[key] = now + RETRY_AFTER
            log.info("ratings unavailable", extra={"tmdb": f"{media_type}:{tmdb_id}", "err": str(exc)})
            return None
        except Exception as exc:  # a provider bug must not reach the title page
            self._retry[key] = now + RETRY_AFTER
            log.warning("ratings lookup failed", extra={"tmdb": f"{media_type}:{tmdb_id}", "err": type(exc).__name__})
            return None
        self._retry.pop(key, None)
        ratings = [asdict(r) for r in found.ratings] if found else []
        expires = now + ttl_for(released or (found.released if found else None), now.date())
        values = {
            "media_type": media_type,
            "tmdb_id": tmdb_id,
            "ratings": ratings,
            "found": found is not None,
            "fetched_at": now,
            "expires_at": expires,
        }
        stmt = insert(TitleRatings).values(values)
        stmt = stmt.on_conflict_do_update(
            index_elements=[TitleRatings.media_type, TitleRatings.tmdb_id],
            set_={k: v for k, v in values.items() if k not in ("media_type", "tmdb_id")},
        )
        async with self._db.session() as s:
            await s.execute(stmt)
            await s.commit()
        return ratings
