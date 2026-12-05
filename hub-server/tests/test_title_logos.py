"""Clear logos on tiles: the logo a title page chose reaches Home, browse and their heroes.

Every title and every TMDB / fanart.tv answer here is invented and mocked; no network is used.
"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

import httpx
import respx

from app.domain.entities import MetaTitle
from app.infra.models import Source, TitleLogo
from app.services import title_logos
from app.services.title_logos import TitleLogos, featured_ids
from tests.conftest import Api
from tests.test_title_page import title

FANART_LOGO = "https://assets.fanart.tv/fanart/movies/601/hdmovielogo/en.png"
TMDB_LOGO = "https://image.tmdb.org/t/p/w500/lanterns-en.png"


def fake_meta(api: Api, details: Any) -> SimpleNamespace:
    fake = SimpleNamespace(enabled=True, details=details)
    api.c.catalog.meta = fake  # type: ignore[assignment]
    return fake


def fake_fanart(api: Api, logo: str | None = FANART_LOGO, *, enabled: bool = True) -> AsyncMock:
    artwork = AsyncMock(return_value={"logo": logo, "background": None})
    api.c.catalog.fanart = SimpleNamespace(enabled=enabled, artwork=artwork)
    return artwork


async def library(api: Api) -> Api:
    """Three films with TMDB ids and a backdrop: what Home's shelves and hero are built from."""
    async with api.c.db.session() as s:
        s.add(Source(id="catalog", name="Catalog", type="xtream", config_enc="unused", counts={"vod": 3}))
        await s.flush()
        now = datetime.now(UTC)
        for i, (ext, name, tmdb_id) in enumerate(
            [("lanterns", "Paper Lanterns", 601), ("kite", "Kite Season", 602), ("tide", "Low Tide", 603)]
        ):
            s.add(
                title(
                    ext,
                    name,
                    kind="movie",
                    tmdb_id=tmdb_id,
                    year=2024,
                    rating=7.5,
                    group_name="Drama",
                    backdrop=f"https://art.example.test/{ext}.jpg",
                    poster=f"https://art.example.test/{ext}-poster.jpg",
                    added_at=now - timedelta(days=i),
                )
            )
        await s.commit()
    return api


def tiles_of(payload: Any) -> list[dict[str, Any]]:
    found: list[dict[str, Any]] = []

    def walk(value: Any) -> None:
        if isinstance(value, list):
            for item in value:
                walk(item)
        elif isinstance(value, dict):
            if isinstance(value.get("sources"), list) and "kind" in value:
                found.append(value)
            for item in value.values():
                walk(item)

    walk(payload)
    return found


def logos_by_id(payload: Any) -> dict[str, str | None]:
    return {t["id"]: t.get("logo") for t in tiles_of(payload)}


async def stored(api: Api, media_type: str, tmdb_id: int) -> TitleLogo | None:
    async with api.c.db.session() as s:
        return await s.get(TitleLogo, (media_type, tmdb_id))


async def test_a_tile_carries_the_logo_its_title_page_chose(api: Api) -> None:
    await library(api)
    details = AsyncMock(return_value=MetaTitle(601, "movie", "Paper Lanterns", 2024))
    fake_meta(api, details)
    artwork = fake_fanart(api)
    before = (await api.get("/browse/movies/shelves")).json()
    assert logos_by_id(before)["tmdb:movie:601"] is None
    # TMDB has no clear logo for it: the page takes fanart.tv's and keeps it.
    page = (await api.get("/titles/tmdb:movie:601")).json()
    assert page["logo"] == FANART_LOGO
    artwork.assert_awaited_with("movie", 601)
    row = await stored(api, "movie", 601)
    assert row is not None and row.logo == FANART_LOGO and row.source == "fanart" and row.fanart_asked
    # The library tiles of the same title now carry that logo, on shelves, browse and Home (hero included).
    assert logos_by_id((await api.get("/browse/movies/shelves")).json())["tmdb:movie:601"] == FANART_LOGO
    assert logos_by_id((await api.get("/browse/movies")).json())["tmdb:movie:601"] == FANART_LOGO
    home = (await api.get("/home")).json()
    assert {t["id"]: t["logo"] for t in home["hero"]}["tmdb:movie:601"] == FANART_LOGO
    assert logos_by_id(home["rows"])["tmdb:movie:601"] == FANART_LOGO
    # The next visit uses the kept logo even while fanart.tv is down.
    api.c.catalog.fanart = SimpleNamespace(enabled=True, artwork=AsyncMock(side_effect=RuntimeError("down")))
    assert (await api.get("/titles/tmdb:movie:601")).json()["logo"] == FANART_LOGO


async def test_a_tmdb_logo_from_the_title_page_is_kept_too(api: Api) -> None:
    await library(api)
    fake_meta(
        api,
        AsyncMock(
            return_value=MetaTitle(
                601, "movie", "Paper Lanterns", 2024, backdrop="https://image.tmdb.org/b.jpg", logo=TMDB_LOGO
            )
        ),
    )
    artwork = fake_fanart(api)
    assert (await api.get("/titles/tmdb:movie:601")).json()["logo"] == TMDB_LOGO
    artwork.assert_not_awaited()
    row = await stored(api, "movie", 601)
    assert row is not None and row.logo == TMDB_LOGO and row.source == "tmdb"


async def test_home_looks_up_its_featured_titles_at_once_and_queues_the_rest(api: Api) -> None:
    await library(api)
    logos = {601: TMDB_LOGO, 602: None, 603: None}

    async def details(media_type: str, tmdb_id: int) -> MetaTitle:
        return MetaTitle(tmdb_id, media_type, f"Film {tmdb_id}", 2024, logo=logos[tmdb_id])

    fake_meta(api, AsyncMock(side_effect=details))
    artwork = fake_fanart(api, logo=None)
    home = (await api.get("/home")).json()
    hero = {t["id"]: t["logo"] for t in home["hero"]}
    # Featured titles were looked up within Home's short wait: TMDB's logo for one, fanart.tv asked for the others.
    assert hero["tmdb:movie:601"] == TMDB_LOGO
    assert hero["tmdb:movie:602"] is None and hero["tmdb:movie:603"] is None
    assert {call.args for call in artwork.await_args_list} == {("movie", 602), ("movie", 603)}
    # "No logo anywhere" is remembered: the next Home asks nobody again.
    missing = await stored(api, "movie", 602)
    assert missing is not None and missing.logo is None and missing.fanart_asked
    calls = api.c.catalog.meta.details.await_count
    artwork.reset_mock()
    await api.get("/home")
    assert api.c.catalog.meta.details.await_count == calls
    artwork.assert_not_awaited()
    assert not api.c.logos._queue


async def test_the_worker_fills_queued_titles_and_respects_the_remembered_answers(api: Api) -> None:
    await library(api)
    details = AsyncMock(side_effect=lambda mt, tid: MetaTitle(tid, mt, f"Film {tid}", 2024))
    fake_meta(api, details)
    artwork = AsyncMock(side_effect=lambda mt, ext, **kw: {"logo": FANART_LOGO if ext == 601 else None})
    api.c.catalog.fanart = SimpleNamespace(enabled=True, artwork=artwork)
    logos: TitleLogos = api.c.logos
    # The sweep queues the newest library titles; nothing is fetched until the worker runs.
    assert await logos.sweep() == 3
    assert details.await_count == 0
    while await logos.run_once():
        pass
    assert details.await_count == 3 and artwork.await_count == 3
    assert all(call.kwargs == {"strict": True} for call in artwork.await_args_list)
    assert (await stored(api, "movie", 601)).logo == FANART_LOGO  # type: ignore[union-attr]
    assert (await stored(api, "movie", 602)).logo is None  # type: ignore[union-attr]
    # Fresh answers, found or not, are not asked about again.
    assert await logos.sweep() == 0
    payload = {"tiles": [{"id": f"tmdb:movie:{n}", "kind": "movie", "sources": [], "logo": None} for n in (601, 602)]}
    await logos.annotate(payload)
    assert [t["logo"] for t in payload["tiles"]] == [FANART_LOGO, None]
    assert not logos._queue and details.await_count == 3
    # Once "no logo" expires, the title is due again.
    async with api.c.db.session() as s:
        row = await s.get(TitleLogo, ("movie", 602))
        assert row is not None
        row.expires_at = datetime.now(UTC) - timedelta(minutes=1)
        await s.commit()
    assert await logos.sweep() == 1


async def test_a_failed_lookup_is_not_remembered_as_no_logo(api: Api) -> None:
    await library(api)
    fake_meta(api, AsyncMock(return_value=MetaTitle(602, "movie", "Kite Season", 2024)))
    api.c.catalog.fanart = SimpleNamespace(enabled=True, artwork=AsyncMock(side_effect=RuntimeError("down")))
    logos: TitleLogos = api.c.logos
    logos._enqueue(("movie", 602), title_logos.LISTED)
    assert await logos.run_once()
    assert await stored(api, "movie", 602) is None
    # Left alone for a while, not asked again on the next pass.
    logos._enqueue(("movie", 602), title_logos.LISTED)
    assert not await logos.run_once()


async def test_without_a_fanart_key_only_tmdb_is_asked_until_one_is_set(api: Api) -> None:
    await library(api)
    details = AsyncMock(side_effect=lambda mt, tid: MetaTitle(tid, mt, f"Film {tid}", 2024))
    fake_meta(api, details)
    # The real client, with no key: it must make no request at all.
    assert not api.c.catalog.fanart.enabled
    logos: TitleLogos = api.c.logos
    with respx.mock(assert_all_called=False) as mock:
        mock.route(host="webservice.fanart.tv").mock(return_value=httpx.Response(500))
        assert await logos.sweep() == 3
        while await logos.run_once():
            pass
        page = await api.get("/titles/tmdb:movie:603")
    assert page.status_code == 200 and page.json()["logo"] is None
    assert not mock.calls
    assert details.await_count == 4  # three lookups and the title page
    row = await stored(api, "movie", 603)
    assert row is not None and row.logo is None and not row.fanart_asked
    assert await logos.sweep() == 0
    # A key is set: the titles remembered without fanart.tv's answer are looked at again.
    artwork = fake_fanart(api)
    assert await logos.sweep() == 3
    while await logos.run_once():
        pass
    assert artwork.await_count == 3
    assert (await stored(api, "movie", 603)).logo == FANART_LOGO  # type: ignore[union-attr]


async def test_library_ids_and_titles_without_tmdb_ids(api: Api) -> None:
    await library(api)
    await api.c.logos.record("movie", 602, TMDB_LOGO, "tmdb", fanart_asked=False)
    payload = {
        "tiles": [
            {"id": "lib:catalog:kite", "kind": "movie", "sources": [], "logo": None},
            {"id": "lib:catalog:nothing", "kind": "vod", "sources": [], "logo": None},
            {"id": "ch:catalog:1", "kind": "channel", "sources": [], "logo": "https://chan.example.test/1.png"},
        ]
    }
    fake_meta(api, AsyncMock(return_value=None))
    await api.c.logos.annotate(payload)
    assert [t["logo"] for t in payload["tiles"]] == [TMDB_LOGO, None, "https://chan.example.test/1.png"]


def test_featured_ids_are_the_hero_then_the_first_row_start() -> None:
    home = {
        "hero": [{"id": "tmdb:movie:1"}, {"id": "tmdb:movie:2"}],
        "rows": [{"tiles": [{"id": f"lib:s:{n}"} for n in range(6)]}, {"tiles": [{"id": "lib:s:x"}]}],
    }
    assert featured_ids(home) == ["tmdb:movie:1", "tmdb:movie:2", "lib:s:0", "lib:s:1", "lib:s:2"]
    assert featured_ids({"hero": [], "rows": []}) == []
