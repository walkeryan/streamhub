"""MDBList adapter (implements the RatingsProvider port).

One request per title: ``GET https://api.mdblist.com/tmdb/{movie|show}/{tmdb_id}?apikey=KEY``. The answer
carries a ``ratings`` array, one object per source:

    {"source": "tomatoes", "value": 93, "score": 93, "votes": 412, "url": null}

``value`` is on the source's own scale (IMDb 0–10, Letterboxd 0–5, the rest 0–100) and ``score`` is
MDBList's 0–100 version of it; either may be null when the source has nothing. Sources this server
shows: ``imdb``, ``tomatoes`` (Rotten Tomatoes critics), ``popcorn`` (Rotten Tomatoes audience),
``metacritic``, ``letterboxd``, ``trakt`` and ``tmdb``. Anything else, and anything malformed, is
skipped: the response is read defensively.

The free tier allows 1,000 requests a day per account, so this adapter never caches or retries on
its own; ``app/services/ratings.py`` keeps the answers in the database and decides when to ask.
A refused key (401/403) or a rate limit (429) is raised as ``RatingsUnavailable`` with the time to
wait, from ``Retry-After`` or ``X-RateLimit-Reset``.
"""

from __future__ import annotations

import logging
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any
from urllib.parse import urlsplit

import httpx

from app.domain.entities import ExternalRating, RatingsLookup
from app.domain.ports import AdapterContext, RatingsUnavailable
from app.domain.release import release_date

log = logging.getLogger(__name__)

API = "https://api.mdblist.com"
MDBLIST_ATTRIBUTION = "Ratings data by MDBList"
# Short: the title page waits for this at most briefly (see RatingsService), and a slow answer
# still lands in the cache for the next visit.
TIMEOUT_S = 6.0

# MDBList's source name → (this server's name, the scale its ``value`` is on).
SOURCES: dict[str, tuple[str, float]] = {
    "imdb": ("imdb", 10.0),
    "tomatoes": ("rt_critics", 100.0),
    "popcorn": ("rt_audience", 100.0),
    # An older name for the audience score.
    "tomatoesaudience": ("rt_audience", 100.0),
    "metacritic": ("metacritic", 100.0),
    "letterboxd": ("letterboxd", 5.0),
    "trakt": ("trakt", 100.0),
    "tmdb": ("tmdb", 100.0),
}
# Links are kept only to the sites they claim to be.
LINK_HOSTS = {
    "imdb": ("imdb.com",),
    "rt_critics": ("rottentomatoes.com",),
    "rt_audience": ("rottentomatoes.com",),
    "metacritic": ("metacritic.com",),
    "letterboxd": ("letterboxd.com",),
    "trakt": ("trakt.tv",),
    "tmdb": ("themoviedb.org",),
}


def _number(value: Any) -> float | None:
    if isinstance(value, bool):
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if number == number else None  # NaN is not a score


def _link(source: str, url: Any) -> str | None:
    if not isinstance(url, str) or len(url) > 512:
        return None
    try:
        parts = urlsplit(url)
    except ValueError:
        return None
    host = (parts.hostname or "").lower()
    allowed = LINK_HOSTS.get(source, ())
    if parts.scheme != "https" or not any(host == h or host.endswith("." + h) for h in allowed):
        return None
    return url


def parse_ratings(data: Any) -> RatingsLookup:
    """The ``ratings`` of an MDBList media response, normalised; one entry per source, scores in range."""
    if not isinstance(data, dict):
        return RatingsLookup()
    found: dict[str, ExternalRating] = {}
    for row in data.get("ratings") or []:
        if not isinstance(row, dict):
            continue
        known = SOURCES.get(str(row.get("source") or "").strip().lower())
        if known is None:
            continue
        source, top = known
        value = _number(row.get("value"))
        if value is None:
            # Only the 0–100 score: put it back on the source's scale.
            score = _number(row.get("score"))
            value = score * top / 100 if score is not None else None
        # A source with no rating yet reports 0 (or null); either way there is nothing to show.
        if value is None or not 0 < value <= top or source in found:
            continue
        votes = _number(row.get("votes"))
        found[source] = ExternalRating(
            source=source,
            value=round(value, 1),
            max=top,
            votes=int(votes) if votes is not None and votes >= 0 else None,
            url=_link(source, row.get("url")),
        )
    ids = data.get("ids")
    imdb_id = data.get("imdb_id") or (ids.get("imdb") if isinstance(ids, dict) else None)
    linkable = isinstance(imdb_id, str) and imdb_id.startswith("tt") and imdb_id[2:].isdigit()
    if "imdb" in found and found["imdb"].url is None and linkable:
        found["imdb"].url = f"https://www.imdb.com/title/{imdb_id}/"
    return RatingsLookup(ratings=list(found.values()), released=release_date(data.get("released")))


def _retry_at(resp: httpx.Response, now: datetime) -> datetime | None:
    """When a refused or rate-limited request may be tried again, from the response's own headers."""
    reset = _number(resp.headers.get("X-RateLimit-Reset"))
    if reset is not None and reset > now.timestamp():
        return datetime.fromtimestamp(reset, UTC)
    after = _number(resp.headers.get("Retry-After"))
    if after is not None and after >= 0:
        return now + timedelta(seconds=min(after, 86400))
    return None


class MdblistClient:
    def __init__(self, ctx: AdapterContext, key_getter: Callable[[], str | None]) -> None:
        self._ctx = ctx
        self._key_getter = key_getter

    @property
    def enabled(self) -> bool:
        return bool(self._key_getter())

    async def ratings(self, media_type: str, tmdb_id: int) -> RatingsLookup | None:
        key = self._key_getter()
        if not key:
            raise RatingsUnavailable("no MDBList key")
        kind = {"movie": "movie", "tv": "show"}.get(media_type)
        if kind is None:
            return None
        now = datetime.now(UTC)
        try:
            async with self._ctx.http_factory(timeout=TIMEOUT_S, headers={"Accept": "application/json"}) as client:
                resp = await client.get(f"{API}/tmdb/{kind}/{int(tmdb_id)}", params={"apikey": key})
        except httpx.HTTPError as exc:
            raise RatingsUnavailable(f"MDBList request failed: {type(exc).__name__}") from exc
        if resp.status_code == 404:
            return None
        if resp.status_code in (401, 403):
            # A wrong or blocked key stays wrong: wait an hour unless the owner saves a new one.
            raise RatingsUnavailable("MDBList refused the key", _retry_at(resp, now) or now + timedelta(hours=1))
        if resp.status_code == 429:
            # Daily limit: until it resets at midnight UTC; the five-minute window: Retry-After.
            fallback = (now + timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
            raise RatingsUnavailable("MDBList rate limit", _retry_at(resp, now) or fallback)
        if resp.status_code >= 400:
            raise RatingsUnavailable(f"MDBList error {resp.status_code}")
        try:
            data = resp.json()
        except ValueError as exc:
            raise RatingsUnavailable("MDBList sent no JSON") from exc
        # An unknown id can come back as 200 with an error or without a title rather than as 404.
        if not isinstance(data, dict) or data.get("error") or not (data.get("title") or data.get("ratings")):
            return None
        return parse_ratings(data)
