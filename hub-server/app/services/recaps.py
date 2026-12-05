"""The recap on a film's or an episode's page: its full plot, spoilers and all, shown only on request.

Plain metadata, nothing written here: the longest plot text the hub can find for the title.

- **Wikipedia** (credited, CC BY-SA 4.0): the article's Plot section, found through the Wikidata id
  TMDB gives (or the IMDb id, through Wikidata). An episode uses its own article when it has one,
  else its summary row in the season's episode table (see ``adapters/wikipedia``).
- **TMDB**: the film's or episode's overview.
- **The library**: the overview the library server (Plex, Jellyfin…) or IPTV provider gave.

The longest of these wins. Asked for by ``GET /titles/{id}/recap`` only, after the page has drawn,
never by the title itself, a tile or a listing.

Every answer is kept in ``title_recap`` under what it is about (a film, or one episode of a TMDB
series), so every library copy shares it:

- **Fresh** (before ``expires_at``): from the database, nothing asked.
- **Stale**: the stored text at once, and one refresh in the background.
- **Never asked**: looked up, waited for at most ``WAIT_S``; a slower lookup finishes in the
  background and the page gets the library's own overview meanwhile.

A Wikipedia plot is kept for ``FOUND_TTL``; an answer without one for ``MISSING_TTL`` (an episode
that aired last week gets its summary later), and one cut short by Wikipedia being unreachable for
``RETRY_TTL``. Adult titles get no recap and are never looked up.
"""

from __future__ import annotations

import asyncio
import logging
import re
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Any

from sqlalchemy import select
from sqlalchemy.dialects.sqlite import insert

from app.adapters.tmdb.client import TmdbClient
from app.adapters.wikipedia.client import LICENSE, LICENSE_URL, WikipediaClient, WikiText, WikiUnavailable
from app.infra.db import Database
from app.infra.models import Title, TitleRecap
from app.services import ids

log = logging.getLogger(__name__)

FOUND_TTL = timedelta(days=30)
MISSING_TTL = timedelta(days=3)
RETRY_TTL = timedelta(hours=1)
# The page asks after it has drawn and shows the reveal once this answers, so a cold lookup
# (Wikidata, then two Wikipedia requests per page) may take a few seconds.
WAIT_S = 12.0
# A lookup that failed outright (a bug, not Wikipedia being down) is not retried before this.
RETRY_AFTER = timedelta(hours=1)

SOURCE_LABELS = {"wikipedia": "Wikipedia", "tmdb": "TMDB", "library": "Your library"}


@dataclass
class Candidate:
    paragraphs: list[str]
    source: str
    title: str | None = None
    url: str | None = None

    @property
    def length(self) -> int:
        return sum(len(p) for p in self.paragraphs)


@dataclass
class Subject:
    """What a recap is about: a film, or one episode (of a TMDB series when known)."""

    key: str
    kind: str  # movie | episode
    tmdb_id: int | None = None  # the film's, or the episode's series'
    season: int | None = None
    episode: int | None = None
    imdb_id: str | None = None
    name: str | None = None  # an episode's own name, to check a table row against
    overviews: list[str] = field(default_factory=list)  # what the library rows say
    adult: bool = False


def split_paragraphs(text: str | None) -> list[str]:
    parts = re.split(r"\n\s*\n|\r\n|\n", (text or "").strip())
    return [re.sub(r"\s+", " ", p).strip() for p in parts if p.strip()]


def _episode_name(row: Title) -> str | None:
    name = ids.episode_display_title(row.title, row.episode_number)
    if row.episode_number is not None:
        if name == f"Episode {row.episode_number}":
            return None
        name = name.removeprefix(f"E{row.episode_number} · ")
    return name or None


def empty(hub_id: str) -> dict[str, Any]:
    return {"id": hub_id, "available": False, "paragraphs": []}


class RecapService:
    def __init__(self, db: Database, tmdb: TmdbClient, wiki: WikipediaClient) -> None:
        self._db = db
        self._tmdb = tmdb
        self._wiki = wiki
        self._inflight: dict[str, asyncio.Task[dict[str, Any] | None]] = {}
        self._retry: dict[str, datetime] = {}

    async def shutdown(self) -> None:
        tasks = list(self._inflight.values())
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)

    # ------------------------------------------------------------ subject
    async def _row(self, source_id: str, ext_id: str | None) -> Title | None:
        if not ext_id:
            return None
        async with self._db.session() as s:
            return (
                await s.execute(select(Title).where(Title.source_id == source_id, Title.ext_id == ext_id))
            ).scalar_one_or_none()

    async def _movie_rows(self, tmdb_id: int) -> list[Title]:
        async with self._db.session() as s:
            return list(
                (
                    await s.execute(select(Title).where(Title.tmdb_id == tmdb_id, Title.kind.in_(ids.MOVIE_KINDS)))
                ).scalars()
            )

    async def subject(self, hub_id: str) -> Subject | None:
        """What this title's recap is about; None for a series, a season, a channel or an unknown id."""
        try:
            h = ids.parse(hub_id)
        except ValueError:
            return None
        if h.scheme == "tmdb" and h.a == "movie" and h.b.isdigit():
            rows = await self._movie_rows(int(h.b))
            return Subject(
                key=f"movie:{int(h.b)}",
                kind="movie",
                tmdb_id=int(h.b),
                imdb_id=next((r.imdb_id for r in rows if r.imdb_id), None),
                overviews=[r.overview for r in rows if r.overview],
                adult=any(r.adult for r in rows),
            )
        if h.scheme != "lib":
            return None
        row = await self._row(h.a, h.b)
        if row is None:
            return None
        if row.kind in ids.MOVIE_KINDS:
            copies = await self._movie_rows(row.tmdb_id) if row.tmdb_id else []
            rows = [row, *(c for c in copies if c.id != row.id)]
            return Subject(
                key=f"movie:{row.tmdb_id}" if row.tmdb_id else f"lib:{row.source_id}:{row.ext_id}",
                kind="movie",
                tmdb_id=row.tmdb_id,
                imdb_id=next((r.imdb_id for r in rows if r.imdb_id), None),
                overviews=[r.overview for r in rows if r.overview],
                adult=any(r.adult for r in rows),
            )
        if row.kind != "episode":
            return None
        # Climb episode -> season -> series, as the page's own parent line does.
        season_row: Title | None = None
        above = await self._row(row.source_id, row.parent_ext_id)
        if above is not None and above.kind == "season":
            season_row, above = above, await self._row(row.source_id, above.parent_ext_id)
        show = above if above is not None and above.kind in ids.SHOW_KINDS else None
        season = row.season_number
        if season is None and season_row is not None:
            season = season_row.season_number
        number = row.episode_number
        show_tmdb = show.tmdb_id if show is not None else None
        known = show_tmdb and season is not None and number is not None
        return Subject(
            key=f"tv:{show_tmdb}:s{season}e{number}" if known else f"lib:{row.source_id}:{row.ext_id}",
            kind="episode",
            tmdb_id=show_tmdb,
            season=season,
            episode=number,
            imdb_id=row.imdb_id,
            name=_episode_name(row),
            overviews=[row.overview] if row.overview else [],
            adult=bool(row.adult or (show is not None and show.adult)),
        )

    # ------------------------------------------------------------ the page's request
    async def recap(self, hub_id: str, *, now: datetime | None = None) -> dict[str, Any]:
        subject = await self.subject(hub_id)
        if subject is None or subject.adult:
            return empty(hub_id)
        now = now or datetime.now(UTC)
        async with self._db.session() as s:
            row = await s.get(TitleRecap, subject.key)
            stored = self._values(row) if row is not None else None
            expires = row.expires_at if row is not None else None
        if stored is not None and expires is not None and expires > now:
            return self._out(hub_id, stored)
        task = self._refresh(subject, now)
        if stored is not None:
            return self._out(hub_id, stored)
        if task is not None:
            try:
                fresh = await asyncio.wait_for(asyncio.shield(task), WAIT_S)
            except TimeoutError:
                fresh = None
            if fresh is not None:
                return self._out(hub_id, fresh)
        # Not known yet (or the lookup failed): what the library says, kept for nobody.
        return self._out(hub_id, self._values_of(self._best(self._local(subject))))

    def _refresh(self, subject: Subject, now: datetime) -> asyncio.Task[dict[str, Any] | None] | None:
        key = subject.key
        if key in self._inflight:
            return self._inflight[key]
        if key in self._retry and now < self._retry[key]:
            return None
        task = asyncio.create_task(self._fetch(subject, now))
        self._inflight[key] = task
        task.add_done_callback(lambda _: self._inflight.pop(key, None))
        return task

    # ------------------------------------------------------------ lookup
    @staticmethod
    def _local(subject: Subject) -> list[Candidate]:
        return [Candidate(split_paragraphs(o), "library") for o in subject.overviews if split_paragraphs(o)]

    @staticmethod
    def _best(candidates: list[Candidate]) -> Candidate | None:
        found = [c for c in candidates if c.paragraphs]
        if not found:
            return None
        # The longest; on a tie, Wikipedia (which credits a page) before the overviews.
        order = {"wikipedia": 0, "tmdb": 1, "library": 2}
        return min(found, key=lambda c: (-c.length, order.get(c.source, 3)))

    async def _wiki_for(self, qid: str | None, imdb_id: str | None) -> WikiText | None:
        if not qid and imdb_id:
            qid = await self._wiki.qid_for_imdb(imdb_id)
        return await self._wiki.plot(await self._wiki.enwiki_title(qid)) if qid else None

    async def _lookup(self, subject: Subject) -> tuple[list[Candidate], bool]:
        """Every plot text found, and whether Wikipedia answered (False: it could not be reached)."""
        candidates = self._local(subject)
        tmdb_on = self._tmdb.enabled and subject.tmdb_id is not None
        wiki: WikiText | None = None
        reached = True
        try:
            if subject.kind == "movie":
                ext: dict[str, Any] = {}
                if tmdb_on and subject.tmdb_id is not None:
                    meta = await self._tmdb.details("movie", subject.tmdb_id)
                    if meta is not None and meta.overview:
                        url = f"https://www.themoviedb.org/movie/{subject.tmdb_id}"
                        candidates.append(Candidate(split_paragraphs(meta.overview), "tmdb", meta.title, url))
                    ext = await self._tmdb.external_ids("movie", subject.tmdb_id)
                wiki = await self._wiki_for(ext.get("wikidata_id"), ext.get("imdb_id") or subject.imdb_id)
            else:
                wiki = await self._episode_wiki(subject, candidates, tmdb_on)
        except WikiUnavailable as exc:
            reached = False
            log.info("recap: wikipedia unavailable", extra={"key": subject.key, "err": str(exc)})
        if wiki is not None:
            candidates.append(Candidate(wiki.paragraphs, "wikipedia", wiki.title, wiki.url))
        return candidates, reached

    async def _episode_wiki(self, subject: Subject, candidates: list[Candidate], tmdb_on: bool) -> WikiText | None:
        s, e, show = subject.season, subject.episode, subject.tmdb_id
        name = subject.name
        ep_ext: dict[str, Any] = {}
        if tmdb_on and show is not None and s is not None and e is not None:
            ep = await self._tmdb.episode(show, s, e) or {}
            if ep.get("overview"):
                url = f"https://www.themoviedb.org/tv/{show}/season/{s}/episode/{e}"
                candidates.append(Candidate(split_paragraphs(str(ep["overview"])), "tmdb", ep.get("name"), url))
            name = str(ep.get("name") or "") or name
            found_ext = ep.get("external_ids")
            ep_ext = found_ext if isinstance(found_ext, dict) else {}
        # The episode's own article first.
        own = await self._wiki_for(ep_ext.get("wikidata_id"), ep_ext.get("imdb_id") or subject.imdb_id)
        if own is not None or not tmdb_on or show is None or not s or e is None:
            return own
        # Else its row in the season's episode table, through the series' article.
        show_ext = await self._tmdb.external_ids("tv", show)
        qid = show_ext.get("wikidata_id") or await self._wiki.qid_for_imdb(show_ext.get("imdb_id"))
        show_page = await self._wiki.enwiki_title(qid)
        if not show_page:
            return None
        hit = await self._wiki.episode_summary(show_page, s, e, name)
        if hit is None:
            return None
        if hit.row.link:
            article = await self._wiki.plot(hit.row.link)
            if article is not None:
                return article
        return WikiText(hit.row.summary, hit.page, hit.url) if hit.row.summary else None

    async def _fetch(self, subject: Subject, now: datetime) -> dict[str, Any] | None:
        """Look the plot up and store the answer; None when the lookup itself failed."""
        try:
            candidates, reached = await self._lookup(subject)
        except Exception as exc:  # a bug must never reach the title page
            self._retry[subject.key] = now + RETRY_AFTER
            log.warning("recap lookup failed", extra={"key": subject.key, "err": type(exc).__name__})
            return None
        self._retry.pop(subject.key, None)
        best = self._best(candidates)
        values = self._values_of(best)
        ttl = FOUND_TTL if best is not None and best.source == "wikipedia" else MISSING_TTL if reached else RETRY_TTL
        record = {"key": subject.key, **values, "fetched_at": now, "expires_at": now + ttl}
        stmt = insert(TitleRecap).values(record)
        stmt = stmt.on_conflict_do_update(
            index_elements=[TitleRecap.key], set_={k: v for k, v in record.items() if k != "key"}
        )
        async with self._db.session() as s:
            await s.execute(stmt)
            await s.commit()
        return values

    # ------------------------------------------------------------ answer
    @staticmethod
    def _values_of(c: Candidate | None) -> dict[str, Any]:
        if c is None:
            return {"paragraphs": [], "source": None, "source_title": None, "source_url": None}
        return {"paragraphs": c.paragraphs, "source": c.source, "source_title": c.title, "source_url": c.url}

    @staticmethod
    def _values(row: TitleRecap) -> dict[str, Any]:
        return {
            "paragraphs": [p for p in row.paragraphs or [] if isinstance(p, str)],
            "source": row.source,
            "source_title": row.source_title,
            "source_url": row.source_url,
        }

    @staticmethod
    def _out(hub_id: str, v: dict[str, Any]) -> dict[str, Any]:
        paragraphs = list(v.get("paragraphs") or [])
        source = v.get("source") if paragraphs else None
        out: dict[str, Any] = {
            "id": hub_id,
            "available": bool(paragraphs),
            "paragraphs": paragraphs,
            "source": source,
            "source_label": SOURCE_LABELS.get(source or ""),
            "source_title": v.get("source_title") if source else None,
            "source_url": v.get("source_url") if source else None,
        }
        if source == "wikipedia":
            article = v.get("source_title") or "Wikipedia"
            out["license"] = LICENSE
            out["license_url"] = LICENSE_URL
            out["attribution"] = f"From the Wikipedia article “{article}”, available under {LICENSE}."
        elif source == "tmdb":
            out["attribution"] = "Overview from TMDB."
        return out
