"""Sports listings from the source-scoped guide and from event-slot channel names.

Nothing is inferred: a listing is sport when its own title or category says so, teams are
the two sides a title spells out ("A vs B", "A at B") or, for a sport listing whose title is
only a label ("Live: College Football"), the two its description opens with ("A host B"), and
a game is live when a real programme or a dated slot (``app.services.event_slots``) covers this
moment. A placeholder programme that repeats its channel's name is not a listing at all.
"""

from __future__ import annotations

import hashlib
import logging
import re
from collections import Counter
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import UTC, datetime, time, timedelta
from datetime import date as calendar_date
from functools import lru_cache
from typing import TYPE_CHECKING, Any, NamedTuple
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from sqlalchemy import ColumnElement, Select, and_, func, or_, select, true

from app.infra.models import Channel, Programme, Source
from app.services import ids
from app.services.errors import ServiceError
from app.services.event_slots import (
    DEFAULT_SLOT_CONFIG,
    SLOT_NAME_LIKE,
    SlotConfig,
    display_name,
    is_placeholder,
    network_name,
    parse_event_slot,
    quality_hint,
    slot_programme_id,
)
from app.services.listing_cache import request_scope
from app.services.sports_facts import normalise_name

if TYPE_CHECKING:  # the channel service stamps these facts on its programmes
    from app.services.channels import ChannelService

log = logging.getLogger(__name__)

# Deliberately conservative: channel/group names and descriptions are not sports evidence.
SPORT_RULES = [
    ("American football", r"\b(?:nfl|ncaa\s+football|college football|american football)\b"),
    ("Basketball", r"\b(?:basketball|nba|wnba|ncaa\s+basketball)\b"),
    ("Baseball", r"\b(?:baseball|mlb)\b"),
    ("Hockey", r"\b(?:hockey|nhl)\b"),
    ("Cricket", r"\b(?:cricket|indian premier league|ipl)\b"),
    ("Soccer", r"\b(?:soccer|english premier league|epl|uefa|afc.*champions league|la ?liga|bundesliga)\b"),
    ("Football", r"\bfootball\b"),
    ("Tennis", r"\btennis\b"),
    ("Golf", r"\b(?:golf|pga|lpga)\b"),
    ("Motorsport", r"\b(?:formula 1|formula one|nascar|indycar|motogp|motorsport)\b"),
    ("Rugby", r"\brugby\b"),
    ("Combat sports", r"\b(?:boxing|ufc|mixed martial arts|wrestling)\b"),
    ("Sports", r"\b(?:sports?|sportscenter|sportscentre|athletics|olympics)\b"),
]
PATTERNS = [(name, re.compile(pattern, re.IGNORECASE)) for name, pattern in SPORT_RULES]
# Guide listings sometimes label a delayed broadcast in prose; replay evidence wins over live.
REPLAY = re.compile(
    r"\b(?:replays?|re-?runs?|encore|repeat(?:ed)?|highlights?|rebroadcast|tape[- ]delay(?:ed)?|classic game|"
    r"originally (?:aired|broadcast)|previously (?:shown|broadcast)|recorded earlier)\b",
    re.IGNORECASE,
)

_REPLAY_DESCRIPTION = re.compile(
    r"\b(?:originally (?:aired|broadcast)|previously (?:shown|broadcast)|recorded earlier|"
    r"encore presentation|highlights of|replay of)\b",
    re.IGNORECASE,
)


def _is_replay(title: str, category: str | None, description: str | None, broadcast_kind: str | None) -> bool:
    return broadcast_kind == "replay" or bool(
        REPLAY.search(f"{title} {category or ''}") or _REPLAY_DESCRIPTION.search(description or "")
    )


def classify_sport(title: str, category: str | None) -> str | None:
    text = f"{category or ''} {title}"
    for sport, pattern in PATTERNS:
        if pattern.search(text):
            return sport
    return None


_VERSUS = re.compile(r"\s+(?:vs?\.?|versus)\s+", re.IGNORECASE)
_AT = re.compile(r"\s+(?:at|@)\s+")
# What stands before the first side ("NBA: ", "Live - ", "Tennis | ") and after the second
# (" (Live)", " - Game 3", ": Highlights").
_LEAD = re.compile(r"^.*(?:[:|]|\s[-–])\s+")
_TAIL = re.compile(r"\s*(?:[(\[|]|\s[-–]\s|:\s).*$")
_SIDE_MAX = 60


def split_matchup(title: str) -> list[str]:
    """The two sides a title spells out: "A vs B", "A v B", "A versus B", "A at B", "A @ B".

    A plain title split, for listings already known to be sport. "at" also reads as an
    ordinary word ("Live at the Open"), so there both sides must look like names.
    """
    for pattern, names in ((_VERSUS, False), (_AT, True)):
        parts = pattern.split(title)
        if len(parts) != 2:
            continue
        sides = [_LEAD.sub("", parts[0] + " ").strip(), _TAIL.sub("", parts[1]).strip()]
        if not all(0 < len(side) <= _SIDE_MAX for side in sides) or sides[0].casefold() == sides[1].casefold():
            continue
        if names and not all(side[0].isupper() or side[0].isdigit() for side in sides):
            continue
        return sides
    return []


def matchup_sides(title: str) -> tuple[str | None, str | None]:
    """``(home, away)`` of a title that spells out a matchup: the visitor comes first in "A at B"."""
    teams = split_matchup(title)
    if not teams:
        return None, None
    visiting = len(_VERSUS.split(title)) != 2
    return (teams[1], teams[0]) if visiting else (teams[0], teams[1])


def matchup_teams(title: str, category: str | None) -> list[str]:
    """The teams of a sports listing, when its title names both; otherwise none are guessed."""
    return split_matchup(title) if classify_sport(title, category) is not None else []


# A label-only sport listing names its sides where its description starts: "The No. 20 Kestrels
# (6-3, 4-2 League) host the Badgers (6-3) at Riverside Park." Only that first sentence, only these verbs.
_RECORD = re.compile(r"\s*\([^()]*\)")
# A sentence ends after a lower-case word ("...Seminoles. Pittsburgh"), not after "No." or "St.".
_SENTENCE_END = re.compile(r"(?<=[a-z]{3})[.!?](?:\s|$)")
_SIDE = (
    r"(?:[Tt]he\s+)?(?:undefeated\s+)?(?:(?:[Nn]o\.|#)\s*\d+\s+)?([A-Z0-9][\w.'&-]*(?:\s+(?:[A-Z0-9][\w.'&-]*|of))*)"
)
_HOME_FIRST = ("host", "hosts", "welcome", "welcomes")
_EVEN = (
    *("take on", "takes on", "face off against", "faces off against", "face", "faces"),
    *("meet", "meets", "battle", "battles", "play", "plays"),
)
_VERBS = "|".join(re.escape(v) for v in sorted((*_HOME_FIRST, *_EVEN, "visit", "visits"), key=len, reverse=True))
_LEAD_MATCHUP = re.compile(rf"^\s*{_SIDE}\s+(?P<verb>{_VERBS})\s+{_SIDE}(?P<rest>.*)$")
# "A travel to Pasadena to take on B": B is the side, Pasadena only where they play.
_TRAVEL = re.compile(
    rf"^\s*{_SIDE}\s+(?:travels?|heads?)\s+to\s+[^.]*?\s+to\s+(?:take on|face|meet|play|battle)\s+{_SIDE}(?P<rest>.*)$"
)
# "A and B meet at <ground>": both sides lead the sentence and the verb follows them.
_PAIR = re.compile(rf"^\s*{_SIDE}\s+and\s+{_SIDE}\s+(?:meet|battle|clash|face off|square off|play)(?P<rest>.*)$")
# After "visit X" or "A and B meet" a game goes on with where or when; "visit the Sunshine State
# for a..." is a place, and presenters "meet to discuss".
_WHERE_OR_WHEN = re.compile(r"^(?:$|[,;:]|\s+(?:at|in|on|this|tonight|today)\b)")
# "visit X for an <league> conference game": the sentence ends on the game, so X is the side.
_FOR_A_GAME = re.compile(r"^\s+for\s+an?\s+[^,;:]*\bgame$")
# Capitalised words that end a side without being part of it: "host the Badgers Saturday".
_NOT_A_NAME = re.compile(
    r"(?:\s+(?:of|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday|Tonight|Today|In|On|At))+$"
)


def _side(text: str) -> str | None:
    side = _NOT_A_NAME.sub("", text.rstrip(".'")).strip()
    if not 1 < len(side) <= _SIDE_MAX or side.isdigit() or "'s" in side or "\u2019s" in side:
        return None
    return side


def description_matchup(description: str | None) -> tuple[str, str | None, str | None] | None:
    """``(title, home, away)`` from a description whose first sentence opens with its two sides.

    "A host B" is "B at A" with A at home, "A visit B" and "A travel to <place> to take on B" are
    "A at B", and an even verb ("take on", "face", "meet") is "A vs B" as a title would put it.
    "A and B meet at <ground>" is "A vs B" too: the ground does not say whose it is.
    Rankings and records are not names. Anything else names no sides.
    """
    if not description:
        return None
    sentence = _SENTENCE_END.split(_RECORD.sub("", description[:400]), maxsplit=1)[0]
    travel = _TRAVEL.match(sentence)
    pair = None if travel else _PAIR.match(sentence)
    found = travel or pair or _LEAD_MATCHUP.match(sentence)
    if not found:
        return None
    first, second = _side(found.group(1)), _side(found.group(2 if travel or pair else 3))
    if first is None or second is None or first.casefold() == second.casefold():
        return None
    rest = found.group("rest")
    verb = "travel" if travel else "meet" if pair else found.group("verb")
    if pair and not _WHERE_OR_WHEN.match(rest):
        return None
    if verb in ("visit", "visits") and not (_WHERE_OR_WHEN.match(rest) or _FOR_A_GAME.match(rest)):
        return None
    if verb in _HOME_FIRST:
        return f"{second} at {first}", first, second
    if verb in ("travel", "visit", "visits"):
        return f"{first} at {second}", second, first
    return f"{first} vs {second}", first, second


def listing_matchup(title: str, category: str | None, description: str | None) -> tuple[str, str | None, str | None]:
    """``(shown title, home, away)`` of a sport listing: its own title when that names the sides,
    else the matchup its description opens with, else its title and no sides."""
    home, away = matchup_sides(title)
    if home is not None or classify_sport(title, category) is None:
        return title, home, away
    return description_matchup(description) or (title, None, None)


def sport_listing_clause() -> Any:
    """SQL prefilter: guide rows whose category or title carries a sport word. The classifier decides."""
    text = func.lower(func.coalesce(Programme.category, "") + " " + Programme.title)
    return or_(*(text.like(f"%{word}%") for word in _KEYWORDS))


@lru_cache(maxsize=4096)
def sport_facts(title: str, category: str | None) -> tuple[bool, tuple[str, ...]]:
    """``(is_sport, teams)`` of a guide entry. Cached: a guide page repeats its listings."""
    is_sport = classify_sport(title, category) is not None
    return is_sport, tuple(split_matchup(title)) if is_sport else ()


async def sports_on_now(
    channels: ChannelService,
    profile_id: str,
    *,
    language: str | None = None,
    sport: str | None = None,
    q: str | None = None,
    limit: int = 40,
    offset: int = 0,
    now: datetime | None = None,
) -> dict[str, Any]:
    now = now or datetime.now(UTC)
    eligible, _ = await channels._channel_query(profile_id, language=language)
    ch = eligible.subquery()
    current = (
        select(
            ch.c.id,
            ch.c.source_id,
            ch.c.ext_id,
            ch.c.name,
            ch.c.number,
            Source.name,
            Programme.id,
            Programme.title,
            Programme.category,
            Programme.start,
            Programme.stop,
            Programme.description,
            Programme.broadcast_kind,
        )
        .join(Programme, (Programme.feed == ch.c.source_id) & (Programme.epg_channel == ch.c.epg_id))
        .join(Source, Source.id == ch.c.source_id)
        .where(Programme.start <= now, Programme.stop > now)
        .order_by(Programme.start, Programme.title, ch.c.number, ch.c.id, Programme.id)
    )
    items: list[dict[str, Any]] = []
    counts: Counter[str] = Counter()
    scheduled_channels: set[int] = set()
    total = 0
    term = (q or "").strip().casefold()
    configs = await channels._sources.slot_configs()
    async with channels._db.session() as session:
        eligible_count = int((await session.execute(select(func.count()).select_from(ch))).scalar_one())
        rows = await session.stream(current.execution_options(yield_per=500))
        async for row in rows:
            scheduled_channels.add(row[0])
            game = _game_feed(row[3], row[7], row[9], configs.get(row[1], DEFAULT_SLOT_CONFIG))
            if (
                game
                and game.window
                and not game.window[0] <= now < game.window[1]
                and not _is_replay(row[7], row[8], row[11], row[12])
            ):
                continue
            kind = classify_sport(game.league if game else row[7], row[8])
            # Filler that repeats the channel's name would classify by the channel, not by a listing.
            if kind is None or is_placeholder(row[7], row[3]) or parse_event_slot(row[3]) is not None:
                continue
            shown, _, _ = listing_matchup(game.title if game else row[7], row[8], row[11])
            if term and term not in f"{row[7]} {shown} {row[3]}".casefold():
                continue
            counts[kind] += 1
            if sport and sport != kind:
                continue
            if offset <= total < offset + limit:
                items.append(
                    {
                        "id": f"{row[0]}:{row[6]}",
                        "sport": kind,
                        "programme_id": ids.prog_id(row[6]),
                        "title": shown,
                        "category": row[8],
                        "start": row[9],
                        "stop": row[10],
                        "channel_id": ids.channel_id(row[1], row[2]),
                        "channel_name": display_name(row[3]),
                        "channel_number": row[4],
                        "source_name": row[5],
                    }
                )
            total += 1
    return {
        "as_of": now,
        "items": items,
        "total": total,
        "limit": limit,
        "offset": offset,
        "sports": [{"name": name, "count": count} for name, count in sorted(counts.items())],
        "coverage": {"eligible_channels": eligible_count, "channels_with_current_schedule": len(scheduled_channels)},
    }


# SQL prefilter for the bounded guide read. The word-boundary classifier decides afterwards.
_KEYWORDS = (
    "sport",
    "football",
    "nfl",
    "ncaa",
    "basketball",
    "nba",
    "wnba",
    "baseball",
    "mlb",
    "hockey",
    "nhl",
    "soccer",
    "premier league",
    "uefa",
    "la liga",
    "laliga",
    "champions league",
    "ipl",
    "epl",
    "bundesliga",
    "tennis",
    "golf",
    "pga",
    "formula",
    "nascar",
    "indycar",
    "motogp",
    "cricket",
    "rugby",
    "boxing",
    "ufc",
    "martial arts",
    "wrestling",
    "athletics",
    "olympics",
)
_SPORT_TERMS = {
    "American football": ("nfl", "ncaa", "college football", "american football"),
    "Basketball": ("basketball", "nba", "wnba", "ncaa"),
    "Baseball": ("baseball", "mlb"),
    "Hockey": ("hockey", "nhl"),
    "Soccer": ("soccer", "premier league", "epl", "uefa", "champions league", "la liga", "laliga", "bundesliga"),
    "Football": ("football",),
    "Tennis": ("tennis",),
    "Golf": ("golf", "pga"),
    "Motorsport": ("formula", "nascar", "indycar", "motogp", "motorsport"),
    "Cricket": ("cricket", "indian premier league", "ipl"),
    "Rugby": ("rugby",),
    "Combat sports": ("boxing", "ufc", "martial arts", "wrestling"),
    "Sports": ("sport", "athletics", "olympics"),
}
_LIVE_LABEL = re.compile(r"(?:^live\s*[:\-]|\(live\)|\blive coverage\b)", re.IGNORECASE)
_MATCHUP = re.compile(r"\S.+\s(?:vs?\.?|versus|@)\s.+\S", re.IGNORECASE)
_STATUSES = {"all", "active", "current", "live", "upcoming", "replay"}
SCAN_CAP = 5000
# "2pm Lehigh at Richmond", "MNF 8:15pm Bills at Vikings": an event channel's guide names the game by
# its clock time, in a block that starts hours before it. Such a listing is an event channel's, not a
# network's broadcast.
_CLOCK_LEAD = re.compile(r"^(?:[A-Z]{2,5}\s+)?\d{1,2}(?::\d{2})?\s*[ap]\.?m\.?\s", re.IGNORECASE)


# Dedicated league feeds ("NFL Game 07", "NFL Game 4K") repeat one programme name over long guide
# blocks. The channel names the league; the title names the two sides and, most often, the local
# kickoff: on a weekday ("FRI 3pm A at B"), on a date ("12/25 1pm A at B"), on a night the league
# names ("SNF 8:20pm A at B") or by the clock alone ("1pm A at B").
_LEAGUES = ("NFL", "NBA", "WNBA", "NHL", "MLB")
_GAME_FEED = re.compile(rf"^({'|'.join(_LEAGUES)}) Game (?:[0-9]{{1,3}}|4K|UHD|FHD|HD|SD)$", re.I)
# A listing that names one of these leagues is that league's game: "Live: NFL Football", "NBA Basketball".
_LEAGUE_NAMED = re.compile(rf"\b(?:{'|'.join(_LEAGUES)})\b", re.I)
# A guide that does not name the league files its game under the sport's plain word, or under none:
# "Football: Bengals vs. Colts", "Sports" for "Thunder vs. Timberwolves". Such a listing may be a
# game of these sports, so a read for any one of these sports also holds the others' listings that
# name two sides: a sport's row then shows the events the whole list has for it.
_LEAGUE_SPORTS = frozenset(("American football", "Basketball", "Hockey", "Baseball"))
_FILED_UNDER = {"Football": frozenset(("American football",)), "Sports": _LEAGUE_SPORTS}
_READ_TOGETHER = _LEAGUE_SPORTS | frozenset(_FILED_UNDER)
# SQL prefilter for those listings: what a title that names two sides has between them, and the verbs
# of a description that opens with them (``split_matchup``, ``description_matchup``). The parsers decide.
_SIDES_TITLE = (" vs", " v ", " v. ", " versus ", " at ", " @ ")
_SIDES_WORDS = (
    "host",
    "welcome",
    "take on",
    "takes on",
    "face",
    "meet",
    "battle",
    "play",
    "visit",
    "clash",
    "square off",
)
_KICKOFF = re.compile(
    r"^(?:(?P<weekday>Mon|Tue|Wed|Thu|Fri|Sat|Sun)[a-z]{0,6}\.?\s+"
    r"|(?P<month>1[0-2]|0?[1-9])/(?P<day>3[01]|[12][0-9]|0?[1-9])\s+"
    r"|(?P<night>[TSM]NF)\s+)?"
    r"(?P<hour>1[0-2]|0?[1-9])(?::(?P<minute>[0-5]\d))?\s*(?P<half>[ap])\.?m\.?\s+(?P<game>.+)$",
    re.I,
)
_WEEKDAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
# A broadcast station's call sign, as a line-up brackets it: "FOX 8 (WJW) CLEVELAND HD".
_CALL_SIGN = re.compile(r"\(([KW][A-Z]{2,3})\)")
# A description that stands in for one not written yet says nothing of its programme: "Teams TBA.",
# "Regional coverage." It is the same on any two channels, whatever each of them shows.
_NO_WORDS = re.compile(r"\b(?:tb[acd]|to be (?:announced|determined|confirmed|decided)|regional coverage)\b", re.I)
# The nights the NFL names: Thursday, Sunday and Monday Night Football.
_NIGHTS = {"tnf": 3, "snf": 6, "mnf": 0}
_SUNDAY = 6


@dataclass(frozen=True)
class _GameFeed:
    """What a league feed's guide row says: whose game it is and, when its title gives a clock, when."""

    league: str
    title: str  # the game without its clock: "Packers at Bears"
    window: tuple[datetime, datetime] | None = None  # the advertised kickoff and the game's assumed end


def _game_day(clock: re.Match[str], league: str, today: calendar_date) -> calendar_date | None:
    """The day a game feed's title means, seen from the day its guide block starts (the provider's clock).

    A block is listed only when it covers the kickoff, so it starts within hours of the game: the
    nearest matching day is the game's, and a title left over from last week matches no block.
    """
    if clock["month"]:
        # No year is written: the one that puts the date nearest the block (a January game listed in December).
        days = []
        for year in (today.year - 1, today.year, today.year + 1):
            try:
                days.append(calendar_date(year, int(clock["month"]), int(clock["day"])))
            except ValueError:  # 2/29 outside a leap year
                continue
        return min(days, key=lambda day: abs((day - today).days)) if days else None
    if clock["night"] and league != "NFL":
        return None
    if clock["weekday"]:
        weekday = _WEEKDAYS.index(clock["weekday"][:3].lower())
    elif clock["night"]:
        weekday = _NIGHTS[clock["night"].lower()]
    elif league == "NFL":
        # The NFL's other days carry a mark; a clock alone is a Sunday afternoon game.
        weekday = _SUNDAY
    else:
        return today  # leagues that play every day name tonight's game
    # Nearest matching weekday to the guide block (including midnight crossings).
    return today + timedelta(days=(weekday - today.weekday() + 3) % 7 - 3)


def _game_feed(channel: str, title: str, start: datetime, config: SlotConfig) -> _GameFeed | None:
    """The game a league feed's guide row names, or ``None`` for any other channel or title.

    ``start`` is the guide block's: the kickoff is read on the day nearest to it. A title that names
    two sides without a clock this reads is still the league's game, with no kickoff of its own.
    """
    feed = _GAME_FEED.fullmatch(channel.strip())
    if not feed:
        return None
    league = feed[1].upper()
    clock = _KICKOFF.fullmatch(title.strip())
    game = clock["game"].strip() if clock else title.strip()
    if not split_matchup(game):
        return None
    day = _game_day(clock, league, start.astimezone(config.zone).date()) if clock else None
    if clock is None or day is None:
        return _GameFeed(league, title.strip())
    hour = int(clock["hour"]) % 12 + (12 if clock["half"].lower() == "p" else 0)
    kickoff = datetime.combine(day, time(hour, int(clock["minute"] or 0)), config.zone).astimezone(UTC)
    return _GameFeed(league, game, (kickoff, kickoff + config.duration))


class _Listing(NamedTuple):
    """A guide row that is a sport listing inside the asked window, as far as it can be read alone."""

    row: Any
    game: _GameFeed | None  # a league feed's game
    kind: str  # the sport
    shown: str  # the title: the row's own, or the matchup its description opens with
    home: str | None
    away: str | None
    hit: bool  # the search found it
    replay: bool
    begins: datetime
    ends: datetime
    verified_live: bool
    matchup: bool
    on: tuple[str, str, str]  # its station or, without a matchup, its broadcast: a key of the stations' union
    league_game: bool  # a league's feed lists it, or it names the league


def _event_id(*parts: str) -> str:
    return hashlib.sha256("|".join(parts).encode()).hexdigest()[:24]


def _same_title(title: str) -> str:
    return re.sub(r"\s+", " ", title).strip().casefold()


async def sports_events(
    channels: ChannelService,
    profile_id: str,
    *,
    date: str | None = None,
    timezone: str = "America/New_York",
    days: int = 1,
    language: str | None = None,
    sport: str | None = None,
    status: str = "all",
    q: str | None = None,
    replays: bool = True,
    limit: int = 40,
    offset: int = 0,
    now: datetime | None = None,
    matchups: Callable[[list[dict[str, Any]]], Awaitable[None]] | None = None,
) -> dict[str, Any]:
    """Bounded, source-scoped sports events of ``days`` calendar days from ``date``.

    Two kinds of evidence, neither a sports data feed: guide programmes classified as sport,
    and event slots whose own name carries the game. ``current`` is a programme or a slot
    that covers this moment. A slot whose time has passed is not listed (its name stays for
    weeks); one without a date is listed as a game channel (``kind`` ``channel``) that makes
    no claim about when it plays.

    ``sports`` counts every sport's events under the other filters, whichever sport is picked: a
    screen's sport list is that list, and picking one must not take the others away.

    Without ``replays`` nothing the guide marks or words as a replay is listed or counted: a screen
    of live sport asks for that, and for ``status`` ``replay`` where it shows the replays.

    ``matchups`` (``SportsFacts.annotate``) adds team facts and art to the football games of the
    returned page only. It is bounded and best effort: whatever it cannot do leaves ``matchup`` null.
    """
    clock = now is None  # the hub's own clock, not a moment a caller asks about
    now = now or datetime.now(UTC)
    try:
        zone = ZoneInfo(timezone)
        day = calendar_date.fromisoformat(date) if date else now.astimezone(zone).date()
        if not 1900 <= day.year <= 2100:
            raise ValueError("date outside supported guide range")
    except (ValueError, ZoneInfoNotFoundError) as exc:
        raise ServiceError("Use an ISO date and a valid IANA timezone") from exc
    if status not in _STATUSES:
        raise ServiceError("Unknown sports status filter")
    days = max(1, min(7, days))
    start = datetime.combine(day, time.min, zone).astimezone(UTC)
    stop = datetime.combine(day + timedelta(days=days), time.min, zone).astimezone(UTC)
    listed, eligible_count, scheduled, truncated = await _grouped_events(
        channels,
        profile_id,
        start=start,
        stop=stop,
        now=now,
        language=language,
        sport=sport,
        status=status,
        q=q,
        replays=replays,
    )
    counts = Counter(event["sport"] for event in listed)
    events = [event for event in listed if not sport or event["sport"] == sport]
    if sport:
        # The read above was narrowed to the picked sport and what can join its games. The other
        # sports are counted by a read that is not; the picked one keeps the count of the list it
        # is shown beside.
        counts = Counter(
            await _sport_counts(
                channels,
                profile_id,
                start=start,
                stop=stop,
                now=now,
                clock=clock,
                language=language,
                status=status,
                q=q,
                replays=replays,
            )
        )
        counts[sport] = len(events)
    elif sport is None and clock:
        # The read above is the one that counts every sport: the requests that pick a sport next
        # (a screen's row per sport) are given this count instead of reading the guide again.
        channels._db.result_cache.put(
            _counts_key(profile_id, start, stop, language, status, q, replays), dict(counts), SPORT_COUNTS_TTL
        )
    limit, offset = max(1, min(100, limit)), max(0, offset)
    page = events[offset : offset + limit]
    if matchups is not None:
        try:
            await matchups(page)
        except Exception:  # facts are decoration: the listing answers without them
            log.warning("sports matchups skipped", exc_info=True)
            for event in page:
                event["matchup"] = None
    return {
        "as_of": now,
        "date": day.isoformat(),
        "timezone": timezone,
        "events": page,
        "total": len(events),
        "limit": limit,
        "offset": offset,
        "sports": [{"name": name, "count": count} for name, count in sorted(counts.items()) if count],
        "coverage": {"eligible_channels": eligible_count, "channels_with_sports_schedule": scheduled},
        "truncated": truncated,
    }


# Every sport is counted again for a request that picks one. A screen asks for its page with no sport
# picked again every half minute, and that page leaves the count it made. Its rows (one per sport)
# are asked on their own timer and use that count; where there is none, they share a single read.
# The count is kept for this long whatever is committed meanwhile (a playback report lands between
# a screen's requests): until the next such page or the end of these seconds, another sport's count
# may miss a change to the guide or the line-up, or hold a game that has ended.
SPORT_COUNTS_TTL = 30.0


def _counts_key(
    profile_id: str,
    start: datetime,
    stop: datetime,
    language: str | None,
    status: str,
    q: str | None,
    replays: bool,
) -> tuple[Any, ...]:
    """Where every sport's count under these filters is kept, for this profile and what the request may see."""
    # The search is matched without regard to case; nothing else about it is normalised.
    params = (start.isoformat(), stop.isoformat(), language, status, (q or "").strip().lower(), replays)
    return "sports-counts", profile_id, request_scope(), params


async def _sport_counts(
    channels: ChannelService,
    profile_id: str,
    *,
    start: datetime,
    stop: datetime,
    now: datetime,
    clock: bool,
    language: str | None,
    status: str,
    q: str | None,
    replays: bool,
) -> dict[str, int]:
    """How many events each sport has between ``start`` and ``stop`` with no sport picked.

    With ``clock`` the answer may be one a request of the last seconds was given or left behind:
    these are a screen's counts. A caller that names its own moment gets that moment's count.
    """

    async def count() -> dict[str, int]:
        listed, *_ = await _grouped_events(
            channels,
            profile_id,
            start=start,
            stop=stop,
            now=now,
            language=language,
            sport=None,
            status=status,
            q=q,
            replays=replays,
        )
        return dict(Counter(event["sport"] for event in listed))

    if not clock:
        return await count()
    counts: dict[str, int] = await channels._db.result_cache.get(
        _counts_key(profile_id, start, stop, language, status, q, replays), count, SPORT_COUNTS_TTL
    )
    return counts


# The same game in two wordings starts within this much: a network's block opens before the kickoff
# a league feed advertises, and no second game of the same two sides, nor a replay, can.
SAME_GAME = timedelta(minutes=60)


def _same_team(first: str, second: str, nickname: bool) -> bool:
    """Two spellings of one side: the same name or, with ``nickname``, one that ends in the other
    ("Rams", "Los Angeles Rams").

    Only a league's nicknames are its own, so ``nickname`` is for a game one listing says is a
    league's. Between two other listings "Michigan" is not "Central Michigan": both play on one
    afternoon, and so may "Illinois" and "Northern Illinois".
    """
    if not first or not second:
        return False
    short, long = sorted((first, second), key=len)
    return short == long or (nickname and long.endswith(f" {short}"))


# "NCAA Women's Basketball: A vs B", "Basketball (W): A at B": whose game a matchup title says it is.
_WOMEN = re.compile(r"\(w\)|\bwomen(?:\b|[`'\u2019]?s\b)|\bgirls\b", re.I)
_MEN = re.compile(r"\(m\)|\bmen(?:\b|[`'\u2019]?s\b)|\bboys\b", re.I)
_LEAD_NOISE = re.compile(r"[^\w\s]|\b(?:live|new)\b", re.I)


def _wording(title: str) -> tuple[str, bool, str | None]:
    """What a matchup title says besides its two sides: the words before them ("ncaa basketball"),
    whether the first side is the visitor ("A at B") and whose game it is ("w", "m" or unsaid)."""
    versus = _VERSUS.split(title)
    before = (versus if len(versus) == 2 else _AT.split(title))[0]
    lead = _LEAD.match(before + " ")
    said = _same_title(_LEAD_NOISE.sub(" ", lead.group(0))) if lead else ""
    return said, len(versus) != 2, "w" if _WOMEN.search(title) else "m" if _MEN.search(title) else None


def _plain_matchup(event: dict[str, Any]) -> bool:
    """A title that is its two sides and nothing else: "Rams at Seahawks", not "Football: Week 16 Rams vs. Seahawks"."""
    title, sides = event["title"].strip(), split_matchup(event["title"])
    return bool(sides) and title.startswith(sides[0]) and title.endswith(sides[1])


def _merge_same_games(
    grouped: dict[str, dict[str, Any]], league_games: set[str], slotted: set[str], now: datetime
) -> None:
    """One game listed in two wordings becomes one event with every channel that carries it.

    A league's game feed says "Rams at Seahawks" and the networks' guide "Los Angeles Rams at Seattle
    Seahawks": the same sport, the same two sides, starts within the hour, neither a replay.
    ``league_games`` are the events a listing says are a league's. There a nickname alone names a
    team and the sides may come in either order: two of a league's teams play each other once a day.

    No league vouches for the rest, and two schools meet twice in an evening: the men at one, the
    women at the other. Those listings are one game only when they name the same teams in full, do
    not put different words before them ("NCAA Men's Basketball", "NCAA Women's Basketball"), do not
    say they are different teams' games, and do not swap the sides in one wording ("A vs B" and
    "B vs A" are two games; "A at B" and "B vs A" are one).

    A league's game also takes the listing a guide files under "Football" or "Sports" without naming
    the league ("Football: Bengals vs. Colts"): the league's two sides, a start within the hour. The
    event stays the league's sport. A listing that could be the game of two leagues' sports stays
    its own, and two named sports ("Basketball", "Hockey") are never one game.

    The event keeps its plainest, most carried wording, the earliest start and the latest stop, and
    the league and live evidence any of its listings gives. Its id is the id of the listing that
    ends last, so the event keeps it while its other listings end. It is an event channel's
    (``slotted``) only when all of its listings are. Nothing else is merged: a listing without two
    sides stays as it is.
    """
    games = sorted(
        (e for e in grouped.values() if e["kind"] == "event" and not e["replay"] and e["home"] and e["away"]),
        key=lambda e: (e["sport"], e["start"], e["id"]),
    )
    sides = {e["id"]: (normalise_name(e["home"]), normalise_name(e["away"])) for e in games}
    wording = {e["id"]: _wording(e["title"]) for e in games}
    joined = {e["id"]: e["id"] for e in games}

    def head(key: str) -> str:
        while joined[key] != key:
            joined[key] = key = joined[joined[key]]
        return key

    def same(first: dict[str, Any], second: dict[str, Any]) -> bool:
        league = first["id"] in league_games or second["id"] in league_games
        (a, b), (c, d) = sides[first["id"]], sides[second["id"]]
        straight = _same_team(a, c, league) and _same_team(b, d, league)
        swapped = _same_team(a, d, league) and _same_team(b, c, league)
        if league or not (straight or swapped):
            return straight or swapped
        (said, visitor_first, whose), (other_said, other_visitor_first, other_whose) = (
            wording[first["id"]],
            wording[second["id"]],
        )
        if whose != other_whose or (said and other_said and said != other_said):
            return False
        # Home and away swapped in one wording is the return fixture, or the other team's game.
        return straight or visitor_first != other_visitor_first

    for index, event in enumerate(games):
        for later in range(index + 1, len(games)):
            other = games[later]
            if other["sport"] != event["sport"] or other["start"] - event["start"] > SAME_GAME:
                break  # sorted: every later listing is another sport's, or starts too long after
            if same(event, other):
                joined[head(other["id"])] = head(event["id"])
    league = [e for e in games if e["id"] in league_games and e["sport"] in _LEAGUE_SPORTS]
    for event in games:
        sports = _FILED_UNDER.get(event["sport"])
        if sports is None or event["id"] in league_games:
            continue
        found = {
            head(game["id"])
            for game in league
            if game["sport"] in sports and abs(game["start"] - event["start"]) <= SAME_GAME and same(event, game)
        }
        if len(found) == 1:
            joined[head(event["id"])] = found.pop()
    clusters: dict[str, list[dict[str, Any]]] = {}
    for event in games:
        clusters.setdefault(head(event["id"]), []).append(event)
    for cluster in clusters.values():
        if len(cluster) < 2:
            continue
        kept = max(cluster, key=lambda e: (_plain_matchup(e), len(e["feeds"])))
        lasting = max(cluster, key=lambda e: (e["stop"], e["id"]))["id"]
        event_channels_only = all(e["id"] in slotted for e in cluster)
        kept["sport"] = next((e["sport"] for e in cluster if e["sport"] not in _FILED_UNDER), kept["sport"])
        kept["start"] = min(e["start"] for e in cluster)
        kept["stop"] = max(e["stop"] for e in cluster)
        kept["status"] = "upcoming" if kept["start"] > now else "current" if kept["stop"] > now else "ended"
        kept["live_evidence"] = any(e["live_evidence"] for e in cluster)
        # A league before an event channel's network, which a slot gives in its place.
        named = [league for league in (kept["league"], *(e["league"] for e in cluster)) if league]
        kept["league"] = min(named, key=lambda league: league not in _LEAGUES, default=None)
        kept["grouping_evidence"] = "matching_teams_and_time"
        kept["feeds"] = [f for e in cluster for f in e["feeds"]]
        for event in cluster:
            del grouped[event["id"]]
            slotted.discard(event["id"])
        kept["id"] = lasting
        grouped[lasting] = kept
        if event_channels_only:
            slotted.add(lasting)


def _event_feeds(event: dict[str, Any], now: datetime) -> list[dict[str, Any]]:
    """An event's channels, each once, lowest number first.

    A screen records an event's first feed, and the recorder records that feed's guide row. A league
    feed's row is a half-day block, not the game, so a channel whose own programme is the game comes
    before every league feed, whatever their numbers. A channel that lists the game in two guide
    blocks keeps the one that covers most of it; of two that cover as much, the one on now, then
    the earlier. ``programme_start`` is the feed's own guide start where that is not the event's.
    """

    def covered(entry: dict[str, Any]) -> timedelta:
        return min(entry["_span"][1], event["stop"]) - max(entry["_span"][0], event["start"])

    chosen: dict[str, dict[str, Any]] = {}
    for entry in sorted(
        event["feeds"],
        key=lambda f: (-covered(f).total_seconds(), not f["_span"][0] <= now < f["_span"][1], f["_span"][0]),
    ):
        chosen.setdefault(entry["channel_id"], entry)
    feeds = sorted(chosen.values(), key=lambda f: (f["_block"], f["channel_number"], f["channel_id"]))
    for entry in feeds:
        del entry["_block"], entry["_hit"]
        own = entry.pop("_span")[0]
        if own != event["start"]:
            entry["programme_start"] = own
    return feeds


async def _grouped_events(
    channels: ChannelService,
    profile_id: str,
    *,
    start: datetime,
    stop: datetime,
    now: datetime,
    language: str | None,
    sport: str | None,
    status: str,
    q: str | None,
    replays: bool = True,
) -> tuple[list[dict[str, Any]], int, int, bool]:
    """``(events, eligible channels, channels with a sports schedule, truncated)`` between ``start`` and ``stop``.

    Every event the profile may see, in listing order, each with its feeds in channel order: the
    Sports screen pages these, and a player asks which of them its channel is a feed of.
    """
    eligible, _ = await channels._channel_query(profile_id, language=language)
    ch = eligible.subquery()
    text = func.lower(func.coalesce(Programme.category, "") + " " + Programme.title)
    game_feed = or_(*(func.lower(ch.c.name).like(f"{league.lower()} game %") for league in _LEAGUES))
    query: Select[Any] = (
        select(
            ch.c.id,
            ch.c.source_id,
            ch.c.ext_id,
            ch.c.name,
            ch.c.language,
            Source.name,
            Programme.id,
            Programme.title,
            Programme.category,
            Programme.start,
            Programme.stop,
            Programme.epg_channel,
            ch.c.number,
            Programme.description,
            Programme.broadcast_kind,
        )
        .join(Programme, (Programme.feed == ch.c.source_id) & (Programme.epg_channel == ch.c.epg_id))
        .join(Source, Source.id == ch.c.source_id)
        .where(
            Programme.stop > start,
            Programme.start < stop,
            or_(sport_listing_clause(), game_feed),
            # Filler rows are dropped before the cap; the exact comparison below collapses whitespace too.
            func.lower(func.trim(Programme.title)) != func.lower(func.trim(ch.c.name)),
        )
        .order_by(Programme.start, Programme.title, Programme.feed, Programme.id, ch.c.id)
    )
    # A slot names its own sport ("Field Hockey"); only the classifier's sports narrow the guide read.
    guide_sport = sport is None or sport in _SPORT_TERMS
    # A league's game takes listings filed under another sport, and a listing that fits the games of
    # two sports joins neither: the read of one of those sports holds the listings of the others
    # that may name two sides. Nothing else of theirs can change what the picked sport lists, so its
    # row is that sport's part of the whole list. Such a read is larger than the sport's own (a week
    # of one household's guide: Hockey 251 rows to 902, American football 445 to 984) and never
    # larger than the read of the page with no sport picked (1789 rows there), so it is cut short
    # by the scan cap only where that page is.
    together = _READ_TOGETHER - {sport} if sport in _READ_TOGETHER else frozenset()
    own: ColumnElement[bool] = true()  # whether a row is in the picked sport's own read
    if sport and guide_sport:
        own = or_(game_feed, *(text.like(f"%{word}%") for word in _SPORT_TERMS[sport]))
        wanted = own
        if together:
            beside = or_(*(text.like(f"%{word}%") for name in sorted(together) for word in _SPORT_TERMS[name]))
            heading = func.lower(Programme.title)
            opening = func.lower(func.coalesce(Programme.description, ""))
            sides = or_(
                *(heading.like(f"%{mark}%") for mark in _SIDES_TITLE),
                *(opening.like(f"%{verb}%") for verb in _SIDES_WORDS),
            )
            wanted = or_(own, beside & sides)
        query = query.where(wanted)
    # The live list reads every listing that is on, not only those that say they are live: a game is
    # live when any of its listings that are on says so, and is made of the listings that are on
    # now (one that begins later joins it in the other lists). What is not live is dropped after
    # the merge.
    says_live: ColumnElement[bool] = true()
    if status == "live":
        says_live = or_(
            game_feed,
            Programme.broadcast_kind == "live",
            text.like("%live%"),
            func.lower(func.coalesce(Programme.description, "")).like("live coverage%"),
        )
    if status == "replay":
        replay_text = func.lower(func.coalesce(Programme.description, "") + " " + text)
        query = query.where(
            or_(
                Programme.broadcast_kind == "replay",
                *(
                    replay_text.like(f"%{word}%")
                    for word in (
                        "replay",
                        "rerun",
                        "re-run",
                        "encore",
                        "repeat",
                        "highlight",
                        "rebroadcast",
                        "delay",
                        "classic game",
                        "originally",
                        "previously",
                        "recorded earlier",
                    )
                ),
            )
        )
    term = (q or "").strip()
    # Whether the search is in one of a row's own texts; with no search, every row. A search does not
    # narrow the read: a game is found by any one of its listings ("seattle" in a network's wording,
    # the league in its feed's channel) and is then listed whole, as it is without a search. A search
    # therefore reads, and is truncated, as the same page without one.
    found: ColumnElement[bool] = true()
    if term:
        like = term.lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        # The description is read for the sides a label-only listing names there; the loop below
        # counts a row as found only when the search is in its title or in those sides.
        found = or_(
            func.lower(Programme.title).like(f"%{like}%", escape="\\"),
            func.lower(func.coalesce(Programme.description, "")).like(f"%{like}%", escape="\\"),
            # A league feed's titles never name the league: its channel does ("NFL Game 07").
            game_feed & func.lower(ch.c.name).like(f"%{like}%", escape="\\"),
        )
    # The second is whether the row counts for its channel as one with a sports schedule: what the
    # asked sport, status and search are about, not what is read beside it for the merge.
    query = query.add_columns(found.label("found"), and_(found, own, says_live).label("counted"))
    if status in ("current", "live"):
        query = query.where(Programme.start <= now, Programme.stop > now)
    elif status == "upcoming":
        query = query.where(or_(Programme.start > now, game_feed & (Programme.stop > now)))
    elif status == "active":
        query = query.where(Programme.stop > now)
    squashed = func.replace(func.replace(ch.c.name, "  ", " "), "  ", " ")
    slot_query = (
        select(ch.c.id, ch.c.source_id, ch.c.ext_id, ch.c.name, ch.c.language, Source.name, ch.c.number)
        .join(Source, Source.id == ch.c.source_id)
        # Only names that can be slots reach the parser: the cap is for them, not for every "XX | Name".
        .where(or_(*(squashed.like(pattern) for pattern in SLOT_NAME_LIKE)))
        .order_by(ch.c.number, ch.c.id)
    )
    async with channels._db.session() as session:
        eligible_count = int((await session.execute(select(func.count()).select_from(ch))).scalar_one())
        rows = list((await session.execute(query.limit(SCAN_CAP + 1))).all()) if guide_sport else []
        slot_rows = list((await session.execute(slot_query.limit(SCAN_CAP + 1))).all())
    truncated = len(rows) > SCAN_CAP or len(slot_rows) > SCAN_CAP
    configs = (
        await channels._sources.slot_configs()
        if slot_rows or any(_GAME_FEED.fullmatch(r[3].strip()) for r in rows)
        else {}
    )
    grouped: dict[str, dict[str, Any]] = {}
    scheduled: set[int] = set()
    slotted: set[str] = set()  # events an event channel lists: by its name, or by a clock-time title
    league_games: set[str] = set()  # events a league's feed lists, or whose listing names the league

    def feed(row: Any, programme_id: str, number: int) -> dict[str, Any]:
        return {
            "programme_id": programme_id,
            "channel_id": ids.channel_id(row[1], row[2]),
            "channel_name": display_name(row[3]),
            "channel_number": number,
            "quality": quality_hint(row[3]),
            "source_id": row[1],
            "source_name": row[5],
            "language": row[4] if row[4] and row[4] != "und" else None,
            "language_verified": False,
        }

    # Channels that share a guide channel, one network's name ("NETWORK HD" and "NETWORK ᴴᴰ") or one
    # station's call sign ("FOX (WPGH)" and "FOX 53 (WPGH) PITTSBURGH HD") show the same listings: an
    # identical one on two of them is one event. A station is named by the least of its keys,
    # whatever order its rows come in, so its events keep their ids between reads.
    stations: dict[tuple[str, str, str], tuple[str, str, str]] = {}

    def station(key: tuple[str, str, str]) -> tuple[str, str, str]:
        while stations.setdefault(key, key) != key:
            stations[key] = key = stations[stations[key]]
        return key

    for row in rows[:SCAN_CAP]:
        keys = [station((row[1], "guide", row[11])), station((row[1], "name", _same_title(network_name(row[3]))))]
        sign = _CALL_SIGN.search(row[3])
        if sign:
            keys.append(station((row[1], "sign", sign[1])))
        least = min(keys)
        for key in keys:
            if key != least:
                stations[key] = least

    # A first-run programme without a matchup that two stations of one source list with the same
    # title, time and words is one broadcast: a network's pregame show on its stations in three
    # cities, a network and its second channel. Different words (two games under one label), no
    # words, words that only repeat the title or stand in for words ("Teams TBA."), and replays (one
    # label and one stock line on two networks) leave each station its own event. So does a
    # difference an event's id holds: the sport, or one row marked live and the other not. Only
    # rows that make one event are tied, and the broadcast is named by the least of its stations, as
    # a station alone is: an event keeps its id whatever other stations list beside it.
    said: dict[tuple[str, str, str], tuple[str, str, str]] = {}  # a listing's words: a station that lists them
    listings: list[_Listing] = []

    for row in rows[:SCAN_CAP]:
        config = configs.get(row[1], DEFAULT_SLOT_CONFIG)
        game = _game_feed(row[3], row[7], row[9], config)
        kind = classify_sport(game.league if game else row[7], row[8])
        # A broad SQL prefilter admits game channels; apply the requested sport, or those read
        # with it, after reading their league. Other categories keep the ordinary filter.
        if sport and game and kind != sport and kind not in together:
            continue
        # A slot channel is scheduled by its name alone, and filler is no listing.
        if kind is None or is_placeholder(row[7], row[3]) or parse_event_slot(row[3]) is not None:
            continue
        if row[16] and not (sport and game and kind != sport):
            scheduled.add(row[0])
        title = game.title if game else row[7]
        shown, home, away = listing_matchup(title, row[8], row[13])
        # Of another sport, only a listing with two sides can join or keep apart the picked one's games.
        if sport and kind != sport and not (kind in together and home and away):
            continue
        # A row the search misses stays until the merge: its game may be found by another listing's
        # wording. One of the row's own texts must hold the whole search, not two of them between them.
        hit = row[15] and (not term or term.casefold() in f"{row[7]} {shown} {row[3] if game else ''}".casefold())
        label = f"{row[7]} {row[8] or ''}"
        replay = _is_replay(row[7], row[8], row[13], row[14])
        begins, ends = row[9], row[10]
        advertised = game.window if game and not replay else None
        if advertised:
            # A game feed repeats one title over days of guide blocks. Its game is the advertised
            # kickoff window, and only a block that covers part of that window lists it.
            begins, ends = advertised
            if not (row[9] < ends and row[10] > begins) or begins >= stop or ends <= start:
                continue
        if status in ("current", "live") and not begins <= now < ends:
            continue
        if (status == "upcoming" and begins <= now) or (status == "active" and ends <= now):
            continue
        verified_live = not replay and (
            advertised is not None
            or row[14] == "live"
            or (row[8] or "").strip().lower() == "live"
            or bool(_LIVE_LABEL.search(label))
            or (row[13] or "").strip().casefold().startswith("live coverage ")
        )
        if (status == "replay" and not replay) or (replay and not replays):
            continue
        # Only explicit matchups with identical title and exact schedule are grouped across
        # sources. A matchup read from the description is as explicit as one in the title: the
        # stations carrying the same game at the same time are one event. A programme without a
        # matchup (a studio show, a game under its label alone) is its station's, or its broadcast's.
        matchup = home is not None or bool(_MATCHUP.search(row[7])) or shown != row[7]
        on = station((row[1], "guide", row[11]))
        if not matchup and not replay:
            listed_as = "|".join((_same_title(row[7]), begins.isoformat(), ends.isoformat(), kind, str(verified_live)))
            on = station((row[1], listed_as, "|".join(on)))
            words = _same_title(row[13] or "")
            if words and words != _same_title(row[7]) and not _NO_WORDS.search(words):
                least, other = sorted((on, station(said.setdefault((row[1], listed_as, words), on))))
                stations[other] = on = least
        league_game = bool(game or _LEAGUE_NAMED.search(label))
        listings.append(
            _Listing(
                row, game, kind, shown, home, away, hit, replay, begins, ends, verified_live, matchup, on, league_game
            )
        )

    for item in listings:
        row, game, on = item.row, item.game, station(item.on)
        event_id = _event_id(
            _same_title(item.shown),
            item.kind,
            item.begins.isoformat(),
            item.ends.isoformat(),
            str(item.replay),
            str(item.verified_live),
            # A broadcast's key ends in the name of its least station; a replay is its own station's.
            "matchup" if item.matchup else "|".join(on) if item.replay else on[2],
        )
        event = grouped.setdefault(
            event_id,
            {
                "id": event_id,
                "kind": "event",
                "title": item.shown,
                "sport": item.kind,
                "league": game.league if game else None,
                "home": item.home,
                "away": item.away,
                "start": item.begins,
                "stop": item.ends,
                "status": "upcoming" if item.begins > now else "current" if item.ends > now else "ended",
                "replay": item.replay,
                "live_evidence": item.verified_live,
                "grouping_evidence": "matching_title_and_time" if item.matchup else "same_source_programme",
                "feeds": [],
            },
        )
        entry = feed(row, ids.prog_id(row[6]), row[12])
        entry["_span"] = (row[9], row[10])
        entry["_hit"] = item.hit
        entry["_block"] = game is not None  # a league feed: whatever it is listed as, its guide row is a long block
        event["feeds"].append(entry)
        if _CLOCK_LEAD.match(item.shown):
            slotted.add(event_id)
        if item.league_game:
            league_games.add(event_id)

    folded = term.casefold()
    for slot_row in slot_rows[:SCAN_CAP]:
        slot = parse_event_slot(slot_row[3])
        if slot is None:
            continue
        config = configs.get(slot_row[1], DEFAULT_SLOT_CONFIG)
        state = slot.state(now, config)
        window = slot.window(config)
        replay = bool(REPLAY.search(f"{slot.title} {slot.sport or ''}"))
        if state == "ended" or (status == "replay" and not replay) or (replay and not replays):
            continue
        if window is None:
            # No date in the name: a game channel, offered with today's events and never called live.
            if status not in ("all", "active") or not start <= now < stop:
                continue
            window = (start, stop)
        elif (
            not (window[1] > start and window[0] < stop)
            or (status == "current" and state != "live")
            or (status == "upcoming" and state != "upcoming")
        ):
            continue
        hit = not folded or folded in f"{slot.title} {slot.channel_name} {slot.sport or ''}".casefold()
        kind = slot.sport or classify_sport(f"{slot.title} {slot.network}", None) or "Sports"
        if hit:
            scheduled.add(slot_row[0])
        dated = state != "unscheduled"
        # Two channels carrying one game: same title, same sport, same kick-off.
        event_id = _event_id("slot", _same_title(slot.title), kind, window[0].isoformat() if dated else "undated")
        slotted.add(event_id)
        event = grouped.setdefault(
            event_id,
            {
                "id": event_id,
                "kind": "event" if dated else "channel",
                "title": slot.title,
                "sport": kind,
                "league": slot.network,
                "home": slot.home,
                "away": slot.away,
                "start": window[0],
                "stop": window[1],
                "status": {"live": "current", "upcoming": "upcoming"}.get(state, "unscheduled"),
                "replay": replay,
                "live_evidence": state == "live" and not replay and bool(_LIVE_LABEL.search(slot.title)),
                "grouping_evidence": "matching_title_and_time",
                "feeds": [],
            },
        )
        entry = feed(slot_row, slot_programme_id(slot_row[0], window[0] if dated else None), slot_row[6])
        entry["_span"] = window
        entry["_hit"] = hit
        entry["_block"] = False
        event["feeds"].append(entry)
        if _LEAGUE_NAMED.search(f"{slot.network} {slot.sport or ''}"):
            league_games.add(event_id)

    _merge_same_games(grouped, league_games, slotted, now)
    if term:
        # An event the search found in none of its listings is not listed.
        for missed in [key for key, event in grouped.items() if not any(f["_hit"] for f in event["feeds"])]:
            del grouped[missed]

    def prominence(event: dict[str, Any]) -> tuple[int, int]:
        # A busy afternoon has more live listings than a page holds, and an event channel's name can
        # claim a start hours before its game. Live listings therefore lead with a guide's games that
        # name both sides (the networks' games), then event channels' games, then everything else
        # live; what is still to come stays in order of time.
        if event["status"] != "current":
            return (1, 0)
        if event["league"] and event["live_evidence"] and event["id"] not in slotted:
            return (0, -1)
        game = bool(event["home"] and event["away"])
        return (0, (0 if game else 2) + (event["id"] in slotted))

    listed = sorted(
        (
            e
            for e in grouped.values()
            if status != "live" or (e["status"] == "current" and e["live_evidence"] and not e["replay"])
        ),
        key=lambda e: (e["kind"] != "event", *prominence(e), e["start"], e["title"].casefold(), e["id"]),
    )
    for event in listed:
        event["feeds"] = _event_feeds(event, now)
    return listed, eligible_count, len(scheduled), truncated


async def feed_alternates(
    channels: ChannelService, profile_id: str, channel_id: str, *, now: datetime | None = None
) -> dict[str, Any]:
    """The other feeds of the game ``channel_id`` is showing now, in the order a player tries them.

    A channel is a feed of a game when the Sports screen lists it with other channels under one
    current event: the same game at the same time (``sports_events``), from the same channels the
    profile may see. The list starts after the channel itself and wraps round, so a player that
    keeps moving on visits every feed once. Empty when the channel carries no current event with
    another feed. Every language counts: a preference narrows a listing, it does not take a game
    away from a viewer whose picture stopped.
    """
    now = now or datetime.now(UTC)
    found: dict[str, Any] = {"event_id": None, "title": None, "alternates": []}
    if not channel_id.startswith("ch:"):
        return found
    listed, _, _, _ = await _grouped_events(
        channels,
        profile_id,
        start=now,
        stop=now + timedelta(seconds=1),
        now=now,
        language="all",
        sport=None,
        status="current",
        q=None,
    )
    for event in listed:
        if event["kind"] != "event":
            continue
        feeds: list[dict[str, Any]] = []
        for f in event["feeds"]:  # one channel can list one game twice (two guide rows): try it once
            if all(f["channel_id"] != seen["channel_id"] for seen in feeds):
                feeds.append(f)
        at = next((i for i, f in enumerate(feeds) if f["channel_id"] == channel_id), None)
        if at is None or len(feeds) < 2:
            continue
        found["event_id"], found["title"] = event["id"], event["title"]
        found["alternates"] = [
            {
                "channel_id": f["channel_id"],
                "channel_name": f["channel_name"],
                "channel_number": f["channel_number"],
                "programme_id": f["programme_id"],
            }
            for f in feeds[at + 1 :] + feeds[:at]
        ]
        return found
    return found


async def sports_channels(
    channels: ChannelService,
    profile_id: str,
    *,
    language: str | None = None,
    q: str | None = None,
    limit: int = 40,
    offset: int = 0,
) -> dict[str, Any]:
    """Always-on sports networks: channels a sports group or their own name puts there.

    Event slots are left to ``sports_events``. ``now`` is a real guide entry or nothing.
    """
    eligible, _ = await channels._channel_query(profile_id, language=language, q=q)
    label = func.lower(func.coalesce(Channel.group_override, Channel.group_name) + " " + Channel.name)
    query = eligible.where(or_(*(label.like(f"%{word}%") for word in _KEYWORDS))).order_by(Channel.number, Channel.id)
    async with channels._db.session() as session:
        rows = list((await session.execute(query.limit(SCAN_CAP + 1))).scalars())
    networks = [
        row
        for row in rows[:SCAN_CAP]
        if parse_event_slot(row.name) is None
        and classify_sport(row.name, row.group_override or row.group_name) is not None
    ]
    limit, offset = max(1, min(100, limit)), max(0, offset)
    page = networks[offset : offset + limit]
    listed = await channels.to_api(page, profile_id)
    return {
        "channels": [
            {
                "channel_id": item["id"],
                "channel_name": network_name(row.name),
                "channel_number": item["number"],
                "logo": item["logo"],
                "group": item["group"],
                "quality": quality_hint(row.name),
                "language": item["language"] if item["language"] != "und" else None,
                "source_id": item["source_id"],
                "now": item["now"],
            }
            for row, item in zip(page, listed, strict=True)
        ],
        "total": len(networks),
        "limit": limit,
        "offset": offset,
        "truncated": len(rows) > SCAN_CAP,
    }
