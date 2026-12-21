"""Continue Watching: what a profile would watch next, one entry per film and one per series.

Newest activity first:

- a film or an episode left partway is there to carry on with;
- a series whose latest episode was watched to the end offers the next episode not yet watched
  (``EpisodeNavigator.following``: the rest of the season, then the seasons after it). The entry
  appears when the catalog holds that episode, so one that arrives later is offered then;
- a finished film, and a series with nothing left to watch, are not listed.

Only what a series was last doing counts: an older episode left partway does not come back once a
later one has been watched. "Remove from Continue Watching" hides the entry it is used on; for a
next episode, which has no saved position yet, a bare ``Progress`` row carries the mark
(``ProgressService.hide_from_continue``). Watching the title again brings it back.

Everything is read from what is stored, so Home never waits on a source. A series the viewer has
caught up with is asked for its episodes again in the background now and then (``_refresh_later``):
episodes are only stored when someone opens the series, and a new one would otherwise go unnoticed.
"""

from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
from datetime import timedelta

from sqlalchemy import select, tuple_

from app.infra.db import Database
from app.infra.models import Progress, Title, utcnow
from app.services import ids
from app.services.episode_nav import SHOW_KINDS, EpisodeNavigator
from app.services.tiles import hub_id_for_title

log = logging.getLogger(__name__)

# Less of a title than this is a false start, not something to carry on with.
STARTED_MS = 30_000
# The most recent saved positions looked at for one list.
SCAN = 300
# Watched episodes stepped over on the way to the next one not watched.
MAX_SKIPPED = 500
# A caught-up series is asked for new episodes this often at most, a few series to a Home, and only
# while it was watched this recently.
REFRESH_EVERY_S = 6 * 3600.0
REFRESH_BATCH = 3
REFRESH_WITHIN = timedelta(days=60)

CHUNK = 400  # SQLite caps the bound parameters of one statement

Key = tuple[str, str]


@dataclass(frozen=True, slots=True)
class Entry:
    ref_id: str
    # For an episode: its stored row and its series' (the series' may be unknown).
    episode: Title | None = None
    show: Title | None = None


def started(p: Progress) -> bool:
    return not p.completed and p.position_ms > STARTED_MS


def _lib_key(ref_id: str) -> Key | None:
    try:
        h = ids.parse(ref_id)
    except ValueError:
        return None
    return (h.a, h.b) if h.scheme == "lib" else None


class ContinueWatching:
    def __init__(
        self,
        db: Database,
        *,
        stored_children: Callable[[Title], Awaitable[list[Title]]],
        copies: Callable[[Title], Awaitable[list[Title]]],
        refresh: Callable[[Title], Awaitable[object]] | None = None,
    ) -> None:
        """``refresh(show)``: ask the show's source for its seasons and episodes and store them."""
        self._db = db
        self._stored_children = stored_children
        self._copies = copies
        self._refresh = refresh
        self._refreshed: dict[Key, float] = {}
        self._refreshing: set[asyncio.Task[None]] = set()

    async def entries(
        self, progress: Mapping[str, Progress], offerable: Callable[[Title], bool], limit: int = 30
    ) -> list[Entry]:
        """``progress``: every saved position of the profile, by id. ``offerable``: may this row be shown?"""
        recent = sorted(
            (p for p in progress.values() if p.kind != "channel" and (p.completed or started(p))),
            key=lambda p: (p.updated_at, p.id or 0),
            reverse=True,
        )[:SCAN]
        # Every row read for this list, so that none is asked for twice.
        known = await self._titles([key for p in recent if (key := _lib_key(p.ref_id))])
        shows = await self._shows([t for t in known.values() if t.kind == "episode"], known)
        heads: list[tuple[Progress, Title | None, Title | None]] = []
        seen: set[str] = set()
        for p in recent:
            key = _lib_key(p.ref_id)
            row = known.get(key) if key else None
            episode = row if row is not None and row.kind == "episode" else None
            show = shows.get((episode.source_id, episode.ext_id)) if episode else None
            # One entry per series, whichever copy of it was watched; anything else stands for itself.
            group = f"series:{hub_id_for_title(show)}" if show is not None else p.ref_id
            if group not in seen:
                seen.add(group)
                heads.append((p, episode, show))
        finished = [episode for p, episode, _ in heads if episode is not None and not started(p)]
        navigator = self._navigator(known, await self._season_episodes(finished, known))
        out: list[Entry] = []
        caught_up: list[Title] = []
        for p, episode, show in heads:
            if len(out) >= limit:
                break
            if started(p):
                if not p.hidden_from_continue:
                    out.append(Entry(p.ref_id, episode, show))
                continue
            if episode is None:
                continue  # a finished film
            following = await self._next_unwatched(navigator, episode, progress)
            if following is None:
                if show is not None and utcnow() - p.updated_at <= REFRESH_WITHIN:
                    caught_up.append(show)
                continue
            ref_id = ids.lib_id(following.source_id, following.ext_id)
            mark = progress.get(ref_id)
            if (mark is None or not mark.hidden_from_continue) and offerable(following):
                out.append(Entry(ref_id, following, show))
        self._refresh_later(caught_up)
        return out

    def _navigator(self, known: dict[Key, Title], seasons: dict[Key, list[Title]]) -> EpisodeNavigator:
        """Stored rows only: a season the catalog does not hold is not fetched while Home waits. Rows and
        seasons already read for this list (``known``, ``seasons``) are answered from them."""

        async def title_row(source_id: str, ext_id: str) -> Title | None:
            key = (source_id, ext_id)
            if key not in known:
                known.update(await self._titles([key]))
            return known.get(key)

        async def stored(row: Title) -> list[Title]:
            held = seasons.get((row.source_id, row.ext_id)) if row.kind == "season" else None
            return held if held is not None else await self._stored_children(row)

        async def nothing(_row: Title) -> list[Title]:
            return []

        return EpisodeNavigator(
            title_row=title_row, stored_children=stored, fetch_children=nothing, copies=self._copies
        )

    @staticmethod
    async def _next_unwatched(
        navigator: EpisodeNavigator, episode: Title, progress: Mapping[str, Progress]
    ) -> Title | None:
        skipped = 0
        async for ep in navigator.following(episode):
            state = progress.get(ids.lib_id(ep.source_id, ep.ext_id))
            if state is None or not state.completed:
                return ep
            skipped += 1
            if skipped >= MAX_SKIPPED:
                break
        return None

    async def _titles(self, keys: list[Key]) -> dict[Key, Title]:
        out: dict[Key, Title] = {}
        wanted = list(dict.fromkeys(keys))
        if not wanted:
            return out
        async with self._db.session() as s:
            for start in range(0, len(wanted), CHUNK):
                query = select(Title).where(tuple_(Title.source_id, Title.ext_id).in_(wanted[start : start + CHUNK]))
                out.update(((row.source_id, row.ext_id), row) for row in (await s.execute(query)).scalars())
        return out

    async def _shows(self, episodes: list[Title], known: dict[Key, Title]) -> dict[Key, Title]:
        """Each episode's series, by the episode's key: its parent, or its season's parent.
        The rows read on the way are added to ``known``."""
        known.update(await self._titles([(e.source_id, e.parent_ext_id) for e in episodes if e.parent_ext_id]))
        seasons = [known[key] for e in episodes if (key := (e.source_id, e.parent_ext_id or "")) in known]
        known.update(
            await self._titles(
                [(s.source_id, s.parent_ext_id) for s in seasons if s.kind == "season" and s.parent_ext_id]
            )
        )
        out: dict[Key, Title] = {}
        for e in episodes:
            parent = known.get((e.source_id, e.parent_ext_id or ""))
            if parent is not None and parent.kind == "season":
                parent = known.get((parent.source_id, parent.parent_ext_id or ""))
            if parent is not None and parent.kind in SHOW_KINDS:
                out[(e.source_id, e.ext_id)] = parent
        return out

    async def _season_episodes(self, episodes: list[Title], known: dict[Key, Title]) -> dict[Key, list[Title]]:
        """The stored episodes of each of these episodes' seasons, by the season's key, read at once."""
        wanted = list(
            dict.fromkeys(
                key
                for e in episodes
                if (key := (e.source_id, e.parent_ext_id or "")) in known and known[key].kind == "season"
            )
        )
        out: dict[Key, list[Title]] = {key: [] for key in wanted}
        async with self._db.session() as s:
            for start in range(0, len(wanted), CHUNK):
                query = (
                    select(Title)
                    .where(
                        tuple_(Title.source_id, Title.parent_ext_id).in_(wanted[start : start + CHUNK]),
                        Title.kind == "episode",
                    )
                    .order_by(Title.episode_number)
                )
                for row in (await s.execute(query)).scalars():
                    out[(row.source_id, row.parent_ext_id or "")].append(row)
        return out

    def _refresh_later(self, shows: list[Title]) -> None:
        refresh = self._refresh
        if refresh is None or not shows:
            return
        now = time.monotonic()
        for key, at in list(self._refreshed.items()):
            if now - at >= REFRESH_EVERY_S:
                del self._refreshed[key]
        wanted = [s for s in shows if (s.source_id, s.ext_id) not in self._refreshed][:REFRESH_BATCH]
        if not wanted:
            return
        for show in wanted:
            self._refreshed[(show.source_id, show.ext_id)] = now

        async def run() -> None:
            for show in wanted:
                try:
                    await refresh(show)
                except Exception as exc:  # a background nicety: never an error anyone sees
                    log.info("series not refreshed", extra={"source": show.source_id, "err": type(exc).__name__})

        task = asyncio.create_task(run())
        self._refreshing.add(task)
        task.add_done_callback(self._refreshing.discard)
