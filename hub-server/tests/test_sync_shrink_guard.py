"""One bad answer from a provider must not wipe the catalog (and the favorites tied to it)."""

from __future__ import annotations

from typing import Any

import httpx
import pytest
import respx
from sqlalchemy import select

from app.infra.models import Source, SyncRun
from app.services.sources import SHRINK_MIN_PREVIOUS, shrink_reason
from tests.conftest import Api
from tests.test_presentation_sync import MANAGER, add_xtream, panel, titles

CATS = [{"category_id": "1", "category_name": "EN - FILMS"}]


def films(n: int) -> list[dict[str, Any]]:
    return [{"stream_id": i, "name": f"EN - Film {i}", "category_id": "1"} for i in range(1, n + 1)]


class Panel:
    """A panel whose get_vod_streams reply can change between syncs."""

    def __init__(self, vod: Any) -> None:
        self.vod = vod

    def __call__(self, request: httpx.Request) -> httpx.Response:
        return panel(get_vod_categories=CATS, get_vod_streams=self.vod)(request)


async def source_row(api: Api, sid: str) -> Source:
    async with api.c.db.session() as s:
        row = await s.get(Source, sid)
        assert row is not None
        return row


async def last_run(api: Api, sid: str) -> SyncRun:
    async with api.c.db.session() as s:
        q = select(SyncRun).where(SyncRun.source_id == sid).order_by(SyncRun.id.desc()).limit(1)
        return (await s.execute(q)).scalar_one()


@pytest.mark.parametrize(
    ("previous", "current", "pending", "held"),
    [
        (0, 0, None, False),  # a new source may be empty
        (100, 100, None, False),
        (100, 120, None, False),
        (100, 60, None, False),  # a normal cut
        (100, 40, None, True),  # less than half
        (100, 0, None, True),
        (5, 0, None, True),  # empty is suspicious however small the catalog
        (5, 1, None, False),  # small catalogs may shrink freely
        (100, 40, 41, False),  # the same smaller size twice: accepted
        (100, 40, 70, True),  # a different smaller size: still held
        (100, 0, 0, True),  # empty twice is still held; only an admin accepts it
    ],
)
def test_shrink_reason(previous: int, current: int, pending: int | None, held: bool) -> None:
    assert (shrink_reason(previous, current, pending) is not None) is held


@respx.mock
async def test_empty_reply_keeps_catalog_and_favorites(api: Api) -> None:
    p = Panel(films(SHRINK_MIN_PREVIOUS + 10))
    respx.get(f"{MANAGER}/player_api.php").mock(side_effect=p)
    sid = await add_xtream(api, include_series=False)
    assert len(await titles(api, sid)) == SHRINK_MIN_PREVIOUS + 10
    saved = await api.put("/favorites", json={"kind": "movie", "id": f"lib:{sid}:1"})
    assert saved.status_code == 204, saved.text

    p.vod = []
    assert not await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == SHRINK_MIN_PREVIOUS + 10
    row = await source_row(api, sid)
    assert row.status == "error" and "kept the previous catalog" in (row.last_error or "")
    assert row.counts.get("vod") == SHRINK_MIN_PREVIOUS + 10
    run = await last_run(api, sid)
    assert run.status == "error" and run.stats.get("held_back") == 1
    assert len((await api.get("/favorites")).json()) == 1

    # A later good sync clears the error and sweeps as usual.
    p.vod = films(SHRINK_MIN_PREVIOUS + 9)
    assert await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == SHRINK_MIN_PREVIOUS + 9
    row = await source_row(api, sid)
    assert row.status == "ok" and "shrink_pending" not in (row.hints or {})


@respx.mock
async def test_admin_can_accept_an_empty_catalog(api: Api) -> None:
    p = Panel(films(3))
    respx.get(f"{MANAGER}/player_api.php").mock(side_effect=p)
    sid = await add_xtream(api, include_series=False)
    p.vod = []
    assert not await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == 3

    r = await api.post(f"/sources/{sid}/sync", params={"accept_shrink": "true"})
    assert r.status_code == 202, r.text
    await api.c.sync.wait_idle()
    assert await titles(api, sid) == {}
    assert (await source_row(api, sid)).status == "ok"


@respx.mock
async def test_same_smaller_catalog_twice_is_accepted(api: Api) -> None:
    p = Panel(films(40))
    respx.get(f"{MANAGER}/player_api.php").mock(side_effect=p)
    sid = await add_xtream(api, include_series=False)

    p.vod = films(10)
    assert not await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == 40
    assert (await source_row(api, sid)).hints.get("shrink_pending") == 10

    assert await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == 10


@respx.mock
@pytest.mark.parametrize("reply", [{"user_info": {"auth": 0}}, "Service Unavailable", {"error": "busy"}, 0])
async def test_odd_listing_reply_fails_the_sync(api: Api, reply: Any) -> None:
    p = Panel(films(3))
    respx.get(f"{MANAGER}/player_api.php").mock(side_effect=p)
    sid = await add_xtream(api, include_series=False)

    p.vod = reply
    assert not await api.c.sync.sync_source(sid)
    assert len(await titles(api, sid)) == 3
    row = await source_row(api, sid)
    assert row.status == "error" and "get_vod_streams" in (row.last_error or "")
