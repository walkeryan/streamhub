"""AvailabilityService: where can a title be watched?

Merges
- library matches (Plex/Jellyfin by tmdb/imdb id; Xtream VOD/series by tmdb field or
  normalised title + year), and
- TMDB/JustWatch watch providers for the region, filtered to the streaming services the
  user configured as ``streaming_service`` sources (matched via registry tmdb_provider_ids).

Badges are ordered: in-app playable first (by source priority), then hand-off services.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Any

from sqlalchemy import ColumnElement, and_, delete, or_, select, true

from app.domain.entities import MetaTitle, SourceType
from app.domain.ports import MetadataProvider
from app.infra.db import Database
from app.infra.models import Availability, ServiceRegistry, Source, Title, utcnow
from app.services import ids
from app.services.adult import general_audience
from app.services.tiles import badge_for_source, sort_badges

ATTRIBUTION = "Availability data by JustWatch"
OFFERS_FRESH_S = 24 * 3600
# Titles whose offers one background refresh fetches; Trending is twenty.
OFFERS_REFRESH_BATCH = 40

log = logging.getLogger(__name__)


class AvailabilityService:
    def __init__(self, db: Database, meta: MetadataProvider) -> None:
        self._db = db
        self._meta = meta
        self._attempted: dict[tuple[str, int, str], float] = {}
        self._refreshing: set[asyncio.Task[None]] = set()

    async def library_matches(
        self,
        media_type: str,
        *,
        tmdb_id: int | None,
        imdb_id: str | None,
        title: str | None,
        year: int | None,
        general: bool = False,
    ) -> list[Title]:
        """``general`` is for listings: it leaves out adult rows (see ``app.services.adult``)."""
        kinds = list(ids.MOVIE_KINDS if media_type == "movie" else ids.SHOW_KINDS)
        conds = []
        if tmdb_id:
            conds.append(Title.tmdb_id == tmdb_id)
        if imdb_id:
            conds.append(Title.imdb_id == imdb_id)
        # Without an external ID, require the same known year and exact cleaned
        # title. Fuzzy search is for discovery, never for selecting a playable source.
        norm = ids.normalise_title(ids.clean_display_title(title or ""))
        if norm and year is not None:
            conds.append(
                and_(
                    Title.tmdb_id.is_(None),
                    Title.imdb_id.is_(None),
                    Title.year == year,
                    Title.norm_title.like(f"%{norm.replace('%', '').replace('_', '')}%"),
                )
            )
        if not conds:
            return []
        async with self._db.session() as s:
            rows = list(
                (
                    await s.execute(
                        select(Title)
                        .join(Source, Source.id == Title.source_id)
                        .where(
                            Title.kind.in_(kinds),
                            or_(*conds),
                            Source.enabled.is_(True),
                            general_audience() if general else true(),
                        )
                    )
                ).scalars()
            )
        return [
            row
            for row in rows
            if (tmdb_id and row.tmdb_id == tmdb_id)
            or (imdb_id and row.imdb_id == imdb_id and not (tmdb_id and row.tmdb_id and row.tmdb_id != tmdb_id))
            or (
                not row.tmdb_id
                and not row.imdb_id
                and year is not None
                and row.year == year
                and ids.normalise_title(ids.clean_display_title(row.title)) == norm
            )
        ]

    async def library_matches_many(
        self, metas: list[MetaTitle], *, candidates: list[Title] | None = None, general: bool = False
    ) -> dict[str, list[Title]]:
        """Three indexed lookups for a discovery page, never a LIKE scan per title.

        Already bounded search candidates additionally support dirty provider prefixes.
        Unidentified titles outside that candidate set require exact stored normalized
        names; do not scan or fuzzy-join the whole catalog to invent availability.
        """
        if not metas:
            return {}
        tmdb_ids = {m.tmdb_id for m in metas}
        imdb_ids = {m.imdb_id for m in metas if m.imdb_id}
        norms = {ids.normalise_title(ids.clean_display_title(m.title)) for m in metas if m.year is not None}
        queries: list[ColumnElement[bool]] = [Title.tmdb_id.in_(tmdb_ids)]
        if imdb_ids:
            queries.append(Title.imdb_id.in_(imdb_ids))
        if norms:
            queries.append(and_(Title.norm_title.in_(norms), Title.tmdb_id.is_(None), Title.imdb_id.is_(None)))
        rows = {r.id: r for r in candidates or []}
        async with self._db.session() as session:
            for condition in queries:
                found = (
                    await session.execute(
                        select(Title)
                        .join(Source, Source.id == Title.source_id)
                        .where(condition, Source.enabled.is_(True), general_audience() if general else true())
                    )
                ).scalars()
                rows.update((r.id, r) for r in found)
        out: dict[str, list[Title]] = {}
        for meta in metas:
            norm = ids.normalise_title(ids.clean_display_title(meta.title))
            kinds = ids.MOVIE_KINDS if meta.media_type == "movie" else ids.SHOW_KINDS
            out[ids.tmdb_id(meta.media_type, meta.tmdb_id)] = [
                r
                for r in rows.values()
                if r.kind in kinds
                and (
                    r.tmdb_id == meta.tmdb_id
                    or (meta.imdb_id and r.imdb_id == meta.imdb_id and not r.tmdb_id)
                    or (
                        not r.tmdb_id
                        and not r.imdb_id
                        and meta.year is not None
                        and r.year == meta.year
                        and ids.normalise_title(ids.clean_display_title(r.title)) == norm
                    )
                )
            ]
        return out

    async def provider_offers(self, media_type: str, tmdb_id: int, region: str) -> list[Availability]:
        """Cached per (title, region) in the availability table; refreshed via the TMDB cache."""
        async with self._db.session() as s:
            rows = list(
                (
                    await s.execute(
                        select(Availability).where(
                            Availability.media_type == media_type,
                            Availability.tmdb_id == tmdb_id,
                            Availability.region == region,
                        )
                    )
                ).scalars()
            )
        fresh = rows and (utcnow() - rows[0].fetched_at).total_seconds() < OFFERS_FRESH_S
        if fresh or not self._meta.enabled:
            return rows
        offers = await self._meta.watch_providers(media_type, tmdb_id, region)
        async with self._db.session() as s:
            await s.execute(
                delete(Availability).where(
                    Availability.media_type == media_type,
                    Availability.tmdb_id == tmdb_id,
                    Availability.region == region,
                )
            )
            new = [
                Availability(
                    media_type=media_type,
                    tmdb_id=tmdb_id,
                    region=region,
                    provider_id=o.provider_id,
                    provider_name=o.provider_name,
                    kind=o.kind,
                    logo_path=o.logo_path,
                )
                for o in offers
            ]
            s.add_all(new)
            await s.commit()
        return new

    async def handoff_badges(self, media_type: str, tmdb_id: int, sources: dict[str, Source]) -> list[dict[str, Any]]:
        services = [s for s in sources.values() if s.type == SourceType.STREAMING_SERVICE.value and s.enabled]
        if not services:
            return []
        async with self._db.session() as s:
            reg = {r.key: r for r in (await s.execute(select(ServiceRegistry))).scalars()}
        offers_by_region: dict[str, list[Availability]] = {}
        for svc in services:
            region = svc.region or "US"
            if reg.get(svc.service_key or "") is not None and region not in offers_by_region:
                offers_by_region[region] = await self.provider_offers(media_type, tmdb_id, region)
        return self._handoff_from_offers(services, reg, offers_by_region)

    @staticmethod
    def _handoff_from_offers(
        services: list[Source], reg: dict[str, ServiceRegistry], offers_by_region: dict[str, list[Availability]]
    ) -> list[dict[str, Any]]:
        badges: list[dict[str, Any]] = []
        for svc in services:
            row = reg.get(svc.service_key or "")
            if row is None:
                continue
            pids = {int(x) for x in row.tmdb_provider_ids or []}
            hits = [o for o in offers_by_region.get(svc.region or "US", []) if o.provider_id in pids]
            if hits:
                best = min(
                    hits,
                    key=lambda o: (
                        ["flatrate", "free", "ads", "rent", "buy"].index(o.kind)
                        if o.kind in ("flatrate", "free", "ads", "rent", "buy")
                        else 9
                    ),
                )
                badges.append(badge_for_source(svc, in_app=False, kind=best.kind))
        return badges

    async def cached_handoff_badges(
        self, titles: list[tuple[str, int]], sources: dict[str, Source]
    ) -> dict[tuple[str, int], list[dict[str, Any]]]:
        """Hand-off badges for many titles from the stored offers alone, in two queries.

        For listings that must not wait on the metadata provider (Home's Trending row). Offers
        that are missing or older than a day are fetched in the background, so a later listing
        shows them; until then such a title simply carries no hand-off badge.
        """
        services = [s for s in sources.values() if s.type == SourceType.STREAMING_SERVICE.value and s.enabled]
        if not services or not titles:
            return {}
        regions = {svc.region or "US" for svc in services}
        async with self._db.session() as s:
            reg = {r.key: r for r in (await s.execute(select(ServiceRegistry))).scalars()}
            stored = list(
                (
                    await s.execute(
                        select(Availability).where(
                            Availability.media_type.in_({media_type for media_type, _ in titles}),
                            Availability.tmdb_id.in_({tmdb_id for _, tmdb_id in titles}),
                            Availability.region.in_(regions),
                        )
                    )
                ).scalars()
            )
        offers: dict[tuple[str, int, str], list[Availability]] = {}
        for row in stored:
            offers.setdefault((row.media_type, row.tmdb_id, row.region), []).append(row)
        stale: list[tuple[str, int, str]] = []
        out: dict[tuple[str, int], list[dict[str, Any]]] = {}
        for media_type, tmdb_id in titles:
            by_region = {}
            for region in regions:
                rows = offers.get((media_type, tmdb_id, region), [])
                by_region[region] = rows
                if not rows or (utcnow() - rows[0].fetched_at).total_seconds() >= OFFERS_FRESH_S:
                    stale.append((media_type, tmdb_id, region))
            out[(media_type, tmdb_id)] = self._handoff_from_offers(services, reg, by_region)
        if stale and self._meta.enabled:
            self._refresh_later(stale)
        return out

    def _refresh_later(self, keys: list[tuple[str, int, str]]) -> None:
        now = time.monotonic()
        # A title with no offers stores no rows, so it would look stale on every request: one attempt
        # per title and region a day is enough, whatever the answer was.
        for key, at in list(self._attempted.items()):
            if now - at >= OFFERS_FRESH_S:
                del self._attempted[key]
        wanted = [key for key in keys if key not in self._attempted][:OFFERS_REFRESH_BATCH]
        if not wanted:
            return
        for key in wanted:
            self._attempted[key] = now

        async def refresh() -> None:
            for media_type, tmdb_id, region in wanted:
                try:
                    await self.provider_offers(media_type, tmdb_id, region)
                except Exception as exc:  # a background nicety: never an error anyone sees
                    log.debug("offer refresh failed", extra={"err": type(exc).__name__})

        task = asyncio.create_task(refresh())
        self._refreshing.add(task)
        task.add_done_callback(self._refreshing.discard)

    async def badges_for(
        self,
        media_type: str,
        *,
        tmdb_id: int | None,
        imdb_id: str | None,
        title: str | None,
        year: int | None,
        sources: dict[str, Source],
        is_in_app: Any,
        include_handoff: bool = True,
        general: bool = False,
    ) -> tuple[list[dict[str, Any]], list[Title]]:
        matches = await self.library_matches(
            media_type, tmdb_id=tmdb_id, imdb_id=imdb_id, title=title, year=year, general=general
        )
        badges = [
            badge_for_source(sources[m.source_id], in_app=is_in_app(sources[m.source_id].type), quality=m.quality)
            for m in matches
            if m.source_id in sources
        ]
        if include_handoff and tmdb_id:
            badges += await self.handoff_badges(media_type, tmdb_id, sources)
        return sort_badges(badges, sources), matches
