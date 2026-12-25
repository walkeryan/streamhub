"""Home is served from the listing cache, and still shows the profile's own changes at once."""

from __future__ import annotations

from typing import Any
from unittest.mock import AsyncMock

import pytest
from sqlalchemy import insert, select
from sqlalchemy.dialects.sqlite import insert as sqlite_insert

from app.domain.entities import MetaTitle, ProviderOffer
from app.infra.models import Availability, Progress, Setting, Source, Title, Watchlist, utcnow
from tests.conftest import Api
from tests.test_home_shelves import rows_for, seed


async def seeded(api: Api) -> None:
    await seed(api, rows_for("New Releases", 4) + rows_for("Drama", 6))


def counting(api: Api, monkeypatch: pytest.MonkeyPatch) -> list[str]:
    calls: list[str] = []
    real = api.c.home.home

    async def home(profile_id: str) -> dict[str, Any]:
        calls.append(profile_id)
        return await real(profile_id)

    monkeypatch.setattr(api.c.home, "home", home)
    return calls


def row(home: dict[str, Any], rid: str) -> list[str]:
    return next(([t["id"] for t in r["tiles"]] for r in home["rows"] if r["id"] == rid), [])


async def test_a_repeated_home_is_served_from_the_cache(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await seeded(api)
    calls = counting(api, monkeypatch)
    first = (await api.get("/home")).json()
    second = (await api.get("/home")).json()
    assert first == second and len(calls) == 1
    # Asking for adult rows is a different listing, never the general one replayed.


async def test_progress_favourites_and_watchlist_show_at_once(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await seeded(api)
    calls = counting(api, monkeypatch)
    home = (await api.get("/home")).json()
    assert row(home, "continue_watching") == [] and row(home, "favorites") == []

    # Playback progress lands in Continue Watching on the next Home, not after the cache expires.
    async with api.c.db.session() as s:
        s.add(
            Progress(
                profile_id=api.profile_id, ref_id="lib:catalog:vod-drama-2", position_ms=60_000, duration_ms=90_000
            )
        )
        await s.commit()
    home = (await api.get("/home")).json()
    assert row(home, "continue_watching") == ["lib:catalog:vod-drama-2"]

    assert (await api.put("/favorites", json={"kind": "vod", "id": "lib:catalog:vod-drama-3"})).status_code == 204
    home = (await api.get("/home")).json()
    assert row(home, "favorites") == ["lib:catalog:vod-drama-3"]

    assert (await api.put("/watchlist", json={"id": "lib:catalog:vod-drama-4"})).status_code == 204
    home = (await api.get("/home")).json()
    assert row(home, "watchlist") == ["lib:catalog:vod-drama-4"]
    assert (await api.delete("/watchlist", params={"id": "lib:catalog:vod-drama-4"})).status_code == 204
    home = (await api.get("/home")).json()
    assert row(home, "watchlist") == []

    # Hiding a row is a layout change of the profile: the next Home leaves it out.
    layout = (await api.get(f"/profiles/{api.profile_id}/home_layout")).json()["rows"]
    hidden = [dict(r, hidden=r["id"] == "favorites") for r in layout]
    assert (await api.put(f"/profiles/{api.profile_id}/home_layout", json={"rows": hidden})).status_code == 200
    home = (await api.get("/home")).json()
    assert "favorites" not in [r["id"] for r in home["rows"]]
    assert len(calls) == 6


async def test_catalog_changes_and_other_profiles(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await seeded(api)
    calls = counting(api, monkeypatch)
    await api.get("/home")
    async with api.c.db.session() as s:
        fresh = {**rows_for("New Releases", 1, age_days=0.001)[0], "ext_id": "fresh", "title": "Fresh arrival"}
        await s.execute(insert(Title), [fresh])
        await s.commit()
    home = (await api.get("/home")).json()
    assert "lib:catalog:fresh" in row(home, "shelf:movies:New Releases")
    assert len(calls) == 2
    # Another profile's progress does not throw this profile's Home away.
    async with api.c.db.session() as s:
        s.add(Progress(profile_id="someone-else", ref_id="lib:catalog:vod-drama-1", position_ms=60_000))
        try:
            await s.commit()
        except Exception:
            await s.rollback()
    await api.get("/home")
    assert len(calls) == 2


async def test_a_channel_listing_keeps_the_cache(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await seeded(api)
    calls = counting(api, monkeypatch)
    await api.get("/home")
    revision = api.c.db.catalog_revisions.version("someone-else")

    async def snapshots() -> int:
        async with api.c.db.session() as s:
            return len(list(await s.scalars(select(Setting.key).where(Setting.key.like("chlist:%")))))

    # A channel listing stores the list a player moves through (as does every live start). That is
    # no change to the catalog: Home stays as it was, for this profile and for every other.
    for offset in (0, 0, 5):
        assert (await api.get("/channels", params={"limit": 5, "offset": offset})).status_code == 200
    assert await snapshots() > 0
    assert api.c.db.catalog_revisions.version("someone-else") == revision
    await api.get("/home")
    assert len(calls) == 1

    # Any other setting written the same way still ends it.
    async with api.c.db.session() as s:
        stmt = sqlite_insert(Setting).values(key="guide_days", value={"days": 3})
        await s.execute(stmt.on_conflict_do_update(index_elements=["key"], set_={"value": stmt.excluded.value}))
        await s.commit()
    assert api.c.db.catalog_revisions.version("someone-else") != revision
    await api.get("/home")
    assert len(calls) == 2


async def test_ready_to_watch_bookkeeping_keeps_the_cache(api: Api) -> None:
    """Recording a watchlist title's availability is derived state, like a navigation snapshot."""
    await seeded(api)
    async with api.c.db.session() as s:
        s.add(Watchlist(profile_id=api.profile_id, ref_id="lib:catalog:vod-drama-1", last_playable=False))
        await s.commit()
    before = api.c.db.catalog_revisions.version(api.profile_id)
    ready = await api.c.watchlist.newly_available(api.profile_id, {"lib:catalog:vod-drama-1": True})
    assert ready == ["lib:catalog:vod-drama-1"]
    assert api.c.db.catalog_revisions.version(api.profile_id) == before
    async with api.c.db.session() as s:
        entry = (await s.scalars(select(Watchlist).where(Watchlist.profile_id == api.profile_id))).one()
        assert entry.last_playable is True and entry.playable_since is not None
        # Anything else about the entry is the profile's own state again.
        entry.ref_id = "lib:catalog:vod-drama-2"
        await s.commit()
    assert api.c.db.catalog_revisions.version(api.profile_id) != before


async def test_trending_never_asks_for_offers_on_the_request(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    async with api.c.db.session() as s:
        s.add(Source(id="plex1", name="Plex", type="plex", config_enc=api.c.crypto.encrypt_json({})))
        await s.flush()
        await s.execute(
            insert(Title),
            [
                dict(
                    source_id="plex1",
                    ext_id="m1",
                    kind="movie",
                    title="The Matrix",
                    norm_title="the matrix",
                    tmdb_id=603,
                    year=1999,
                ),
                # No external id: matched by exact title and year.
                dict(source_id="plex1", ext_id="m2", kind="movie", title="Heat", norm_title="heat", year=1995),
            ],
        )
        await s.commit()
    assert (
        await api.post(
            "/sources", json={"type": "streaming_service", "name": "Netflix", "service_key": "netflix", "config": {}}
        )
    ).status_code == 201
    async with api.c.db.session() as s:
        s.add(
            Availability(
                media_type="movie",
                tmdb_id=603,
                region="US",
                provider_id=8,
                provider_name="Netflix",
                kind="flatrate",
                fetched_at=utcnow(),
            )
        )
        await s.commit()
    tmdb = api.c.home._meta
    monkeypatch.setattr(type(tmdb), "enabled", property(lambda _self: True))
    monkeypatch.setattr(
        tmdb,
        "trending",
        AsyncMock(return_value=[MetaTitle(603, "movie", "The Matrix", 1999), MetaTitle(949, "movie", "Heat", 1995)]),
    )
    monkeypatch.setattr(tmdb, "details", AsyncMock(return_value=None))
    providers = AsyncMock(return_value=[ProviderOffer(8, "Netflix", "flatrate", None)])
    monkeypatch.setattr(tmdb, "watch_providers", providers)

    tiles = await api.c.home.trending(await api.c.catalog.tile_context(api.profile_id))
    badges = {t["id"]: [(b["name"], b["kind"]) for b in t["sources"]] for t in tiles}
    # The library copy plays here, so it leads; the stored offer adds the hand-off badge.
    assert badges["tmdb:movie:603"] == [("Plex", "library"), ("Netflix", "flatrate")]
    assert badges["tmdb:movie:949"] == [("Plex", "library")]
    # Heat's offers were missing: fetched after the answer, in the background, once.
    await asyncio_settle(api)
    assert [call.args[1] for call in providers.await_args_list] == [949]
    await api.c.home.trending(await api.c.catalog.tile_context(api.profile_id))
    await asyncio_settle(api)
    assert providers.await_count == 1


async def asyncio_settle(api: Api) -> None:
    import asyncio

    pending = list(api.c.home._availability._refreshing)
    if pending:
        await asyncio.gather(*pending)
