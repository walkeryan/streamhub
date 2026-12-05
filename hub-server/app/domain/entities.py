"""Pure domain entities. No framework, no I/O.

These dataclasses are what adapters produce and services consume. API schemas
(pydantic) and persistence models (SQLAlchemy) are mapped from/to these at the
edges.
"""

from __future__ import annotations

import enum
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any


class SourceType(enum.StrEnum):
    PLEX = "plex"
    JELLYFIN = "jellyfin"
    XTREAM = "xtream"
    M3U = "m3u"
    STREAMING_SERVICE = "streaming_service"


IPTV_SOURCE_TYPES = frozenset({SourceType.XTREAM, SourceType.M3U})
LIBRARY_SOURCE_TYPES = frozenset({SourceType.PLEX, SourceType.JELLYFIN})


class MediaKind(enum.StrEnum):
    MOVIE = "movie"
    SHOW = "show"
    SEASON = "season"
    EPISODE = "episode"
    CHANNEL = "channel"
    VOD = "vod"
    SERIES = "series"


class SourceStatus(enum.StrEnum):
    OK = "ok"
    SYNCING = "syncing"
    ERROR = "error"
    UNAUTHENTICATED = "unauthenticated"


class PlaybackMode(enum.StrEnum):
    DIRECT = "direct"
    PROXY = "proxy"
    HLS = "hls"
    HANDOFF = "handoff"


class LanguageSource(enum.StrEnum):
    TAG = "tag"
    DB = "db"
    COUNTRY = "country"
    GROUP = "group"
    FLAG = "flag"
    NAME = "name"
    USER = "user"


@dataclass(slots=True)
class SourceRef:
    """What an adapter knows about the Source it serves."""

    id: str
    type: SourceType
    name: str
    region: str = "US"
    service_key: str | None = None


@dataclass(slots=True)
class ChannelInfo:
    """A live channel as parsed from a provider (before language inference)."""

    ext_id: str
    name: str
    stream_url: str | None = None
    logo: str | None = None
    group: str = "Uncategorized"
    tvg_id: str | None = None
    tvg_name: str | None = None
    tvg_language: str | None = None
    tvg_country: str | None = None
    number: int | None = None
    catchup_days: int = 0
    catchup_type: str | None = None
    catchup_source: str | None = None
    headers: dict[str, str] = field(default_factory=dict)
    extra: dict[str, Any] = field(default_factory=dict)


@dataclass(slots=True)
class CatalogItem:
    """A movie / show / VOD / series (or child) from a library or IPTV panel."""

    ext_id: str
    kind: MediaKind
    title: str
    year: int | None = None
    overview: str | None = None
    poster: str | None = None
    backdrop: str | None = None
    rating: float | None = None
    genres: list[str] = field(default_factory=list)
    tmdb_id: int | None = None
    imdb_id: str | None = None
    group: str | None = None
    parent_ext_id: str | None = None
    season_number: int | None = None
    episode_number: int | None = None
    duration_ms: int | None = None
    added_at: datetime | None = None
    stream_url: str | None = None
    headers: dict[str, str] = field(default_factory=dict)
    extra: dict[str, Any] = field(default_factory=dict)
    # Presentation facts an adapter may know. ``language`` is a filter hint (ISO 639-3 or
    # "und"), not verified audio; ``None`` leaves it to the source default / category inference.
    language: str | None = None
    quality: str | None = None
    adult: bool = False


@dataclass(slots=True)
class ProgrammeInfo:
    channel: str  # EPG channel id (tvg-id / epg_channel_id)
    start: datetime  # aware UTC
    stop: datetime  # aware UTC
    title: str
    description: str | None = None
    category: str | None = None
    icon: str | None = None

    age_evidence: dict[str, Any] = field(default_factory=dict)
    broadcast_kind: str | None = None


@dataclass(slots=True)
class EpgSourceSpec:
    url: str
    headers: dict[str, str] = field(default_factory=dict)


@dataclass(slots=True)
class StreamTarget:
    """What an adapter returns when asked how to play something."""

    url: str
    mime: str | None = None
    headers: dict[str, str] = field(default_factory=dict)
    live: bool = False
    duration_ms: int | None = None
    resume_position_ms: int = 0
    title: str | None = None
    subtitle: str | None = None
    poster: str | None = None


@dataclass(slots=True)
class PlaybackMarker:
    """A stretch of a title the player can skip: its opening titles or its end credits."""

    type: str  # "intro" | "credits"
    start_ms: int
    end_ms: int


@dataclass(slots=True)
class PlaybackChapter:
    """One chapter of a file as its library server lists it.

    ``title`` is None when the server gives the chapter no name; ``thumb_url`` is the server's own
    address for the chapter's image (fetched with the adapter's image headers), None without one.
    """

    start_ms: int
    end_ms: int | None = None
    title: str | None = None
    thumb_url: str | None = None


@dataclass(slots=True)
class PlaybackExtras:
    """What a library server knows about a file beyond how to stream it.

    ``preview_index_url`` is the server's own address for the file's scrub preview index (a BIF
    file), fetched with the adapter's image headers; None when it has generated none.
    """

    markers: list[PlaybackMarker] = field(default_factory=list)
    preview_index_url: str | None = None
    chapters: list[PlaybackChapter] = field(default_factory=list)


@dataclass(slots=True)
class WatchState:
    """One item's resume point as the library server's own account has it."""

    position_ms: int
    viewed_at: datetime  # when the account last watched it
    watched: bool = False  # watched to the end: there is nothing to resume
    duration_ms: int | None = None


@dataclass(slots=True)
class TestResult:
    ok: bool
    message: str = ""


@dataclass(slots=True)
class SourceDraft:
    """A source that an auth flow (e.g. Plex PIN) wants created."""

    type: SourceType
    name: str
    config: dict[str, Any]


@dataclass(slots=True)
class ProviderOffer:
    """A TMDB/JustWatch watch-provider offer for a title in a region."""

    provider_id: int
    provider_name: str
    kind: str  # flatrate|free|ads|rent|buy
    logo_path: str | None = None


@dataclass(slots=True)
class ExternalRating:
    """One critic or audience score for a title, as a ratings provider (MDBList) reports it.

    ``source`` is one of ``imdb``, ``rt_critics``, ``rt_audience``, ``metacritic``, ``letterboxd``,
    ``trakt`` or ``tmdb``; ``value`` is on that source's own scale, out of ``max`` (10, 100 or 5).
    """

    source: str
    value: float
    max: float
    votes: int | None = None
    url: str | None = None


@dataclass(slots=True)
class RatingsLookup:
    """What a ratings provider knows of one title: its scores and, when it says, its release day."""

    ratings: list[ExternalRating] = field(default_factory=list)
    released: str | None = None  # ISO date


@dataclass(slots=True)
class MetaTitle:
    """Normalised TMDB title."""

    tmdb_id: int
    media_type: str  # movie|tv
    title: str
    year: int | None = None
    overview: str | None = None
    poster: str | None = None
    backdrop: str | None = None
    rating: float | None = None
    genres: list[str] = field(default_factory=list)
    runtime_min: int | None = None
    imdb_id: str | None = None
    cast: list[dict[str, Any]] = field(default_factory=list)
    logo: str | None = None
    popularity: float = 0.0
    crew: list[dict[str, Any]] = field(default_factory=list)  # directors and writers (see adapters/tmdb)
    studios: list[dict[str, Any]] = field(default_factory=list)  # production companies
    tvdb_id: int | None = None  # tv: TheTVDB id (fanart.tv keys series by it)

    age_evidence: dict[str, Any] = field(default_factory=dict)
    season_numbers: list[int] = field(default_factory=list)  # tv: regular seasons, specials excluded
    release_date: str | None = None  # ISO date of the release (movie) or first air date (tv)


@dataclass(slots=True)
class ServiceLink:
    service_key: str
    name: str
    android_package: str | None
    android_uri: str | None
    web_url: str
    supports_title_link: bool
    android_extras: dict[str, str] = field(default_factory=dict)
    android_component: str | None = None


@dataclass(slots=True)
class LanguageGuess:
    code: str  # ISO 639-3 or "und"
    source: LanguageSource | None
