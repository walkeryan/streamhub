"""A league's game feeds ("NFL Game 07"): the day their titles mean, and one game on every channel that carries it."""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from itertools import pairwise
from typing import Any

import pytest

from app.infra.models import Programme
from app.services import sports
from app.services.sports import feed_alternates, sports_events, sports_on_now
from tests.conftest import Api
from tests.test_channel_presentation import add_lineup, stamp

EASTERN = {"event_timezone": "America/New_York"}
# A Friday afternoon, a quarter of an hour after a guide refresh began its blocks at 18:18:43.
NOW = datetime(2026, 12, 25, 18, 35, tzinfo=UTC)
REFRESHED = datetime(2026, 12, 25, 18, 18, 43, tzinfo=UTC)
GAME = timedelta(minutes=210)


def at(day: int, hour: int, minute: int = 0, month: int = 12, year: int = 2026) -> datetime:
    return datetime(year, month, day, hour, minute, tzinfo=UTC)


def listing(
    epg: str,
    title: str,
    start: datetime,
    stop: datetime,
    description: str | None = None,
    *,
    kind: str | None = None,
    category: str | None = "Sports",
) -> dict[str, Any]:
    return {
        "epg_channel": epg,
        "title": title,
        "start": start,
        "stop": stop,
        "description": description,
        "broadcast_kind": kind,
        "category": category,
    }


async def add_listings(api: Api, source: dict[str, Any], *rows: dict[str, Any]) -> None:
    async with api.c.db.session() as s:
        s.add_all(Programme(feed=source["id"], **row) for row in rows)
        await s.commit()


async def add_feed(api: Api, source: dict[str, Any], epg: str, title: str, category: str | None = "Sports") -> None:
    """A league feed's guide: one title over twelve-hour blocks, from the refresh until the 29th."""
    blocks = [REFRESHED, *(at(26, 6) + timedelta(hours=12 * n) for n in range(7))]
    await add_listings(
        api,
        source,
        *(
            listing(epg, title, start, stop, f"League game feed: {title}", category=category)
            for start, stop in pairwise(blocks)
        ),
    )


async def events(api: Api, now: datetime = NOW, **kw: Any) -> list[dict[str, Any]]:
    kw = {"date": "2026-12-25", "timezone": "America/New_York", "days": 5, "language": "all", **kw}
    return list((await sports_events(api.c.channels, api.profile_id, now=now, **kw))["events"])


def names(event: dict[str, Any]) -> list[str]:
    return [feed["channel_name"] for feed in event["feeds"]]


async def test_a_league_feed_title_names_its_day_by_date_night_or_clock_alone(api: Api) -> None:
    titles = {
        "NFL Game 02": "12/25 1pm Otters at Pelicans",
        "NFL Game 03": "12/26 4:30pm Herons at Lynx",
        "NFL Game 07": "1pm Kestrels at Badgers",
        "NFL Game 15": "SNF 8:20pm Ravens at Stags",
        "NFL Game 16": "MNF 8:15 p.m. Rivermen at Highlanders",
        # Left from last night: the Thursday nearest the guide's blocks is behind every one of them.
        "NFL Game 17": "Thursday 8:15pm Foxes at Owls",
    }
    source = await add_lineup(api, [(name, "League", name) for name in (*titles, "NFL Game 18")], config=EASTERN)
    for name, title in titles.items():
        await add_feed(api, source, name, title)
    await add_feed(api, source, "NFL Game 18", "No event scheduled", category=None)

    listed = await events(api)
    assert [(e["title"], e["start"], e["status"]) for e in listed] == [
        ("Otters at Pelicans", at(25, 18), "current"),  # Friday 1pm Eastern, on now
        ("Herons at Lynx", at(26, 21, 30), "upcoming"),
        ("Kestrels at Badgers", at(27, 18), "upcoming"),  # the NFL's unmarked clock is Sunday's
        ("Ravens at Stags", at(28, 1, 20), "upcoming"),  # Sunday night
        ("Rivermen at Highlanders", at(29, 1, 15), "upcoming"),  # Monday night
    ]
    assert listed == await events(api, sport="American football")
    for event in listed:
        assert (event["sport"], event["league"], event["kind"]) == ("American football", "NFL", "event")
        assert event["stop"] == event["start"] + GAME and event["live_evidence"] and not event["replay"]
        assert len(event["feeds"]) == 1
    on_now = listed[0]
    assert (on_now["away"], on_now["home"], names(on_now)) == ("Otters", "Pelicans", ["NFL Game 02"])
    # The guide block began after the kickoff: a recorder is told the block, a viewer the game.
    assert on_now["feeds"][0]["programme_start"] == REFRESHED

    # Each game is on its own day (the viewer's: Sunday night is Sunday's) and on no other, however
    # long its title stays in the guide.
    for day, games in (("2026-12-26", ["Herons at Lynx"]), ("2026-12-27", ["Kestrels at Badgers", "Ravens at Stags"])):
        assert [e["title"] for e in await events(api, date=day, days=1, status="active")] == games
    assert [e["title"] for e in await events(api, status="live", days=1)] == ["Otters at Pelicans"]
    assert await events(api, now=at(25, 21, 31), status="current") == []
    now_showing = await sports_on_now(api.c.channels, api.profile_id, now=NOW, language="all")
    assert [(i["title"], i["sport"], i["channel_name"]) for i in now_showing["items"]] == [
        ("Otters at Pelicans", "American football", "NFL Game 02")
    ]


async def test_a_game_feed_on_two_channels_and_the_networks_is_one_event(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            # As a provider numbers them: the league's feeds before the local stations.
            ("uhd", "League", "NFL Game 4K"),
            ("feed", "League", "NFL Game 15"),
            ("harbor", "Locals", "HARBOR 21 (WHBR) HD"),
            ("ridge", "Locals", "RIDGE 3 (WRDG) HD"),
            ("event", "Events", "Event Channel 033"),
        ],
        config=EASTERN,
    )
    for epg in ("uhd", "feed"):
        await add_feed(api, source, epg, "SNF 8:20pm Otters at Pelicans")
    hosts = "The Port Linden Pelicans host the Harbor City Otters in NFL regular-season play at Linden Field."
    await add_listings(
        api,
        source,
        listing("harbor", "Live: NFL Football", at(28, 1, 15), at(28, 4, 30), hosts),
        listing("ridge", "Live: NFL Football", at(28, 1, 15), at(28, 4, 30), hosts),
        # An event channel words the same game a third way, and does not say which league.
        listing("event", "Football: Otters vs. Pelicans", at(28, 1), at(28, 4, 30)),
    )
    (game,) = await events(api, sport="American football", status="upcoming")
    assert (game["title"], game["away"], game["home"]) == (
        "Harbor City Otters at Port Linden Pelicans",
        "Harbor City Otters",
        "Port Linden Pelicans",
    )
    assert (game["league"], game["grouping_evidence"], game["live_evidence"]) == (
        "NFL",
        "matching_teams_and_time",
        True,
    )
    # From the first listing's start to the last one's end.
    assert (game["start"], game["stop"]) == (at(28, 1), at(28, 1, 20) + GAME)
    # A screen records the first feed, and a league feed's guide row is a half-day block: the
    # channels whose own programme is the game come first whatever their numbers.
    stations = ["HARBOR 21 (WHBR) HD", "RIDGE 3 (WRDG) HD"]
    assert names(game) == [*stations, "Event Channel 033", "NFL Game 4K", "NFL Game 15"]
    assert [f["channel_number"] for f in game["feeds"]] == [3, 4, 5, 1, 2]
    # A feed that starts with the event needs no start of its own; a league feed's block began hours before.
    own, block = at(28, 1, 15), at(27, 18)
    assert [f.get("programme_start") for f in game["feeds"]] == [own, own, None, block, block]
    # The other listings end before the league's window does: what is left is the same event.
    (late,) = await events(api, now=at(28, 4, 40), sport="American football", status="active")
    assert (late["id"], names(late)) == (game["id"], ["NFL Game 4K", "NFL Game 15"])
    # "Football" is the event channel's word for the NFL's game, not a second game.
    assert await events(api, sport="Football", status="upcoming") == []

    # While it is on, the game is the same one event on every channel, the event channel too, whose
    # own listing does not say it is live: no channel is listed twice.
    (live,) = await events(api, now=at(28, 2), sport="American football", status="live")
    assert names(live) == names(game) and live["status"] == "current"


async def test_a_nickname_joins_two_listings_only_when_one_names_the_league(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("net", "Sports", "HARBOR SPORTS HD"),
            ("event", "Events", "Event Channel 006"),
            ("campus", "Sports", "CAMPUS SPORTS HD"),
            ("valley", "Sports", "VALLEY SPORTS HD"),
        ],
        config=EASTERN,
    )
    tipoff = at(25, 19, 30)
    hosts = "The Port Linden Pelicans host the Harbor City Otters."
    await add_listings(
        api,
        source,
        listing("net", "NBA Basketball", tipoff, tipoff + timedelta(hours=3), hosts),
        listing("event", "Basketball: Otters vs. Pelicans", tipoff, tipoff + timedelta(hours=3)),
        # Two college games at one time: Northfield is not Central Northfield, nor Lakeside Upper Lakeside.
        listing("campus", "College Basketball: Northfield at Lakeside", tipoff, tipoff + timedelta(hours=2)),
        listing(
            "valley", "College Basketball: Central Northfield at Upper Lakeside", tipoff, tipoff + timedelta(hours=2)
        ),
    )
    listed = {e["title"]: e for e in await events(api, sport="Basketball", days=1)}
    assert {title: names(e) for title, e in listed.items()} == {
        "Harbor City Otters at Port Linden Pelicans": ["HARBOR SPORTS HD", "Event Channel 006"],
        "College Basketball: Northfield at Lakeside": ["CAMPUS SPORTS HD"],
        "College Basketball: Central Northfield at Upper Lakeside": ["VALLEY SPORTS HD"],
    }
    joined = listed["Harbor City Otters at Port Linden Pelicans"]
    assert (joined["grouping_evidence"], joined["league"]) == ("matching_teams_and_time", None)

    # The same two sides three hours later are another listing (a replay, a second game), not this one.
    late = tipoff + timedelta(hours=3)
    await add_listings(
        api, source, listing("event", "Basketball: Otters vs. Pelicans", late, late + timedelta(hours=3))
    )
    again = [e for e in await events(api, sport="Basketball", days=1) if "Otters" in e["title"]]
    assert [(e["title"], names(e)) for e in again] == [
        ("Harbor City Otters at Port Linden Pelicans", ["HARBOR SPORTS HD", "Event Channel 006"]),
        ("Basketball: Otters vs. Pelicans", ["Event Channel 006"]),
    ]


async def test_one_network_on_two_channels_lists_a_programme_once(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("endzone-a", "Sports", "ENDZONE NETWORK HD"),
            ("endzone-b", "League", "ENDZONE NETWORK ᴴᴰ"),
            ("ridge", "Sports", "RIDGE SPORTS HD"),
        ],
    )
    await add_listings(
        api,
        source,
        *(
            listing(epg, "NFL Football", at(25, 18), at(25, 21), "From Jan. 18, 2026.", kind="replay")
            for epg in ("endzone-a", "endzone-b", "ridge")
        ),
    )
    listed = sorted(await events(api, days=1, status="current"), key=names)
    assert [(e["title"], e["replay"], e["grouping_evidence"], names(e)) for e in listed] == [
        ("NFL Football", True, "same_source_programme", ["ENDZONE NETWORK HD", "ENDZONE NETWORK ᴴᴰ"]),
        ("NFL Football", True, "same_source_programme", ["RIDGE SPORTS HD"]),
    ]


async def test_a_feed_title_without_a_readable_day_is_still_the_leagues_game(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("ice", "League", "NHL Game 03"),
            ("court", "League", "NBA Game 02"),
            ("late", "League", "NBA Game HD"),
            ("rink", "Locals", "HARBOR 21 (WHBR) HD"),
        ],
        config=EASTERN,
    )
    block = (at(25, 18), at(26, 6))
    await add_listings(
        api,
        source,
        listing("ice", "Otters at Pelicans", *block),
        listing(
            "rink", "Harbor City Otters at Port Linden Pelicans", at(25, 18, 30), at(25, 21, 30), category="NHL Hockey"
        ),
        # A league that plays every day means tonight; the NFL's night marks are not its own.
        listing("court", "7pm Herons at Lynx", *block),
        listing("late", "SNF 8pm Ravens at Stags", *block),
    )
    listed = {e["title"]: e for e in await events(api, days=1)}
    assert {title: (e["sport"], e["league"], e["start"], e["stop"]) for title, e in listed.items()} == {
        "Otters at Pelicans": ("Hockey", "NHL", *block),
        "Herons at Lynx": ("Basketball", "NBA", at(26, 0), at(26, 0) + GAME),
        "SNF 8pm Ravens at Stags": ("Basketball", "NBA", *block),
    }
    # With or without a kickoff, a league feed's guide row is a block: the station's own programme leads.
    assert names(listed["Otters at Pelicans"]) == ["HARBOR 21 (WHBR) HD", "NHL Game 03"]
    # Only a kickoff the title gives is evidence of a live game.
    assert {title: e["live_evidence"] for title, e in listed.items()} == {
        "Otters at Pelicans": False,
        "Herons at Lynx": True,
        "SNF 8pm Ravens at Stags": False,
    }


async def test_a_date_without_a_year_is_the_one_nearest_its_guide_block(api: Api) -> None:
    source = await add_lineup(api, [("court", "League", "NBA Game 02")], config=EASTERN)
    # New Year's Eve in New York: the block starts in December and the game after midnight.
    new_year = at(1, 5, 30, month=1, year=2027)
    await add_listings(
        api, source, listing("court", "1/1 12:30am Otters at Pelicans", at(31, 18), at(1, 6, month=1, year=2027))
    )
    (game,) = await events(api, now=at(31, 20), date="2026-12-31", days=2)
    assert (game["title"], game["start"], game["status"]) == ("Otters at Pelicans", new_year, "upcoming")


async def test_a_game_across_two_guide_blocks_lists_its_channel_once(api: Api) -> None:
    source = await add_lineup(api, [("feed", "League", "NFL Game 07")], config=EASTERN)
    # Sunday 1pm Eastern is 18:00; the guide's blocks change at 18:18:43, during the first quarter.
    change = at(27, 18, 18) + timedelta(seconds=43)
    await add_listings(
        api,
        source,
        listing("feed", "1pm Kestrels at Badgers", change - timedelta(hours=12), change),
        listing("feed", "1pm Kestrels at Badgers", change, change + timedelta(hours=12)),
    )
    for now in (at(27, 17), at(27, 18, 5), at(27, 19)):
        (game,) = await events(api, now=now, date="2026-12-27", days=1, status="active")
        assert (game["start"], game["stop"], names(game)) == (at(27, 18), at(27, 18) + GAME, ["NFL Game 07"])
        # The programme to record is the block that covers most of the game, not the one that ends
        # in its first quarter: before the game, and while that block is still on the air.
        assert game["feeds"][0]["programme_start"] == change


async def test_two_schools_two_games_stay_two_events(api: Api) -> None:
    channels = [(f"plus{n}", "Events", f"Event Channel {n:03d}") for n in range(1, 9)]
    source = await add_lineup(api, [*channels, ("court", "Sports", "CENTRE COURT")])
    tip, later = at(26, 0), at(26, 0, 30)

    def game(epg: str, title: str, start: datetime = tip) -> dict[str, Any]:
        return listing(epg, title, start, start + timedelta(hours=2), category="Basketball")

    await add_listings(
        api,
        source,
        # The men at one school and the women at the other, on the same evening.
        game("plus1", "NCAA Men's Basketball: Harbor State vs. Linden Tech"),
        game("plus2", "NCAA Women's Basketball: Linden Tech vs. Harbor State"),
        # One wording, the sides swapped: the return fixture, or the other team's game.
        game("plus3", "Event Channel: Oakdale vs. Riverton"),
        game("plus4", "Event Channel: Riverton vs. Oakdale", later),
        game("plus5", "Basketball (M): Northfield at Lakeside"),
        game("plus6", "Basketball (W): Lakeside at Northfield"),
        # One game in two wordings: the visitor first on one channel, the home side first on the other.
        game("plus7", "Kestrel College at Badger University"),
        game("court", "College Basketball: Badger University vs. Kestrel College", later),
    )
    listed = await events(api, sport="Basketball", status="upcoming")
    assert sorted((e["title"], names(e)) for e in listed) == [
        ("Basketball (M): Northfield at Lakeside", ["Event Channel 005"]),
        ("Basketball (W): Lakeside at Northfield", ["Event Channel 006"]),
        ("Event Channel: Oakdale vs. Riverton", ["Event Channel 003"]),
        ("Event Channel: Riverton vs. Oakdale", ["Event Channel 004"]),
        ("Kestrel College at Badger University", ["Event Channel 007", "CENTRE COURT"]),
        ("NCAA Men's Basketball: Harbor State vs. Linden Tech", ["Event Channel 001"]),
        ("NCAA Women's Basketball: Linden Tech vs. Harbor State", ["Event Channel 002"]),
    ]


async def test_a_search_finds_a_leagues_game_by_the_league(api: Api) -> None:
    source = await add_lineup(
        api, [("feed", "League", "NFL Game 02"), ("empty", "League", "NFL Game 03")], config=EASTERN
    )
    # Neither the title nor the description of a league feed says whose league it is: its channel does.
    blocks = (REFRESHED, at(26, 6))
    await add_listings(
        api,
        source,
        listing("feed", "12/25 1pm Otters at Pelicans", *blocks, "Game feed 02", category=None),
        listing("empty", "No event scheduled", *blocks, "Game feed 03", category=None),
    )
    for q in ("nfl", "NFL Game", "pelicans"):
        assert [(e["title"], e["league"]) for e in await events(api, q=q)] == [("Otters at Pelicans", "NFL")]
    assert await events(api, q="nba") == []


async def test_a_search_lists_the_game_it_finds_whole(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("harbor", "Locals", "HARBOR 21 (WHBR) HD"),
            ("ridge", "Locals", "RIDGE 9 (WRDG) HD"),
            ("feed2", "League", "NFL Game 02"),
            ("feed15", "League", "NFL Game 15"),
            # An event channel's name gives the kickoff on the provider's clock.
            ("slot", "XX| VANTIX NFL", f"(XX) (VANTIX NFL 001) | Otters at Pelicans {stamp(at(27, 20, 20))}"),
        ],
        config=EASTERN,
    )
    await add_feed(api, source, "feed2", "12/25 1pm Kestrels at Badgers")
    await add_feed(api, source, "feed15", "SNF 8:20pm Otters at Pelicans")
    hosts = "The Port Linden Pelicans host the Harbor City Otters in NFL regular-season play at Linden Field."
    await add_listings(
        api,
        source,
        listing("harbor", "Live: NFL Football", at(28, 1, 15), at(28, 4, 30), hosts),
        listing("ridge", "NFL Football: Otters at Pelicans", at(28, 1), at(28, 5)),
    )
    other, game = await events(api)
    assert (other["title"], names(other)) == ("Kestrels at Badgers", ["NFL Game 02"])
    assert (game["title"], game["league"], names(game)) == (
        "Harbor City Otters at Port Linden Pelicans",
        "NFL",
        ["HARBOR 21 (WHBR) HD", "RIDGE 9 (WRDG) HD", "VANTIX NFL 001", "NFL Game 15"],
    )

    # Each of these is in one listing of the game only: a station's wording, the other station's,
    # the league feed's title, its channel's name, the event channel's name. The game is listed as
    # it is without a search: the same id, title, times, league and channels.
    for q in ("port linden", "Harbor City", "nfl football:", "snf", "NFL Game 15", "vantix"):
        assert await events(api, q=q) == [game], q
    assert await events(api, q="pelicans") == [game]
    assert await events(api, q="nfl game") == [other, game]
    # A search is in one text of a listing, not in two of them between them (a feed's title, then
    # its channel's name), and a game no listing of which has it is not listed, nor are its
    # channels counted as answering.
    for q in ("pelicans nfl", "curling"):
        nothing = await sports_events(
            api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=5, language="all", q=q
        )
        assert (nothing["events"], nothing["coverage"]["channels_with_sports_schedule"]) == ([], 0), q
    # Nor is a game listed for words of a description that are not its sides.
    assert await events(api, q="linden field") == []
    found = await sports_events(
        api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=5, language="all", q="Harbor City"
    )
    assert (found["total"], found["sports"]) == (1, [{"name": "American football", "count": 1}])
    assert found["coverage"]["channels_with_sports_schedule"] == 1 and not found["truncated"]


async def test_a_search_is_cut_short_where_the_page_without_one_is(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    source = await add_lineup(api, [("court", "Sports", "CENTRE COURT")])
    finals = [listing("court", f"Tennis: Final {n}", at(26, n), at(26, n + 1)) for n in range(6)]
    await add_listings(api, source, *finals)

    async def page(**kw: Any) -> tuple[list[str], bool]:
        found = await sports_events(
            api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=5, language="all", **kw
        )
        return [e["title"] for e in found["events"]], found["truncated"]

    assert await page(q="final 5") == (["Tennis: Final 5"], False)
    # The guide is read to the same bound with a search as without one: what lies past it is not
    # found, and the page says it was cut short.
    monkeypatch.setattr(sports, "SCAN_CAP", 4)
    assert await page() == ([f"Tennis: Final {n}" for n in range(4)], True)
    assert await page(q="final 3") == (["Tennis: Final 3"], True)
    assert await page(q="final 5") == ([], True)


STATIONS = [
    ("whbr.one", "Locals", "HARBOR (WHBR)"),
    ("whbr.two", "Locals", "HARBOR 21 (WHBR) PORT LINDEN HD"),
    ("wrdg", "Locals", "HARBOR 3 (WRDG) RIDGEWAY HD"),
    ("ridge", "Sports", "RIDGE SPORTS HD"),
    ("ridge.usa", "Sports", "RIDGE SPORTS USA HD"),
]
PANEL = "The panel looks ahead to tonight's NFL game."


async def tiles(api: Api, *rows: dict[str, Any], **kw: Any) -> list[list[str]]:
    """The channels of each event the stations' ``rows`` make."""
    await add_listings(api, await add_lineup(api, STATIONS), *rows)
    return sorted(names(e) for e in await events(api, **kw))


async def test_one_station_under_two_names_lists_a_programme_once(api: Api) -> None:
    show = ("Live: League Pregame", at(26, 0, 30), at(26, 1))
    listed = await tiles(
        api,
        listing("whbr.one", *show, PANEL),
        listing("whbr.two", *show, PANEL),
        listing("wrdg", *show, "Ridgeway's own hour before tonight's NFL game."),
        status="upcoming",
    )
    # One station is one tile with both of its channels; a station that says something else of its
    # programme is its own.
    assert listed == [["HARBOR (WHBR)", "HARBOR 21 (WHBR) PORT LINDEN HD"], ["HARBOR 3 (WRDG) RIDGEWAY HD"]]


async def test_one_broadcast_on_a_networks_stations_is_one_event(api: Api) -> None:
    show = ("Live: League Pregame", at(26, 0, 30), at(26, 1))
    bowl = ("Live: College Football", at(25, 18), at(25, 21, 30), "Bowl season goes on at Linden Field.")
    source = await add_lineup(api, STATIONS)
    await add_listings(
        api,
        source,
        # A station's second guide channel has no words of its own and stays with its station.
        listing("whbr.one", *show, PANEL),
        listing("whbr.two", *show),
        # A network and its second channel.
        *(listing(epg, *bowl) for epg in ("ridge", "ridge.usa")),
    )
    (alone,) = await events(api, status="upcoming")
    # The same title, time and words in a second city: one event, with the id it had.
    await add_listings(api, source, listing("wrdg", *show, PANEL))
    (pregame,) = await events(api, status="upcoming")
    assert (pregame["id"], len(alone["feeds"])) == (alone["id"], 2)
    assert names(pregame) == ["HARBOR (WHBR)", "HARBOR 21 (WHBR) PORT LINDEN HD", "HARBOR 3 (WRDG) RIDGEWAY HD"]
    assert pregame["grouping_evidence"] == "same_source_programme"
    (game,) = await events(api, status="current")
    assert names(game) == ["RIDGE SPORTS HD", "RIDGE SPORTS USA HD"]
    # A player whose picture stops on one of them is offered the other.
    found = await feed_alternates(api.c.channels, api.profile_id, game["feeds"][0]["channel_id"], now=NOW)
    assert [a["channel_name"] for a in found["alternates"]] == ["RIDGE SPORTS USA HD"]


async def test_stations_that_do_not_say_the_same_of_a_programme_stay_apart(api: Api) -> None:
    slot = (at(26, 0), at(26, 2, 30))
    apart = [["HARBOR 3 (WRDG) RIDGEWAY HD"], ["RIDGE SPORTS HD"]]
    listed = await tiles(
        api,
        # Two games under one label.
        listing("ridge", "Live: NHL Hockey", *slot, "From Harbor Garden in Port Linden."),
        listing("wrdg", "Live: NHL Hockey", *slot, "From Ridgeway Center in Ridgeway."),
        # No words, and words that only repeat the title.
        listing("ridge", "Live: NBA Basketball", *slot),
        listing("wrdg", "Live: NBA Basketball", *slot),
        listing("ridge", "Football: League Live", *slot, "Football: League Live"),
        listing("wrdg", "Football: League Live", *slot, "Football: League Live"),
        # A replay's stock line is the same on any network.
        *(
            listing(epg, "College Football", *slot, "All the action from college football.", kind="replay")
            for epg in ("ridge", "wrdg")
        ),
        # So is a line that stands in for words not written yet: each channel has its own game.
        *(
            listing(epg, title, *slot, words)
            for epg in ("ridge", "wrdg")
            for title, words in (
                ("Live: College Basketball", "Teams TBA."),
                ("Live: NFL Football", "Regional coverage."),
                ("Live: MLB Baseball", "Matchup to be announced."),
            )
        ),
    )
    assert listed == sorted(apart * 7)
    # A player whose picture stops is not sent to the other channel's game.
    on_now = await events(api, now=at(26, 1))
    (ridge,) = [e for e in on_now if e["title"] == "Live: NFL Football" and names(e) == ["RIDGE SPORTS HD"]]
    found = await feed_alternates(api.c.channels, api.profile_id, ridge["feeds"][0]["channel_id"], now=at(26, 1))
    assert found["alternates"] == []


async def test_a_station_keeps_its_events_id_beside_one_that_lists_it_another_way(api: Api) -> None:
    source = await add_lineup(api, STATIONS)
    show = ("League Pregame", at(25, 18), at(25, 19), PANEL)
    await add_listings(api, source, listing("wrdg", *show, kind="live"))
    (alone,) = await events(api)
    # Two more stations list the same programme with the same words, one not marked live and one
    # filed under another sport. An event's id holds both, so neither is the first station's event,
    # and that event is the one it was: in the whole list and among what is live.
    await add_listings(api, source, listing("ridge", *show), listing("whbr.one", *show, kind="live", category="Golf"))
    listed = await events(api)
    assert sorted((e["sport"], e["live_evidence"], names(e)) for e in listed) == [
        ("Golf", True, ["HARBOR (WHBR)"]),
        ("Sports", False, ["RIDGE SPORTS HD"]),
        ("Sports", True, ["HARBOR 3 (WRDG) RIDGEWAY HD"]),
    ]
    assert alone in listed
    assert alone in await events(api, status="live", days=1)


async def test_a_leagues_game_takes_the_listing_filed_under_football_or_sports(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("feed", "League", "NFL Game 05"),
            ("endzone", "Sports", "ENDZONE NETWORK HD"),
            ("harbor", "Sports", "HARBOR SPORTS HD"),
            ("rink", "Sports", "RINK NETWORK HD"),
            *((f"event{n}", "Events", f"Event Channel {n:03d}") for n in (23, 48, 49, 50, 51, 52)),
        ],
        config=EASTERN,
    )
    await add_feed(api, source, "feed", "12/26 4:30pm Otters at Pelicans")
    kickoff, tipoff = at(26, 21, 30), at(27, 1)

    def game(epg: str, title: str, start: datetime, description: str | None = None, **kw: Any) -> dict[str, Any]:
        return listing(epg, title, start, start + timedelta(hours=3), description, **kw)

    await add_listings(
        api,
        source,
        # An event channel does not name the league: "Football", or no sport at all.
        game("event48", "Football: Otters vs. Pelicans", kickoff),
        game("harbor", "NBA Basketball", tipoff, "The Port Linden Lynx host the Harbor City Herons."),
        game("event23", "Event Channel: Herons vs. Lynx (ESP)", tipoff),
        # The same two sides three hours later, and two sides no league's game has.
        game("event49", "Football: Otters vs. Pelicans", kickoff + timedelta(hours=3)),
        game("event50", "Football: Ravens vs. Stags", kickoff),
        # Two named sports are never one game, whatever their sides are called. A listing that
        # could be either league's game is left as it is.
        game("endzone", "NFL Football", kickoff, "The Port Linden Badgers host the Harbor City Kestrels."),
        game("rink", "NHL Hockey", kickoff, "The Port Linden Badgers host the Harbor City Kestrels."),
        game("event51", "Basketball: Kestrels vs. Badgers", kickoff),
        game("event52", "Event Channel: Kestrels vs. Badgers", kickoff),
    )
    listed = await events(api, status="upcoming")
    assert sorted((e["sport"], e["title"], names(e)) for e in listed) == [
        ("American football", "Harbor City Kestrels at Port Linden Badgers", ["ENDZONE NETWORK HD"]),
        ("American football", "Otters at Pelicans", ["Event Channel 048", "NFL Game 05"]),
        ("Basketball", "Basketball: Kestrels vs. Badgers", ["Event Channel 051"]),
        ("Basketball", "Harbor City Herons at Port Linden Lynx", ["HARBOR SPORTS HD", "Event Channel 023"]),
        ("Football", "Football: Otters vs. Pelicans", ["Event Channel 049"]),
        ("Football", "Football: Ravens vs. Stags", ["Event Channel 050"]),
        ("Hockey", "Harbor City Kestrels at Port Linden Badgers", ["RINK NETWORK HD"]),
        ("Sports", "Event Channel: Kestrels vs. Badgers", ["Event Channel 052"]),
    ]
    joined = next(e for e in listed if e["title"] == "Otters at Pelicans")
    assert (joined["league"], joined["grouping_evidence"], joined["start"], joined["stop"]) == (
        "NFL",
        "matching_teams_and_time",
        kickoff,
        kickoff + GAME,
    )
    # A row of one sport is that sport's part of the whole list, and is counted as it is there.
    for sport in ("American football", "Basketball", "Football", "Hockey", "Sports"):
        page = await sports_events(
            api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=5, language="all", sport=sport
        )
        assert page["events"] == [e for e in listed if e["sport"] == sport]
        assert {"name": sport, "count": len(page["events"])} in page["sports"]
    # A page counts the channels with a listing its sport's words are in, as it did before it read
    # more: "Football" its four, not the league's feed nor what is read beside them, and "Sports"
    # (every listing's category here) all but that feed.
    covered = {
        sport: (
            await sports_events(
                api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=5, language="all", sport=sport
            )
        )["coverage"]["channels_with_sports_schedule"]
        for sport in ("Football", "Sports")
    }
    assert covered == {"Football": 4, "Sports": 9}


async def test_the_live_list_has_a_joined_game_as_every_other_list_has_it(api: Api) -> None:
    source = await add_lineup(
        api,
        [("endzone", "Sports", "ENDZONE NETWORK HD"), ("event48", "Events", "Event Channel 048")],
        config=EASTERN,
    )
    kickoff = at(25, 18)
    await add_listings(
        api,
        source,
        # The network names the league and does not say its game is live; the event channel says
        # live and files the game under "Football".
        listing("endzone", "NFL Football", kickoff, kickoff + timedelta(hours=3), "The Pelicans host the Otters."),
        listing("event48", "Football: Otters vs. Pelicans", kickoff, kickoff + timedelta(hours=4), kind="live"),
    )
    (whole,) = await events(api)
    assert (whole["sport"], whole["title"], whole["live_evidence"], names(whole)) == (
        "American football",
        "Otters at Pelicans",
        True,
        ["ENDZONE NETWORK HD", "Event Channel 048"],
    )
    # One game is one card: live, it is the event the whole list and its sport's row have.
    for kw in ({"status": "live"}, {"status": "live", "sport": "American football"}, {"status": "active"}):
        assert await events(api, **kw) == [whole], kw
    for status in ("live", "active", "all"):
        assert await events(api, status=status, sport="Football") == []
    # The channels that say live are still the ones the live page counts as answering.
    page = await sports_events(
        api.c.channels, api.profile_id, now=NOW, date="2026-12-25", language="all", status="live", sport="Football"
    )
    assert (page["sports"], page["coverage"]["channels_with_sports_schedule"]) == (
        [{"name": "American football", "count": 1}],
        1,
    )
    # Nor does a sport's page count a channel for a listing that is read beside it only to be joined.
    page = await sports_events(
        api.c.channels, api.profile_id, now=NOW, date="2026-12-25", language="all", sport="American football"
    )
    assert (page["total"], page["coverage"]["channels_with_sports_schedule"]) == (1, 1)
    # A listing that is on and does not say live is not live because it is read.
    await add_listings(api, source, listing("endzone", "NFL Tonight", kickoff, kickoff + timedelta(hours=1)))
    assert await events(api, status="live") == [whole]
    # Once the network's listing has ended the event channel still shows the same game.
    (late,) = await events(api, now=at(25, 21, 30), status="live")
    assert (late["id"], late["title"], names(late)) == (
        whole["id"],
        "Football: Otters vs. Pelicans",
        ["Event Channel 048"],
    )


def test_the_read_beside_a_sport_admits_what_the_parsers_read_as_two_sides() -> None:
    # A sport's row reads the other sports' listings that may name two sides. What the title and
    # description parsers take for two sides must pass that prefilter, or the row loses a join.
    verbs = (*sports._HOME_FIRST, *sports._EVEN, "visit", "visits", "clash", "face off", "square off")
    assert all(any(word in verb for word in sports._SIDES_WORDS) for verb in verbs)
    for between in (" vs ", " vs. ", " v ", " v. ", " versus ", " at ", " @ "):
        assert any(mark in between for mark in sports._SIDES_TITLE), between


async def test_a_joined_game_keeps_the_leagues_sport_under_the_plain_wording(api: Api) -> None:
    source = await add_lineup(
        api,
        [
            ("endzone", "Sports", "ENDZONE NETWORK HD"),
            *((f"event{n}", "Events", f"Event Channel {n:03d}") for n in (48, 49)),
        ],
        config=EASTERN,
    )
    tipoff = at(25, 19)
    stop = tipoff + timedelta(hours=3)
    await add_listings(
        api,
        source,
        listing("endzone", "NBA Basketball: Lynx at Herons - Opening Night", tipoff, stop),
        listing("event48", "Lynx vs. Herons", tipoff, stop, category="Sports"),
        listing("event49", "Lynx vs. Herons", tipoff, stop, category="Sports"),
    )
    (game,) = await events(api, status="all", days=1)
    assert game["sport"] == "Basketball"
    assert len(game["feeds"]) == 3
    page = await sports_events(
        api.c.channels, api.profile_id, now=NOW, date="2026-12-25", days=1, language="all", sport="Basketball"
    )
    assert [e["id"] for e in page["events"]] == [game["id"]]
    assert page["sports"] == [{"name": "Basketball", "count": 1}]
