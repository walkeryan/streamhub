"""/home, /search, /titles, /browse, /channels*, /epg, /favorites, /watchlist, /history."""

from __future__ import annotations

from contextlib import AbstractContextManager
from datetime import datetime
from typing import Annotated, Any

from fastapi import APIRouter, Path, Query, Request, Response
from pydantic import AwareDatetime

from app.api import schemas as S
from app.api.deps import C, P, SourcesAdmin, require
from app.api.policy_route import PolicyCatalogRoute
from app.services import title_extras as extras
from app.services.adult import adult_scope, require_adult
from app.services.auth import Principal
from app.services.errors import Forbidden, NotFound, ServiceError
from app.services.image_grants import cache_control
from app.services.listing_cache import listing_cached, normalized_query
from app.services.matchup_art import validate_art_grant
from app.services.search import MIN_QUERY_LENGTH, TITLE_CAP, empty_search
from app.services.sports import sports_channels, sports_events, sports_on_now
from app.services.sports_recordings import sports_recordings
from app.services.title_logos import featured_ids
from app.services.visibility import require_watch

router = APIRouter(route_class=PolicyCatalogRoute)

IncludeAdult = Annotated[
    bool,
    Query(
        description="Also list titles marked adult. Needs watch.adult and a session unlocked at "
        "/auth/adult-unlock; ignored otherwise."
    ),
]


def listing_scope(p: Principal, include_adult: bool) -> AbstractContextManager[None]:
    # Asking is not enough: the permission, and this session's PIN unlock, both have to hold.
    return adult_scope(include_adult and p.can("watch.adult") and p.adult_unlocked)


# Home is the costliest listing and the first one every launch asks for. Its rows follow the
# catalog and the profile's own state, whose commits change the cache key at once (playback
# progress, favourites, watchlist, layout and preferences included), so the lifetime only bounds
# what no commit announces: On Now's programme boundaries and metadata such as Trending.
HOME_TTL_S = 30.0
# A household Home is a few hundred tiles with signed artwork URLs, 200-600 KiB serialized: more than
# the other listings' per-entry cap, still a fraction of the cache's budget.
HOME_MAX_BYTES = 1536 * 1024


@router.get("/home", response_model=S.Home, tags=["catalog"])
async def home(c: C, p: P, include_adult: IncludeAdult = False) -> dict[str, Any]:
    with listing_scope(p, include_adult):
        # A sync commits throughout: a Home built across one of its commits is served, not kept.
        result = await listing_cached(
            c.db,
            p.profile_id,
            "home",
            (),
            lambda: c.home.home(p.profile_id),
            HOME_TTL_S,
            tolerate_change=True,
            max_entry_bytes=HOME_MAX_BYTES,
        )
        # Kept logos and request state change outside the catalog, so they are added after the cache.
        await c.logos.annotate(result, wait_for=featured_ids(result))
        return await c.requests.annotate(p, result)


@router.get("/sports", response_model=S.SportsPage, tags=["live"])
async def sports(
    c: C,
    p: P,
    language: str | None = None,
    sport: str | None = None,
    q: str | None = Query(None, max_length=200),
    limit: int = Query(40, ge=1, le=100),
    offset: int = Query(0, ge=0),
) -> dict[str, Any]:
    return await sports_on_now(
        c.channels, p.profile_id, language=language, sport=sport, q=q, limit=limit, offset=offset
    )


@router.get("/sports/recordings", response_model=S.SportsRecordingsPage, tags=["catalog"])
async def sports_recording_list(
    c: C,
    p: P,
    response: Response,
    language: str | None = None,
    sport: str | None = None,
    q: str | None = Query(None, max_length=200),
    limit: int = Query(40, ge=1, le=100),
    offset: int = Query(0, ge=0),
) -> dict[str, Any]:
    # New library surface must not bypass centrally enforced profile policy.
    # Fail closed during partial integrations where the service is unavailable.
    policy = getattr(c, "content_policy", None)
    if policy is None:
        raise Forbidden("Content policy service unavailable.", code="content_policy_unavailable")
    response.headers["Cache-Control"] = "private, no-store"
    return await sports_recordings(
        c.catalog,
        p.profile_id,
        allowed_refs=policy.allowed_refs,
        language=language,
        sport=sport,
        q=q,
        limit=limit,
        offset=offset,
    )


@router.get("/sports/events", response_model=S.SportsEventsPage, tags=["live"])
async def sports_event_list(
    c: C,
    p: P,
    date: str | None = Query(None, max_length=10),
    timezone: str = Query("America/New_York", max_length=64),
    days: int = Query(1, ge=1, le=7),
    language: str | None = None,
    sport: str | None = Query(None, max_length=80),
    status: str = Query("all", pattern="^(all|active|current|live|upcoming|replay)$"),
    q: str | None = Query(None, max_length=200),
    replays: bool = True,
    limit: int = Query(40, ge=1, le=100),
    offset: int = Query(0, ge=0),
) -> dict[str, Any]:
    return await sports_events(
        c.channels,
        p.profile_id,
        date=date,
        timezone=timezone,
        days=days,
        language=language,
        sport=sport,
        status=status,
        q=q,
        replays=replays,
        limit=limit,
        offset=offset,
        matchups=c.sports_facts.annotate,
    )


@router.get("/sports/art/{token}", tags=["live"], include_in_schema=False)
async def sports_art(token: str, request: Request, c: C) -> Response:
    """A generated matchup image, behind a signed grant like the hub's other artwork (``/images/{token}``)."""
    d = c.crypto.verify_json(token)
    if not isinstance(d, dict):
        raise NotFound("image not found")
    key = await validate_art_grant(d)
    found = await c.matchup_art.read(key)
    if found is None:
        raise NotFound("image not found")
    body, media_type = found
    return Response(
        body,
        media_type=media_type,
        headers={
            "Cache-Control": cache_control(d),
            "X-Content-Type-Options": "nosniff",
            "Content-Security-Policy": "default-src 'none'; sandbox",
        },
    )


@router.get("/sports/channels", response_model=S.SportsChannelsPage, tags=["live"])
async def sports_channel_list(
    c: C,
    p: P,
    language: str | None = None,
    q: str | None = Query(None, max_length=200),
    limit: int = Query(40, ge=1, le=100),
    offset: int = Query(0, ge=0),
) -> dict[str, Any]:
    return await c.recorder.annotate(
        p, await sports_channels(c.channels, p.profile_id, language=language, q=q, limit=limit, offset=offset)
    )


@router.get("/search", response_model=S.SearchResults, tags=["catalog"])
async def search(
    c: C,
    p: P,
    response: Response,
    q: str = Query("", max_length=200),
    kinds: str | None = None,
    limit: int = Query(TITLE_CAP, ge=1, le=100),
    language: str | None = None,
    source_id: str | None = None,
    include_adult: IncludeAdult = False,
    expand: str | None = Query(None, pattern="^(titles|channels|programmes)(,(titles|channels|programmes))*$"),
    discover: bool = Query(
        True,
        description="false: only what the hub holds (its titles, channels, broadcasts); no remote provider "
        "is asked, so the answer is quick. A client shows that first and the full answer when it arrives.",
    ),
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "private, no-store"
    kind_set = {k.strip() for k in kinds.split(",") if k.strip()} if kinds else None
    q = normalized_query(q) or ""
    if len(q) < MIN_QUERY_LENGTH:
        # Nothing is looked up for a letter: the box is still being typed in.
        return empty_search()
    expanded = frozenset(expand.split(",")) if expand else frozenset()
    with listing_scope(p, include_adult):
        result = await listing_cached(
            c.db,
            p.profile_id,
            "search",
            (q, tuple(sorted(kind_set or [])), limit, language, source_id, tuple(sorted(expanded)), discover),
            lambda: c.catalog.search(
                q,
                p.profile_id,
                kind_set,
                limit,
                language=language,
                source_id=source_id,
                expand=expanded,
                discover=discover,
            ),
        )
    return await c.recorder.annotate(p, await c.requests.annotate(p, result))


async def _title_rows(c: C, id: str) -> list[Any]:
    """The catalog rows behind a title id, for merging the library account's watch state on open."""
    parts = id.split(":", 2)
    if len(parts) != 3:
        return []
    if parts[0] == "lib":
        row = await c.catalog.title_row(parts[1], parts[2])
        return [row] if row is not None else []
    if parts[0] == "tmdb" and parts[1] in ("movie", "tv") and parts[2].isdigit():
        return await c.catalog.rows_for_tmdb(parts[1], int(parts[2]))
    return []


@router.get("/titles/{id}", response_model=S.TitleDetail, tags=["catalog"])
async def title(id: str, c: C, p: P) -> dict[str, Any]:
    await require_watch(c.db, p.permissions, id)
    # Opening a title is when the user linked to the library server's account picks up what
    # they watched there (see ``ProgressService.merge_account_state``); nobody else asks it.
    rows = await _title_rows(c, id)
    await c.progress.merge_account_state(p.profile_id, rows)
    # The rating ceiling answers first, in its own words; then the adult lock, before anything is returned.
    detail = await c.catalog.detail(id, p.profile_id)
    await require_adult(c.db, p, id)
    progress = await c.progress.get(
        p.profile_id,
        id,
        *(c.catalog.item_hub_id(row) for row in rows),
        *(f"lib:{row.source_id}:{row.ext_id}" for row in rows),
    )
    detail["resume_position_ms"] = progress.position_ms if progress and not progress.completed else 0
    detail["ratings"] = await _ratings(c, detail)
    return await c.requests.annotate_detail(p, detail)


async def _ratings(c: C, detail: dict[str, Any]) -> list[dict[str, Any]]:
    """Critic and audience scores of a TMDB-identified film or series; an episode or season has none of its own.

    Asked here alone, never for a tile. A title asked about for the first time waits briefly; see
    ``RatingsService`` for the cache and why the page never waits long or fails for them.
    """
    parts = str(detail.get("id") or "").split(":")
    if len(parts) != 3 or parts[0] != "tmdb" or parts[1] not in ("movie", "tv") or not parts[2].isdigit():
        return []
    if detail.get("kind") not in ("movie", "vod", "show", "series"):
        return []
    return await c.ratings.for_title(parts[1], int(parts[2]), detail.get("release_date"))


@router.get("/titles/{id}/activity", response_model=S.TitleActivity, tags=["catalog"])
async def title_activity(id: str, c: C, p: P, response: Response) -> dict[str, Any]:
    """What the household's profiles did with this title; asked for after the title, so the page never waits."""
    # The same doors as the title itself: whoever may not open it hears nothing about who watched it.
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    response.headers["Cache-Control"] = "private, no-store"
    return await extras.title_activity(c.catalog, id, p.profile_id)


@router.get("/titles/{id}/similar", response_model=S.SimilarTitles, tags=["catalog"])
async def title_similar(id: str, c: C, p: P, response: Response) -> dict[str, Any]:
    """More like this: the metadata provider's recommendations, with what plays here ticked."""
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    response.headers["Cache-Control"] = "private, no-store"
    # A list like any other: adult titles stay out, whatever this session has unlocked.
    with listing_scope(p, False):
        return await c.requests.annotate(p, await extras.similar_titles(c.catalog, id, p.profile_id))


@router.get("/titles/{id}/extras", response_model=S.TitleExtras, tags=["catalog"])
async def title_extras(id: str, c: C, p: P, response: Response) -> dict[str, Any]:
    """Trailers & extras and Ratings & Reviews: asked for after the title, so the page never waits."""
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    response.headers["Cache-Control"] = "private, no-store"
    return await extras.title_videos_reviews(c.catalog, id)


@router.get("/titles/{id}/recap", response_model=S.TitleRecap, tags=["catalog"])
async def title_recap(id: str, c: C, p: P, response: Response) -> dict[str, Any]:
    """The full plot of a film or an episode, spoilers included; asked for after the title, so the page never waits."""
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    response.headers["Cache-Control"] = "private, no-store"
    return await c.recaps.recap(id)


def _person_number(id: str) -> int:
    """``tmdb:person:31`` (the id a cast or crew entry carries) or a bare ``31``."""
    text = id.removeprefix("tmdb:person:")
    if not text.isascii() or not text.isdigit() or int(text) <= 0 or len(text) > 12:
        raise NotFound("Person not found")
    return int(text)


@router.get("/people/{id}", response_model=S.Person, tags=["catalog"])
async def person(id: str, c: C, p: P, response: Response) -> dict[str, Any]:
    """A person page: biography and every acting and crew credit, each saying whether it plays here."""
    response.headers["Cache-Control"] = "private, no-store"
    with listing_scope(p, False):
        return await c.catalog.person(_person_number(id), p.profile_id)


@router.get("/people/{person_id}/credits", response_model=S.ActorFilmography, tags=["catalog"])
async def actor_credits(
    person_id: Annotated[int, Path(gt=0)],
    c: C,
    p: P,
    response: Response,
    kind: str = Query("all", pattern="^(all|movie|tv)$"),
    page: int = Query(1, ge=1, le=500),
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "private, no-store"
    with listing_scope(p, False):
        return await c.catalog.actor_filmography(person_id, p.profile_id, kind, page)


@router.get("/discover/{section}", response_model=S.DiscoveryPage, tags=["catalog"])
async def discover(
    section: str,
    c: C,
    p: P,
    response: Response,
    page: int = Query(1, ge=1, le=500),
    sort: str = Query("popular", pattern="^(popular|rating|newest)$"),
    year: int | None = Query(None, ge=1888, le=2100),
    language: str | None = None,
    source_id: str | None = None,
    actor: int | None = Query(None, gt=0),
    service: str | None = Query(None, min_length=1, max_length=128),
    company: int | None = Query(None, gt=0),
    include_adult: IncludeAdult = False,
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "private, no-store"
    with listing_scope(p, include_adult):
        result = await listing_cached(
            c.db,
            p.profile_id,
            "discover",
            (section, page, sort, year, language, source_id, actor, service, company),
            lambda: c.catalog.discover(
                section,
                p.profile_id,
                page=page,
                sort=sort,
                year=year,
                language=language,
                source_id=source_id,
                actor=actor,
                service=service,
                company=company,
            ),
            ttl=30,
        )
    return await c.requests.annotate(p, result)


@router.get("/browse/{section}", response_model=S.BrowsePage, tags=["catalog"])
async def browse(
    section: str,
    c: C,
    p: P,
    response: Response,
    source_id: str | None = None,
    genre: str | None = None,
    category: str | None = None,
    language: str | None = None,
    q: str | None = Query(None, max_length=200),
    sort: str | None = Query(None, pattern="^(added|title|release|year|rating)$"),
    order: str | None = Query(None, pattern="^(asc|desc)$"),
    page: int = Query(1, ge=1),
    include_adult: IncludeAdult = False,
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "private, no-store"
    q = normalized_query(q)
    with listing_scope(p, include_adult):
        page_result = await listing_cached(
            c.db,
            p.profile_id,
            "browse",
            (section, source_id, genre, category, language, q, sort, order, page),
            lambda: c.catalog.browse(
                section,
                p.profile_id,
                source_id=source_id,
                genre=genre,
                category=category,
                sort=sort,
                order=order,
                page=page,
                language=language,
                q=q,
            ),
            ttl=60,
        )
        # Kept logos change outside the catalog, so they are added after the cache.
        return await c.logos.annotate(page_result)


@router.get("/browse/{section}/jumps", response_model=S.BrowseJumps, tags=["catalog"])
async def browse_jumps(
    section: str,
    c: C,
    p: P,
    response: Response,
    source_id: str | None = None,
    genre: str | None = None,
    category: str | None = None,
    language: str | None = None,
    q: str | None = Query(None, max_length=200),
    sort: str | None = Query(None, pattern="^(added|title|release|year|rating)$"),
    order: str | None = Query(None, pattern="^(asc|desc)$"),
    include_adult: IncludeAdult = False,
) -> dict[str, Any]:
    """Where each letter, year, rating or month starts in the same browse listing, for a side rail."""
    response.headers["Cache-Control"] = "private, no-store"
    q = normalized_query(q)
    with listing_scope(p, include_adult):
        return await listing_cached(
            c.db,
            p.profile_id,
            "browse_jumps",
            (section, source_id, genre, category, language, q, sort, order),
            lambda: c.catalog.browse_jumps(
                section,
                p.profile_id,
                source_id=source_id,
                genre=genre,
                category=category,
                sort=sort,
                order=order,
                language=language,
                q=q,
            ),
            ttl=60,
        )


@router.get("/browse/{section}/categories", tags=["catalog"])
async def browse_categories(
    section: str,
    c: C,
    p: P,
    source_id: str | None = None,
    language: str | None = None,
    q: str | None = Query(None, max_length=200),
    include_adult: IncludeAdult = False,
) -> list[dict[str, Any]]:
    with listing_scope(p, include_adult):
        return await c.catalog.browse_categories(section, p.profile_id, source_id=source_id, language=language, q=q)


@router.get("/browse/{section}/shelves", response_model=S.ShelfList, tags=["catalog"])
async def browse_shelves(
    section: str,
    c: C,
    p: P,
    response: Response,
    source_id: str | None = None,
    language: str | None = None,
    limit_rows: int = Query(12, ge=1, le=40),
    limit_items: int = Query(20, ge=1, le=40),
    include_adult: IncludeAdult = False,
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "private, no-store"
    with listing_scope(p, include_adult):
        shelves = await listing_cached(
            c.db,
            p.profile_id,
            "shelves",
            (section, source_id, language, limit_rows, limit_items),
            lambda: c.catalog.shelves(
                section,
                p.profile_id,
                source_id=source_id,
                language=language,
                limit_rows=limit_rows,
                limit_items=limit_items,
            ),
            ttl=60,
        )
        return await c.logos.annotate(shelves)


@router.get("/browse/{section}/languages", response_model=list[S.LanguageCount], tags=["catalog"])
async def browse_languages(
    section: str, c: C, p: P, source_id: str | None = None, include_adult: IncludeAdult = False
) -> list[dict[str, Any]]:
    with listing_scope(p, include_adult):
        return await c.catalog.browse_languages(section, p.profile_id, source_id)


@router.get("/browse/{section}/genres", tags=["catalog"])
async def browse_genres(
    section: str,
    c: C,
    p: P,
    source_id: str | None = None,
    language: str | None = None,
    category: str | None = None,
    q: str | None = Query(None, max_length=200),
    include_adult: IncludeAdult = False,
) -> list[dict[str, Any]]:
    with listing_scope(p, include_adult):
        return await c.catalog.genre_facets(
            section, p.profile_id, source_id=source_id, language=language, category=category, q=q
        )


# ---------------------------------------------------------------- channels
@router.get("/channels", response_model=S.ChannelList, tags=["live"])
async def channels(
    c: C,
    p: P,
    source_id: str | None = None,
    group: str | None = None,
    language: str | None = None,
    country: str | None = None,
    favorites: bool = False,
    q: str | None = None,
    list_id: str | None = None,
    limit: int | None = Query(None, ge=1, le=500),
    offset: int = Query(0, ge=0),
    has_epg: bool = False,
) -> dict[str, Any]:
    listed = await c.channels.list_channels(
        p.profile_id,
        source_id=source_id,
        group=group,
        language=language,
        country=country,
        favorites=favorites,
        q=q,
        list_id=list_id,
        limit=limit,
        offset=offset,
        has_epg=has_epg,
    )
    return await c.recorder.annotate(p, listed)


@router.get("/channels/entry", response_model=S.LiveProgrammeEntry, tags=["live"])
async def programme_entry(
    channel_id: str,
    start: AwareDatetime,
    c: C,
    p: Annotated[Principal, require("watch.live")],
    bookmark: AwareDatetime | None = None,
) -> dict[str, Any]:
    channel = await c.playback._authorized_channel(p.profile_id, channel_id)
    current = (await c.channels.to_api([channel], p.profile_id))[0].get("now")
    if not current or current["start"] != start:
        return {}
    await c.content_policy.require(p.profile_id, channel_id, at=start)
    bookmark = bookmark or c.proxy.dvr.bookmarks.get(p.profile_id)
    if bookmark is not None and not start <= bookmark < current["stop"]:
        bookmark = None
    first, resume = await c.proxy.retained_positions(channel_id, [start, bookmark])
    recording_id = await c.recorder.entry_recording(p, channel_id, start)
    progress = await c.progress.get(p.profile_id, "rec:" + recording_id) if recording_id else None
    return {
        "recording_id": recording_id,
        "recording_resume_ms": progress.position_ms
        if progress and not progress.completed and progress.position_ms > 0
        else None,
        "buffer_start": start if first else None,
        "buffer_resume": bookmark if resume else None,
    }


@router.get("/channels/lineup/hidden", response_model=list[S.Channel], tags=["live"])
async def hidden_lineup(c: C, p: Annotated[Principal, require("watch.live")]) -> list[dict[str, Any]]:
    return await c.channels.hidden_lineup(p.profile_id)


@router.post("/channels/lineup", status_code=204, tags=["live"])
async def change_lineup(body: S.LineupChange, c: C, p: Annotated[Principal, require("watch.live")]) -> Response:
    await c.channels.change_lineup(p.profile_id, body.channel_id, body.action)
    return Response(status_code=204)


@router.delete("/channels/lineup", status_code=204, tags=["live"])
async def reset_lineup(c: C, p: Annotated[Principal, require("watch.live")]) -> Response:
    await c.channels.reset_lineup(p.profile_id)
    return Response(status_code=204)


@router.get("/channels/groups", response_model=list[S.ChannelGroup], tags=["live"])
async def channel_groups(
    c: C,
    p: P,
    language: str | None = None,
    country: str | None = None,
    source_id: str | None = None,
    q: str | None = None,
    favorites: bool = False,
    include_hidden: bool = False,
) -> list[dict[str, Any]]:
    return await c.channels.groups(
        p.profile_id,
        language=language,
        country=country,
        source_id=source_id,
        q=q,
        favorites=favorites,
        include_hidden=include_hidden,
    )


@router.patch("/channels/groups/{id}", response_model=S.ChannelGroup, tags=["live"])
async def patch_group(id: str, body: S.GroupPatch, c: C, p: SourcesAdmin) -> dict[str, Any]:
    return await c.channels.update_group(id, body.model_dump(exclude_unset=True))


@router.get("/channels/languages", response_model=list[S.LanguageCount], tags=["live"])
async def channel_languages(c: C, p: P) -> list[dict[str, Any]]:
    return await c.channels.languages()


@router.patch("/channels/{id}", response_model=S.Channel, tags=["live"])
async def patch_channel(id: str, body: S.ChannelPatch, c: C, p: SourcesAdmin) -> dict[str, Any]:
    updated = await c.channels.update_channel(id, body.model_dump(exclude_unset=True), p.profile_id)
    return await c.recorder.annotate(p, updated)


@router.get("/epg", response_model=dict[str, list[S.Programme]], tags=["live"])
async def epg(
    c: C,
    p: P,
    channel_ids: str | None = None,
    country: str | None = None,
    from_: datetime | None = Query(None, alias="from"),
    to: datetime | None = None,
) -> dict[str, Any]:
    cids = [x.strip() for x in channel_ids.split(",") if x.strip()] if channel_ids else None
    grid = await c.channels.epg_grid(p.profile_id, cids, from_, to, country=country)
    return await c.recorder.annotate(p, grid)


# ---------------------------------------------------------------- favorites / watchlist / history
@router.get("/favorites", response_model=list[S.Tile], tags=["user"])
async def favorites(c: C, p: P, include_adult: IncludeAdult = False) -> list[dict[str, Any]]:
    ctx = await c.catalog.tile_context(p.profile_id)
    with listing_scope(p, include_adult):
        return await c.catalog.tiles_for_ids(await c.favorites.ids(p.profile_id), ctx)


@router.put("/favorites", status_code=204, tags=["user"])
async def put_favorite(body: S.Favorite, c: C, p: P) -> Response:
    await c.favorites.put(p.profile_id, body.kind, body.id, body.sort)
    return Response(status_code=204)


@router.delete("/favorites", status_code=204, tags=["user"])
async def delete_favorite(c: C, p: P, kind: str, id: str) -> Response:
    await c.favorites.delete(p.profile_id, kind, id)
    return Response(status_code=204)


@router.post("/favorites/reorder", status_code=204, tags=["user"])
async def reorder_favorites(body: list[S.Favorite], c: C, p: P) -> Response:
    await c.favorites.reorder(p.profile_id, [f.model_dump() for f in body])
    return Response(status_code=204)


@router.get("/watchlist", response_model=list[S.Tile], tags=["user"])
async def watchlist(c: C, p: P, include_adult: IncludeAdult = False) -> list[dict[str, Any]]:
    ctx = await c.catalog.tile_context(p.profile_id)
    with listing_scope(p, include_adult):
        return await c.catalog.tiles_for_ids(await c.watchlist.ids(p.profile_id), ctx)


@router.put("/watchlist", status_code=204, tags=["user"])
async def put_watchlist(body: S.WatchlistPut, c: C, p: P) -> Response:
    await c.watchlist.put(p.profile_id, body.id, playable=bool(await c.home.watchlist_audio(p.profile_id, body.id)))
    return Response(status_code=204)


@router.delete("/watchlist", status_code=204, tags=["user"])
async def delete_watchlist(c: C, p: P, id: str) -> Response:
    await c.watchlist.delete(p.profile_id, id)
    return Response(status_code=204)


@router.put("/history/continue-watching", status_code=204, tags=["user"])
async def set_continue_hidden(c: C, p: P, id: str, hidden: bool) -> Response:
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    await c.content_policy.require(p.profile_id, id)
    await c.progress.hide_from_continue(p.profile_id, id, hidden)
    return Response(status_code=204)


@router.get("/history", response_model=list[S.Tile], tags=["user"])
async def history(c: C, p: P, include_adult: IncludeAdult = False) -> list[dict[str, Any]]:
    rows = await c.progress.history(p.profile_id, 60)
    ctx = await c.catalog.tile_context(p.profile_id)
    with listing_scope(p, include_adult):
        return await c.catalog.tiles_for_ids([r.ref_id for r in rows], ctx)


def _bad(msg: str) -> ServiceError:
    return ServiceError(msg)


async def require_library_owner(c: C, p: Principal) -> None:
    from app.infra.models import User
    from app.services.permissions import OWNER_ROLE

    async with c.db.session() as session:
        owner = await session.get(User, p.user_id)
        if owner is None or owner.role_id != OWNER_ROLE:
            raise Forbidden("Only a household owner can change the shared library.")


@router.delete("/library/media", status_code=204, tags=["catalog"])
async def remove_library_media(c: C, p: P, id: str = Query(min_length=1, max_length=256)) -> Response:
    from sqlalchemy.dialects.sqlite import insert

    from app.infra.models import LibraryRemoval
    from app.services import ids
    from app.services.tiles import hub_id_for_title

    await require_library_owner(c, p)
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    if c.content_policy.applies_to(p):
        await c.content_policy.require(p.profile_id, id)
    try:
        ref = ids.parse(id)
    except ValueError as exc:
        raise NotFound("Unknown library title") from exc
    key = id
    aliases = {id}
    rows = []
    if ref.scheme == "lib":
        row = await c.catalog.title_row(ref.a, ref.b)
        if row is None:
            raise NotFound("Title is not in the library")
        rows = [row]
        key = hub_id_for_title(row)
        ref = ids.parse(key)
    if ref.scheme == "tmdb" and ref.a in ("movie", "tv") and ref.b.isdigit():
        rows = await c.catalog.rows_for_tmdb(ref.a, int(ref.b))
    if ref.scheme == "ch":
        await c.channels.channel_by_hub_id(id)
    elif not rows:
        raise NotFound("Title is not in the library")
    aliases.update(ids.lib_id(r.source_id, r.ext_id) for r in rows)
    async with c.db.session() as session:
        await session.execute(
            insert(LibraryRemoval).values(ref_id=key, aliases=sorted(aliases)).on_conflict_do_nothing()
        )
        await session.commit()
    return Response(status_code=204)


@router.put("/library/media", status_code=204, tags=["catalog"])
async def restore_library_media(c: C, p: P, id: str = Query(min_length=1, max_length=256)) -> Response:
    from sqlalchemy import delete, select

    from app.infra.models import LibraryRemoval

    await require_library_owner(c, p)
    async with c.db.session() as session:
        keys = [
            row.ref_id
            for row in (await session.scalars(select(LibraryRemoval))).all()
            if row.ref_id == id or id in row.aliases
        ]
        if keys:
            await session.execute(delete(LibraryRemoval).where(LibraryRemoval.ref_id.in_(keys)))
            await session.commit()
    return Response(status_code=204)
