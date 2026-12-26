"""The sports a page counts: every sport under the other filters, whichever sport is picked."""

from __future__ import annotations

import asyncio
from collections import Counter
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from typing import Any

import pytest

from app.infra import result_cache
from app.infra.models import Setting
from app.services import sports
from app.services.sports import sports_events
from tests.conftest import Api
from tests.people import Member, member
from tests.test_channel_presentation import add_lineup, stamp
from tests.test_sports_league_feeds import add_listings, listing

NOW = datetime(2026, 12, 25, 18, 35, tzinfo=UTC)
EVERY_SPORT = [
    {"name": "American football", "count": 2},
    {"name": "Basketball", "count": 1},
    {"name": "Field Hockey", "count": 1},
    {"name": "Tennis", "count": 1},
]
NAMES = [sport["name"] for sport in EVERY_SPORT]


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


def guide_reads(monkeypatch: pytest.MonkeyPatch) -> list[str | None]:
    """The sport each read of the guide is narrowed to, from here on. ``None`` is a read of every sport."""
    reads: list[str | None] = []
    grouped = sports._grouped_events

    async def counted(*args: Any, **kw: Any) -> Any:
        reads.append(kw["sport"])
        return await grouped(*args, **kw)

    monkeypatch.setattr(sports, "_grouped_events", counted)
    return reads


async def ask(who: Api | Member, **more: Any) -> dict[str, Any]:
    """A screen's request on the hub's own clock: its page with no sport, or the row of one sport."""
    params = {"timezone": "UTC", "language": "all", "status": "active", "days": 2, **more}
    response = await who.get("/sports/events", params=params)
    assert response.status_code == 200, response.text
    body: dict[str, Any] = response.json()
    return body


async def test_the_rows_after_a_page_use_the_count_it_made(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await add_guide(api, datetime.now(UTC).replace(microsecond=0))
    reads = guide_reads(monkeypatch)
    assert (await ask(api))["sports"] == EVERY_SPORT

    # A screen asks for a row per sport at once, then for one more: every answer counts every sport
    # as the page did, and the only read of every sport is the page's own.
    rows = await asyncio.gather(*(ask(api, sport=name) for name in NAMES))
    rows.append(await ask(api, sport="Tennis"))
    assert [row["sports"] for row in rows] == [EVERY_SPORT] * len(rows)
    assert [row["total"] for row in rows] == [*(sport["count"] for sport in EVERY_SPORT), 1]
    assert Counter(reads) == Counter([None, *NAMES, "Tennis"])

    # Only a page with no sport at all counts every sport: an empty one's count is not left for the rows.
    await ask(api, sport="")
    assert (await ask(api, sport="Tennis"))["sports"] == EVERY_SPORT


async def test_rows_asked_at_once_with_no_page_before_them_share_one_count(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    await add_guide(api, datetime.now(UTC).replace(microsecond=0))
    reads = guide_reads(monkeypatch)
    rows = await asyncio.gather(*(ask(api, sport=name) for name in NAMES))
    assert [row["sports"] for row in rows] == [EVERY_SPORT] * len(NAMES)
    assert Counter(reads) == Counter([None, *NAMES])


async def test_what_is_committed_between_rows_does_not_end_the_shared_count(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    await add_guide(api, datetime.now(UTC).replace(microsecond=0))
    reads = guide_reads(monkeypatch)
    revisions = api.c.db.catalog_revisions
    assert (await ask(api, sport="Tennis"))["sports"] == EVERY_SPORT

    # A setting is saved, which commits to the catalog, and a player reports where it is, which
    # commits to the profile. Neither changes what a sport counts.
    catalog, _, personal = revisions.version(api.profile_id)
    async with api.c.db.session() as s:
        s.add(Setting(key="guide_days", value={"days": 3}))
        await s.commit()
    assert revisions.version(api.profile_id)[0] > catalog
    assert (await ask(api, sport="Basketball"))["sports"] == EVERY_SPORT
    report = {"id": "tmdb:movie:123", "position_ms": 1000, "duration_ms": 2000, "state": "playing"}
    assert (await api.post("/playback/progress", json=report)).status_code == 204
    assert revisions.version(api.profile_id)[2] > personal
    assert (await ask(api, sport="Field Hockey"))["sports"] == EVERY_SPORT
    assert reads.count(None) == 1


async def test_a_new_listing_is_counted_by_its_own_sport_at_once_and_by_the_others_after_a_page(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    at = datetime.now(UTC).replace(microsecond=0)
    source = await add_guide(api, at)
    reads = guide_reads(monkeypatch)
    assert (await ask(api))["sports"] == EVERY_SPORT
    begins = at + timedelta(hours=2)
    await add_listings(api, source, listing("court", "Tennis: Doubles Final", begins, begins + timedelta(hours=1)))

    # The picked sport's count is the length of its own list, which is read for every request.
    tennis = await ask(api, sport="Tennis")
    assert tennis["total"] == 2 and {"name": "Tennis", "count": 2} in tennis["sports"]
    # Beside another sport the chip keeps the page's count until the screen asks for its page
    # again, as it does before every set of rows.
    assert (await ask(api, sport="Basketball"))["sports"] == EVERY_SPORT
    with_final = [{**sport, "count": 2} if sport["name"] == "Tennis" else sport for sport in EVERY_SPORT]
    assert (await ask(api))["sports"] == with_final
    assert (await ask(api, sport="Basketball"))["sports"] == with_final
    assert reads.count(None) == 2


async def test_a_shared_count_is_kept_for_its_seconds_and_no_longer(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await add_guide(api, datetime.now(UTC).replace(microsecond=0))
    reads = guide_reads(monkeypatch)
    clock = SimpleNamespace(seconds=0.0, monotonic=lambda: clock.seconds)
    monkeypatch.setattr(result_cache, "time", clock)
    assert (await ask(api))["sports"] == EVERY_SPORT

    # With no page asked for again, a row reads every sport once the page's count has had its time.
    kept = sports.SPORT_COUNTS_TTL
    for seconds, read in ((kept - 1, 1), (kept, 2), (2 * kept - 1, 2)):
        clock.seconds = seconds
        assert (await ask(api, sport="Tennis"))["sports"] == EVERY_SPORT
        assert reads.count(None) == read


async def test_a_page_under_other_filters_leaves_its_count_for_those_filters_only(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    at = datetime.now(UTC).replace(microsecond=0)
    source = await add_guide(api, at)
    begins = at + timedelta(hours=1)
    await add_listings(
        api, source, listing("court", "Tennis: Harbour Open Final (Replay)", begins, begins + timedelta(hours=2))
    )
    reads = guide_reads(monkeypatch)
    with_replay = [{**sport, "count": 2} if sport["name"] == "Tennis" else sport for sport in EVERY_SPORT]
    assert (await ask(api))["sports"] == with_replay

    # The screen's other pages each count something else: a search, what is still to come, another
    # day, another language, the list without replays. None of them is the count of the first
    # page's rows, and each is the count of its own.
    others: list[dict[str, Any]] = [
        {"q": "tennis"},
        {"status": "upcoming"},
        {"date": (at + timedelta(days=3)).date().isoformat(), "days": 1},
        {"language": "en"},
        {"replays": "false"},
    ]
    counted = [(await ask(api, **other))["sports"] for other in others]
    assert with_replay not in counted and counted[4] == EVERY_SPORT
    assert (await ask(api, sport="Basketball"))["sports"] == with_replay
    for other, count in zip(others, counted, strict=True):
        assert (await ask(api, sport="Basketball", **other))["sports"] == count, other
    # A search is the same search however it is typed.
    assert (await ask(api, sport="Basketball", q=" TENNIS "))["sports"] == counted[0]
    assert reads.count(None) == 1 + len(others)


async def test_a_caller_that_names_its_own_moment_shares_no_count(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    at = datetime.now(UTC).replace(microsecond=0)
    await add_guide(api, at)
    reads = guide_reads(monkeypatch)
    kw: dict[str, Any] = {"date": at.date().isoformat(), "timezone": "UTC", "language": "all", "status": "active"}

    async def listed(**more: Any) -> list[dict[str, Any]]:
        # Asked of the service, as the moment can only be named there: one scope for all of these.
        page = await sports_events(api.c.channels, api.profile_id, days=2, **kw, **more)
        found: list[dict[str, Any]] = page["sports"]
        return found

    assert await listed() == EVERY_SPORT
    # Three and a half hours on, one listing is left. A row asked about that moment is counted at
    # it, not given the count the page on the hub's clock left...
    later = at + timedelta(hours=3, minutes=30)
    for sport in (None, "Tennis"):
        assert await listed(now=later, sport=sport) == [{"name": "American football", "count": 1}]
    # ...and a page asked about it leaves no count in place of that one.
    assert await listed(sport="Tennis") == EVERY_SPORT
    assert reads.count(None) == 3


async def test_a_count_is_kept_for_one_profile_and_what_its_user_may_watch(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    await add_guide(api, datetime.now(UTC).replace(microsecond=0))
    viewer = await member(api, "family", name="Viewer")
    lineup = (await viewer.get("/channels", params={"language": "all"})).json()["channels"]
    court = next(channel["id"] for channel in lineup if channel["name"] == "CENTRE COURT")
    assert (await viewer.post("/channels/lineup", json={"channel_id": court, "action": "hide"})).status_code == 204
    reads = guide_reads(monkeypatch)
    assert (await ask(api))["sports"] == EVERY_SPORT

    # The viewer took the tennis channel out of their line-up: their row is counted from that
    # line-up, not from the owner's page, and the owner's rows keep the owner's count.
    no_tennis = [sport for sport in EVERY_SPORT if sport["name"] != "Tennis"]
    assert (await ask(viewer, sport="Basketball"))["sports"] == no_tennis
    assert (await ask(api, sport="Basketball"))["sports"] == EVERY_SPORT
    assert reads.count(None) == 2

    # The same profile, once its user may not watch live television, is not given the count kept
    # while they could.
    assert (await api.patch(f"/users/{viewer.id}", json={"denials": ["watch.live"]})).status_code == 200
    await viewer.refresh()
    assert (await ask(viewer, sport="Basketball"))["sports"] == []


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
