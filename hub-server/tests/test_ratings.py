"""Critic and audience ratings from MDBList: reading the response, the cache and its lifetimes, failing
soft, the title page's field and the admin key. Every title and score here is invented."""

from __future__ import annotations

import asyncio
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from typing import Any

import httpx
import pytest
import respx

from app.adapters.mdblist.client import MdblistClient, parse_ratings
from app.domain.entities import ExternalRating, RatingsLookup
from app.domain.ports import AdapterContext, RatingsUnavailable
from app.infra.cache import MemoryCache
from app.infra.models import Source, Title, TitleRatings
from app.services import ratings as ratings_module
from app.services.ids import normalise_title
from app.services.ratings import DAILY_BUDGET, RECENT_TTL, TTL, RatingsService, ttl_for
from tests.conftest import Api, http_factory

NOW = datetime(2026, 11, 20, 12, 0, tzinfo=UTC)

MDBLIST_BODY: dict[str, Any] = {
    "title": "Cedar Lane",
    "year": 2019,
    "released": "2019-03-08",
    "type": "movie",
    "imdb_id": "tt0000441",
    "ids": {"imdb": "tt0000441", "tmdb": 4401},
    "score": 81,
    "ratings": [
        {"source": "imdb", "value": 7.8, "score": 78, "votes": 152000, "popular": 900, "url": None},
        {"source": "metacritic", "value": 72, "score": 72, "votes": 41, "url": "https://www.metacritic.com/movie/x"},
        {"source": "metacriticuser", "value": 7.1, "score": 71, "votes": 300},
        {"source": "trakt", "value": 80, "score": 80, "votes": 5000},
        {"source": "letterboxd", "value": 3.9, "score": 78, "votes": 20000},
        {"source": "tomatoes", "value": 93, "score": 93, "votes": 210, "url": "https://evil.example/rt"},
        {"source": "popcorn", "value": None, "score": 85, "votes": 2500},
        {"source": "tmdb", "value": 0, "score": 0, "votes": 0},
        {"source": "rogerebert", "value": 3.5, "score": 70},
        "not a rating",
        {"source": "imdb", "value": 1.0},  # a second entry for one source is ignored
    ],
}


def test_parse_ratings_normalises_and_skips_what_is_unknown_or_empty() -> None:
    found = parse_ratings(MDBLIST_BODY)
    assert found.released == "2019-03-08"
    assert {r.source: (r.value, r.max) for r in found.ratings} == {
        "imdb": (7.8, 10.0),
        "metacritic": (72.0, 100.0),
        "trakt": (80.0, 100.0),
        "letterboxd": (3.9, 5.0),
        "rt_critics": (93.0, 100.0),
        "rt_audience": (85.0, 100.0),  # only the 0-100 score, put back on the source's scale
    }
    by = {r.source: r for r in found.ratings}
    assert by["imdb"].url == "https://www.imdb.com/title/tt0000441/" and by["imdb"].votes == 152000
    assert by["metacritic"].url == "https://www.metacritic.com/movie/x"
    assert by["rt_critics"].url is None  # a link to another site is dropped
    assert parse_ratings(None) == RatingsLookup()
    assert parse_ratings({"ratings": "nope"}) == RatingsLookup()
    assert parse_ratings({"ratings": [{"source": "imdb", "value": 42}]}).ratings == []  # out of range


@pytest.mark.parametrize(
    ("released", "expected"),
    [
        ("2026-11-01", RECENT_TTL),
        ("2026-09-22", RECENT_TTL),
        ("2026-09-20", TTL),
        ("2027-02-01", RECENT_TTL),
        ("1999-01-01", TTL),
        (None, TTL),
        ("garbage", TTL),
    ],
)
def test_ttl_is_a_day_for_recent_titles_and_a_week_otherwise(released: str | None, expected: timedelta) -> None:
    assert ttl_for(released, date(2026, 11, 20)) == expected


def _client(tmp_path: Path, key: str | None = "k") -> MdblistClient:
    return MdblistClient(AdapterContext(http_factory=http_factory, cache=MemoryCache(), data_dir=tmp_path), lambda: key)


async def test_the_client_asks_by_tmdb_id_and_reads_failures(tmp_path: Path) -> None:
    client = _client(tmp_path)
    with respx.mock(assert_all_called=True) as router:
        route = router.get("https://api.mdblist.com/tmdb/show/88").mock(
            return_value=httpx.Response(200, json=MDBLIST_BODY)
        )
        found = await client.ratings("tv", 88)
    assert found is not None and len(found.ratings) == 6
    assert route.calls[0].request.url.params["apikey"] == "k"
    with respx.mock() as router:
        router.get("https://api.mdblist.com/tmdb/movie/1").mock(return_value=httpx.Response(404, json={"error": "x"}))
        router.get("https://api.mdblist.com/tmdb/movie/2").mock(return_value=httpx.Response(200, json={"error": "x"}))
        reset = int((datetime.now(UTC) + timedelta(hours=5)).timestamp())
        router.get("https://api.mdblist.com/tmdb/movie/3").mock(
            return_value=httpx.Response(429, headers={"X-RateLimit-Reset": str(reset)}, json={"error": "Daily"})
        )
        router.get("https://api.mdblist.com/tmdb/movie/4").mock(return_value=httpx.Response(401, json={"error": "k"}))
        router.get("https://api.mdblist.com/tmdb/movie/5").mock(return_value=httpx.Response(502))
        router.get("https://api.mdblist.com/tmdb/movie/6").mock(side_effect=httpx.ConnectTimeout("slow"))
        assert await client.ratings("movie", 1) is None
        assert await client.ratings("movie", 2) is None
        with pytest.raises(RatingsUnavailable) as limited:
            await client.ratings("movie", 3)
        assert limited.value.retry_at == datetime.fromtimestamp(reset, UTC)
        with pytest.raises(RatingsUnavailable) as refused:
            await client.ratings("movie", 4)
        assert refused.value.retry_at is not None
        for broken in (5, 6):
            with pytest.raises(RatingsUnavailable) as failed:
                await client.ratings("movie", broken)
            assert failed.value.retry_at is None
    assert not _client(tmp_path, None).enabled


class FakeProvider:
    """Answers from a script and counts the questions; ``delay`` keeps an answer back."""

    def __init__(self, answer: RatingsLookup | Exception | None = None, delay: float = 0.0) -> None:
        self.answer = answer
        self.delay = delay
        self.enabled = True
        self.calls: list[tuple[str, int]] = []

    async def ratings(self, media_type: str, tmdb_id: int) -> RatingsLookup | None:
        self.calls.append((media_type, tmdb_id))
        if self.delay:
            await asyncio.sleep(self.delay)
        if isinstance(self.answer, Exception):
            raise self.answer
        return self.answer


RT = RatingsLookup(ratings=[ExternalRating("imdb", 7.0, 10.0), ExternalRating("rt_critics", 55.0, 100.0)])


async def _stored(api: Api, media_type: str, tmdb_id: int) -> TitleRatings | None:
    async with api.c.db.session() as s:
        return await s.get(TitleRatings, (media_type, tmdb_id))


async def test_answers_are_cached_until_they_expire(api: Api) -> None:
    provider = FakeProvider(RT)
    service = RatingsService(api.c.db, provider)
    first = await service.for_title("movie", 10, "2001-05-01", now=NOW)
    # Critics first, whatever order the provider used.
    assert [r["source"] for r in first] == ["rt_critics", "imdb"]
    assert await service.for_title("movie", 10, now=NOW + timedelta(days=6)) == first
    assert provider.calls == [("movie", 10)]
    row = await _stored(api, "movie", 10)
    assert row is not None and row.expires_at == NOW + TTL and row.found
    # Stale: the stored answer goes out at once and one refresh runs behind it.
    provider.answer = RatingsLookup(ratings=[ExternalRating("imdb", 8.0, 10.0)])
    stale = await service.for_title("movie", 10, now=NOW + timedelta(days=8))
    assert stale == first
    await asyncio.gather(*service._inflight.values())
    assert await service.for_title("movie", 10, now=NOW + timedelta(days=8)) == [
        {"source": "imdb", "value": 8.0, "max": 10.0, "votes": None, "url": None}
    ]
    assert len(provider.calls) == 2


async def test_recent_titles_and_unknown_titles_are_remembered_too(api: Api) -> None:
    provider = FakeProvider(None)  # MDBList does not know it
    service = RatingsService(api.c.db, provider)
    assert await service.for_title("tv", 20, "2026-11-10", now=NOW) == []
    row = await _stored(api, "tv", 20)
    assert row is not None and not row.found and row.expires_at == NOW + RECENT_TTL
    assert await service.for_title("tv", 20, now=NOW + timedelta(hours=23)) == []
    assert provider.calls == [("tv", 20)]
    # Without a release day of its own, the provider's says how long to keep it.
    provider.answer = RatingsLookup(ratings=[], released="2026-11-01")
    await service.for_title("movie", 21, now=NOW)
    row = await _stored(api, "movie", 21)
    assert row is not None and row.expires_at == NOW + RECENT_TTL


async def test_a_slow_answer_is_not_waited_for_but_still_stored(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(ratings_module, "WAIT_S", 0.05)
    provider = FakeProvider(RT, delay=0.3)
    service = RatingsService(api.c.db, provider)
    assert await service.for_title("movie", 30, now=NOW) == []
    # A second visit while it is still on its way does not ask again.
    assert await service.for_title("movie", 30, now=NOW) == []
    await asyncio.gather(*service._inflight.values())
    assert len(await service.for_title("movie", 30, now=NOW)) == 2
    assert provider.calls == [("movie", 30)]


async def test_failures_fail_soft_and_back_off(api: Api) -> None:
    provider = FakeProvider(RatingsUnavailable("down"))
    service = RatingsService(api.c.db, provider)
    assert await service.for_title("movie", 40, now=NOW) == []
    assert await service.for_title("movie", 40, now=NOW + timedelta(minutes=30)) == []
    assert provider.calls == [("movie", 40)]  # that title is left alone for an hour
    provider.answer = RuntimeError("bug")
    assert await service.for_title("movie", 41, now=NOW) == []
    # A rate limit pauses every title until the time the provider gave.
    provider.answer = RatingsUnavailable("limited", retry_at=NOW + timedelta(hours=3))
    assert await service.for_title("movie", 42, now=NOW) == []
    assert await service.for_title("movie", 43, now=NOW + timedelta(hours=2)) == []
    assert provider.calls[-1] == ("movie", 42)
    # A new key lifts the pause.
    provider.answer = RT
    service.reset()
    assert len(await service.for_title("movie", 43, now=NOW + timedelta(hours=2))) == 2
    assert await _stored(api, "movie", 40) is None


async def test_the_daily_budget_is_never_exceeded(api: Api) -> None:
    provider = FakeProvider(None)
    service = RatingsService(api.c.db, provider)
    service._spent = (NOW.date(), DAILY_BUDGET)
    assert await service.for_title("movie", 50, now=NOW) == []
    assert provider.calls == []
    assert await service.for_title("movie", 50, now=NOW + timedelta(days=1)) == []
    assert provider.calls == [("movie", 50)]


async def test_nothing_is_asked_without_a_key_or_for_other_kinds(api: Api) -> None:
    provider = FakeProvider(RT)
    provider.enabled = False
    service = RatingsService(api.c.db, provider)
    assert await service.for_title("movie", 60, now=NOW) == []
    provider.enabled = True
    assert await service.for_title("person", 60, now=NOW) == []
    assert provider.calls == []


async def test_the_title_page_carries_ratings_and_tiles_do_not(api: Api) -> None:
    provider = FakeProvider(RT)
    api.c.ratings._provider = provider
    async with api.c.db.session() as s:
        s.add(Source(id="box", name="Box", type="xtream", config_enc="unused"))
        await s.flush()
        name = "Cedar Lane"
        s.add(
            Title(source_id="box", ext_id="cl", kind="vod", title=name, norm_title=normalise_title(name), tmdb_id=4401)
        )
        s.add(Title(source_id="box", ext_id="ep", kind="episode", title="Pilot", norm_title="pilot", tmdb_id=4402))
        await s.commit()
    detail = (await api.get("/titles/lib:box:cl")).json()
    assert detail["id"] == "tmdb:movie:4401"
    assert detail["ratings"] == [
        {"source": "rt_critics", "value": 55.0, "max": 100.0},
        {"source": "imdb", "value": 7.0, "max": 10.0},
    ]
    assert (await api.get("/titles/lib:box:ep")).json()["ratings"] == []
    await api.get("/home")
    await api.get("/search", params={"q": "cedar"})
    assert provider.calls == [("movie", 4401)]


async def test_the_admin_sets_the_key_and_settings_say_so(api: Api) -> None:
    assert (await api.get("/settings")).json()["mdblist_api_key_set"] is False
    assert not api.c.ratings.enabled
    r = await api.put("/settings/mdblist_key", json={"api_key": " mdb-key "})
    assert r.status_code == 204, r.text
    assert (await api.get("/settings")).json()["mdblist_api_key_set"] is True
    assert api.c.app_settings.mdblist_key() == "mdb-key" and api.c.ratings.enabled
    await api.c.app_settings.load()  # stored encrypted, read back at start
    assert api.c.app_settings.mdblist_key() == "mdb-key"
    assert (await api.put("/settings/mdblist_key", json={"api_key": ""})).status_code == 204
    assert not api.c.ratings.enabled
    assert (await api.get("/about")).json()["mdblist_attribution"] == "Ratings data by MDBList"
