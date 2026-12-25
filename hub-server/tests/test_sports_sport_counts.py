"""The sports a page counts: every sport under the other filters, whichever sport is picked."""

from __future__ import annotations

import asyncio
from datetime import UTC, datetime, timedelta
from typing import Any

import pytest

from app.services import sports
from app.services.sports import sports_events
from tests.conftest import Api
from tests.test_channel_presentation import add_lineup, stamp
from tests.test_sports_league_feeds import add_listings, listing

NOW = datetime(2026, 12, 25, 18, 35, tzinfo=UTC)
EVERY_SPORT = [
    {"name": "American football", "count": 2},
    {"name": "Basketball", "count": 1},
    {"name": "Field Hockey", "count": 1},
    {"name": "Tennis", "count": 1},
]


async def add_guide(api: Api, at: datetime) -> dict[str, Any]:
    """Three networks' listings around ``at`` and an event channel whose name gives its own sport."""
    hockey = f"(XX) (VANTIX+ 001) | Field Hockey: Northfield at Lakeside {stamp(at - timedelta(minutes=30))}"
    source = await add_lineup(
        api,
        [
            ("harbor", "Sports", "HARBOR SPORTS HD"),
            ("prairie", "Sports", "PRAIRIE NETWORK HD"),
            ("court", "Sports", "CENTRE COURT"),
            ("vantix1", "XX| VANTIX+ EVENTS", hockey),
        ],
    )

    def hours(first: float, last: float) -> tuple[datetime, datetime]:
        return at + timedelta(hours=first), at + timedelta(hours=last)

    await add_listings(
        api,
        source,
        listing("harbor", "College Football: Herons at Lynx", *hours(-1, 2), kind="live"),
        listing("harbor", "NFL Tonight", *hours(3, 4)),
        listing("prairie", "NBA Basketball: Otters at Pelicans", *hours(-0.5, 2), kind="live"),
        listing("court", "Tennis: Harbour Open Final", *hours(1, 3)),
        listing("court", "Tennis Classics", *hours(-2, -1)),
    )
    return source


async def page(api: Api, **kw: Any) -> dict[str, Any]:
    kw = {"date": "2026-12-25", "timezone": "UTC", "language": "all", "status": "active", **kw}
    return await sports_events(api.c.channels, api.profile_id, now=NOW, **kw)


async def test_picking_a_sport_keeps_every_sports_count(api: Api) -> None:
    await add_guide(api, NOW)
    everything = await page(api)
    assert everything["sports"] == EVERY_SPORT and everything["total"] == 5

    # The list is the picked sport's; the counts stay those of the page nothing was picked on. A
    # sport only an event channel names ("Field Hockey") is no different.
    for sport in EVERY_SPORT:
        picked = await page(api, sport=sport["name"])
        assert picked["sports"] == EVERY_SPORT
        assert picked["total"] == sport["count"] == len(picked["events"])
        assert {event["sport"] for event in picked["events"]} == {sport["name"]}

    # A sport with nothing listed is not counted, and takes no other sport's count away.
    nothing = await page(api, sport="Curling")
    assert (nothing["total"], nothing["sports"]) == (0, EVERY_SPORT)


async def test_the_counts_follow_the_other_filters(api: Api) -> None:
    await add_guide(api, NOW)
    live = [{"name": "American football", "count": 1}, {"name": "Basketball", "count": 1}]
    assert (await page(api, status="live"))["sports"] == live
    assert (await page(api, status="live", sport="Basketball"))["sports"] == live
    # Nothing of the picked sport is live: it has no count, the live sports keep theirs.
    tennis = await page(api, status="live", sport="Tennis")
    assert (tennis["total"], tennis["sports"]) == (0, live)

    searched = await page(api, q="otters", sport="Tennis")
    assert (searched["total"], searched["sports"]) == (0, [{"name": "Basketball", "count": 1}])

    # What has ended is counted only where it is listed.
    ended = await page(api, status="all", sport="Basketball")
    assert {"name": "Tennis", "count": 2} in ended["sports"]
    upcoming = await page(api, status="upcoming", sport="Basketball")
    assert upcoming["sports"] == [{"name": "American football", "count": 1}, {"name": "Tennis", "count": 1}]


async def test_a_screen_of_rows_shares_one_count_until_the_guide_changes(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    at = datetime.now(UTC).replace(microsecond=0)
    source = await add_guide(api, at)
    reads: list[str | None] = []
    grouped = sports._grouped_events

    async def counted(*args: Any, **kw: Any) -> Any:
        reads.append(kw["sport"])
        return await grouped(*args, **kw)

    monkeypatch.setattr(sports, "_grouped_events", counted)
    params = {"timezone": "UTC", "language": "all", "status": "active", "days": 2}

    async def get(**more: Any) -> dict[str, Any]:
        response = await api.get("/sports/events", params={**params, **more})
        assert response.status_code == 200, response.text
        body: dict[str, Any] = response.json()
        return body

    everything = await get()
    assert everything["sports"] == EVERY_SPORT

    # A screen asks for a row per sport at once: every answer counts every sport, from one read.
    reads.clear()
    names = [sport["name"] for sport in EVERY_SPORT]
    rows = await asyncio.gather(*(get(sport=name) for name in names))
    assert [row["sports"] for row in rows] == [EVERY_SPORT] * len(names)
    assert [row["total"] for row in rows] == [sport["count"] for sport in EVERY_SPORT]
    assert sorted(reads, key=str) == sorted([None, *names], key=str)
    # So does the request that follows within seconds.
    assert (await get(sport="Tennis"))["sports"] == EVERY_SPORT
    assert reads.count(None) == 1

    # A new listing is counted by the next request, not when the shared answer would have aged out.
    begins = at + timedelta(hours=2)
    await add_listings(api, source, listing("court", "Tennis: Doubles Final", begins, begins + timedelta(hours=1)))
    after = await get(sport="Basketball")
    assert {"name": "Tennis", "count": 2} in after["sports"] and after["total"] == 1
    assert reads.count(None) == 2


async def test_without_replays_nothing_replayed_is_listed_or_counted(api: Api) -> None:
    source = await add_guide(api, NOW)
    begins = NOW + timedelta(hours=1)
    await add_listings(
        api,
        source,
        listing("harbor", "College Football: Herons at Lynx", begins, begins + timedelta(hours=3), kind="replay"),
        listing("court", "Tennis: Harbour Open Final (Replay)", begins, begins + timedelta(hours=2)),
    )
    everything = await page(api)
    assert everything["total"] == 7 and sum(event["replay"] for event in everything["events"]) == 2

    # A screen of live sport: the lists and the counts are those of the page with no replays in the guide.
    live_sport = await page(api, replays=False)
    assert live_sport["sports"] == EVERY_SPORT and live_sport["total"] == 5
    assert not any(event["replay"] for event in live_sport["events"])
    tennis = await page(api, replays=False, sport="Tennis")
    assert (tennis["total"], tennis["sports"]) == (1, EVERY_SPORT)
    # The replays are still there to ask for.
    replayed = await page(api, status="replay")
    assert [event["replay"] for event in replayed["events"]] == [True, True]
    assert (await page(api, status="replay", replays=False))["total"] == 0
