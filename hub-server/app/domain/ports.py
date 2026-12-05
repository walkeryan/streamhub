"""Ports: the interfaces services depend on.

Adapters implement these structurally (typing.Protocol); services never import
adapters. Optional capabilities are separate protocols so a service can check
``isinstance(provider, LiveProvider)`` (they are ``runtime_checkable``).
"""

from __future__ import annotations

from collections.abc import AsyncIterator, Callable, Iterable
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Protocol, runtime_checkable

from app.domain.entities import (
    CatalogItem,
    ChannelInfo,
    EpgSourceSpec,
    LanguageGuess,
    MetaTitle,
    PlaybackExtras,
    ProgrammeInfo,
    ProviderOffer,
    RatingsLookup,
    ServiceLink,
    SourceDraft,
    SourceRef,
    StreamTarget,
    TestResult,
    WatchState,
)

# --------------------------------------------------------------------------- sinks


class CatalogSink(Protocol):
    """Where an adapter pushes what it discovers during a sync."""

    async def add_channels(self, channels: Iterable[ChannelInfo]) -> None: ...

    async def add_items(self, items: Iterable[CatalogItem]) -> None: ...

    async def set_config_hint(self, key: str, value: Any) -> None:
        """Persist a non-secret hint discovered while syncing (e.g. url-tvg)."""
        ...


# ------------------------------------------------------------------ source providers


@runtime_checkable
class SourceProvider(Protocol):
    """Every source adapter implements this."""

    ref: SourceRef

    async def test(self) -> TestResult: ...

    async def sync(self, sink: CatalogSink) -> None: ...

    def config_summary(self) -> dict[str, Any]:
        """Non-secret view of the configuration for clients."""
        ...

    def secrets(self) -> list[str]:
        """Secret strings to register with the log redaction filter."""
        ...


@runtime_checkable
class DownloadProvider(Protocol):
    async def download_info(self, ext_id: str) -> tuple[str, int, str] | None: ...
    def download_bytes(self, ext_id: str, size: int) -> AsyncIterator[bytes]: ...


@runtime_checkable
class PlaybackProvider(Protocol):
    async def stream_for_item(self, item: CatalogItem) -> StreamTarget: ...


@runtime_checkable
class LiveProvider(Protocol):
    async def stream_for_channel(self, channel: ChannelInfo) -> StreamTarget: ...

    async def catchup_for_channel(self, channel: ChannelInfo, programme: ProgrammeInfo) -> StreamTarget | None: ...


@runtime_checkable
class EpgSourceProvider(Protocol):
    async def epg_sources(self) -> list[EpgSourceSpec]: ...


@runtime_checkable
class ShortEpgProvider(Protocol):
    async def short_epg(self, channel: ChannelInfo, limit: int = 4) -> list[ProgrammeInfo]: ...


@runtime_checkable
class DetailProvider(Protocol):
    """Fetch richer detail / children lazily (seasons, episodes, VOD info)."""

    async def item_detail(self, item: CatalogItem) -> CatalogItem: ...

    async def children(self, item: CatalogItem) -> list[CatalogItem]: ...


@runtime_checkable
class ProgressReporter(Protocol):
    async def report_progress(
        self, item: CatalogItem, position_ms: int, duration_ms: int | None, state: str
    ) -> None: ...


@runtime_checkable
class WatchStateProvider(Protocol):
    """A server whose watch state belongs to one account: the one its token was issued to.

    Only the user linked to that account reads it or adds to it.
    """

    async def watch_states(self, item: CatalogItem) -> dict[str, WatchState]:
        """Resume points by ext id: the item's own, or each episode's of a show or season. Unwatched ones are absent."""
        ...


@runtime_checkable
class ContinueWatchingProvider(Protocol):
    async def continue_watching(self, limit: int = 20) -> list[tuple[CatalogItem, int]]:
        """Items with their resume position in ms."""
        ...


@runtime_checkable
class LibrarySearchProvider(Protocol):
    async def search(self, query: str, limit: int = 20) -> list[CatalogItem]: ...


@runtime_checkable
class PlaybackExtrasProvider(Protocol):
    """Adapter that knows a title's skippable markers, chapters and scrub previews (a library server)."""

    async def playback_extras(self, item: CatalogItem) -> PlaybackExtras: ...


@runtime_checkable
class ImageAuthProvider(Protocol):
    """Adapter whose artwork URLs need auth; the API serves them through a signed image proxy."""

    def image_headers(self, url: str) -> dict[str, str] | None: ...


@runtime_checkable
class InteractiveAuthProvider(Protocol):
    """Adapter that needs an interactive step before it can sync (Jellyfin Quick Connect)."""

    async def complete_auth(self) -> tuple[bool, dict[str, Any]]:
        """Advance auth. Returns (authenticated, config updates to persist; None values delete keys)."""
        ...


@dataclass(slots=True)
class AdapterContext:
    """Shared dependencies handed to adapter factories (no infra imports in adapters needed)."""

    http_factory: Callable[..., Any]  # () -> httpx.AsyncClient
    cache: Cache
    data_dir: Path
    client_id: str = "streamhub"
    product: str = "StreamHub"
    extras: dict[str, Any] = field(default_factory=dict)


SourceFactory = Callable[[SourceRef, dict[str, Any], AdapterContext], SourceProvider]


class LinkFlowProvider(Protocol):
    """Out-of-band account linking (Plex PIN)."""

    async def start(self) -> dict[str, Any]: ...

    async def poll(self, pin_id: int) -> list[SourceDraft] | None:
        """None while pending; list of sources to create when linked."""
        ...


# --------------------------------------------------------------------- other ports


class EpgProvider(Protocol):
    """Parses an EPG document (XMLTV) into programmes, streaming."""

    def iter_programmes(
        self, spec: EpgSourceSpec, wanted_channels: set[str] | None = None
    ) -> AsyncIterator[list[ProgrammeInfo]]: ...


class MetadataProvider(Protocol):
    """TMDB-like metadata + watch providers."""

    @property
    def enabled(self) -> bool: ...

    async def search(self, query: str, limit: int = 20) -> list[MetaTitle]: ...

    async def search_actors(self, query: str) -> list[dict[str, str]]: ...

    async def actor_filmography(self, actor: int) -> dict[str, Any] | None: ...

    async def actor_titles(self, actor: int, media_type: str, page: int) -> tuple[list[MetaTitle], int]: ...

    async def person(self, person: int) -> dict[str, Any] | None:
        """Biography and every acting and crew credit of a person (see the TMDB adapter)."""
        ...

    async def videos(self, media_type: str, tmdb_id: int) -> list[dict[str, Any]]:
        """Trailers, teasers, clips and featurettes of a title, the best first."""
        ...

    async def reviews(self, media_type: str, tmdb_id: int) -> list[dict[str, Any]]:
        """User reviews of a title, the newest first."""
        ...

    async def discover(
        self,
        media_type: str,
        page: int = 1,
        sort: str = "popular",
        year: int | None = None,
        *,
        providers: list[int] | None = None,
        region: str = "US",
        company: int | None = None,
    ) -> tuple[list[MetaTitle], int]: ...

    async def details(self, media_type: str, tmdb_id: int) -> MetaTitle | None: ...

    async def watch_providers(self, media_type: str, tmdb_id: int, region: str) -> list[ProviderOffer]: ...

    async def trending(self, limit: int = 20) -> list[MetaTitle]: ...

    async def find_by_imdb(self, imdb_id: str) -> MetaTitle | None: ...

    async def trailer_key(self, media_type: str, tmdb_id: int) -> str | None:
        """YouTube video key of the best official trailer, if TMDB has one."""
        ...

    async def recommendations(self, media_type: str, tmdb_id: int, limit: int = 20) -> list[MetaTitle]:
        """Titles like this one, of the same media type, adult ones left out."""
        ...

    def image_url(self, path: str | None, size: str = "w500") -> str | None: ...


class RatingsUnavailable(Exception):
    """The ratings provider could not answer now. ``retry_at``: not before then (a rate limit, a refused key)."""

    def __init__(self, message: str, retry_at: datetime | None = None) -> None:
        super().__init__(message)
        self.retry_at = retry_at


class RatingsProvider(Protocol):
    """Critic and audience scores (Rotten Tomatoes, IMDb, Metacritic…) for a TMDB-identified title."""

    @property
    def enabled(self) -> bool: ...

    async def ratings(self, media_type: str, tmdb_id: int) -> RatingsLookup | None:
        """``media_type`` is ``movie`` or ``tv``. ``None``: the provider does not know the title.
        Raises ``RatingsUnavailable`` when it cannot answer (no key, refused, rate limited, down)."""
        ...


class LanguageInferrer(Protocol):
    async def prepare(self) -> None:
        """Load any external data (e.g. iptv-org DB); must never raise."""
        ...

    def infer(self, channel: ChannelInfo) -> LanguageGuess: ...

    def language_name(self, code: str) -> str: ...

    def normalise(self, code: str | None) -> str | None:
        """Map any 2/3-letter code or language name to ISO 639-3."""
        ...


class DeeplinkProvider(Protocol):
    async def link_for(
        self,
        service_key: str,
        *,
        tmdb_type: str | None,
        tmdb_id: int | None,
        title: str,
    ) -> ServiceLink | None: ...


class Cache(Protocol):
    async def get(self, key: str) -> Any | None: ...

    async def set(self, key: str, value: Any, ttl_seconds: int) -> None: ...
