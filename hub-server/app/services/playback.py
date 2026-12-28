"""PlaybackResolver: id → PlaybackDescriptor (direct | proxy | hls | handoff).

Mode decision for in-app sources (``decide_mode``):
- Explicit source/global policies retain their existing precedence.
- In auto mode, live MPEG-TS is codec-copy remuxed to HLS for stable client timelines.
  Direct progressive TS can freeze hardware video while audio advances on real IPTV feeds.
- VOD and existing adaptive streams retain their existing direct/proxy routing.
- A web client cannot decode most VOD files (MKV, HEVC, AC-3). Its files are probed once
  (``media_probe``) and anything a browser cannot play is served as HLS: H.264 video is copied,
  other video transcoded, and the chosen audio track encoded to AAC (``web_vod_plan``). A quality
  cap the viewer asks for (``max_height``) transcodes any file that is taller than it.
- Every descriptor says what it plays and how it is delivered (``media_info``), from the same probe.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import re
import secrets
import time
from collections.abc import AsyncIterator, Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Any
from urllib.parse import quote, quote_plus

from app.adapters.language.data import LANG_NAMES
from app.adapters.language.inferrer import normalise_code
from app.domain.entities import (
    IPTV_SOURCE_TYPES,
    LIBRARY_SOURCE_TYPES,
    PlaybackExtras,
    PlaybackMode,
    ProgrammeInfo,
    SourceType,
    StreamTarget,
)
from app.domain.ports import (
    DeeplinkProvider,
    DownloadProvider,
    LiveProvider,
    MetadataProvider,
    PlaybackExtrasProvider,
    PlaybackProvider,
)
from app.infra.crypto import Crypto
from app.infra.models import Channel, Profile, Source, Title
from app.services import device_fit, ids
from app.services.audio_selection import (
    audio_info,
    default_track,
    has_provider_tracks,
    preferred_audio,
    preferred_track,
    probe_tracks,
)
from app.services.availability import AvailabilityService
from app.services.catalog import CatalogService
from app.services.channels import ChannelService
from app.services.context import absolute, playback_cap_kbps
from app.services.editions import edition_info, safe_position
from app.services.episode_nav import EpisodeNavigator
from app.services.errors import BadGateway, Conflict, Forbidden, NotFound, ServiceError
from app.services.event_slots import display_name
from app.services.media_info import capped_height, held_to_cap, media_info, tv_quality
from app.services.media_probe import cached_probe
from app.services.rewind import archive_request, archive_window
from app.services.settings_service import SettingsService
from app.services.sources import SourceService
from app.services.streams import Delivery, requested_ref
from app.services.tiles import hub_id_for_title, row_to_channel, row_to_item
from app.services.user_state import ProgressService
from app.services.video_quality import quality_of

log = logging.getLogger(__name__)

# A failed probe is not repeated on every request: each attempt holds an upstream connection.
PROBE_RETRY_S = 60.0
# One /playback/options call probes at most this many variants of a title.
MAX_OPTION_PROBES = 3
# Restart-at-offset sessions start on this grid, so a retry of the same position shares a session.
VOD_START_STEP_S = 5
# The player's extras (markers, previews, the episodes either side) are looked up beside playback
# and given this long; whatever is not ready by then is left out, never waited for or failed on.
EXTRAS_TIMEOUT_S = 4.0
# What a library server said about a file's markers and previews is kept this long.
EXTRAS_TTL_S = 600.0


def play_key(source_id: str, url: str, profile_id: str, session_id: str | None) -> str:
    """One viewer's playback of one file: its probe, its HLS sessions and its Range requests share this."""
    return f"{source_id}:{url}:{profile_id}:{session_id or ''}"


def _issued_ms(d: dict[str, Any]) -> int | None:
    """A token's issue time in milliseconds; from its second (``iat``) when it predates ``ims``."""
    ims, iat = d.get("ims"), d.get("iat")
    if isinstance(ims, int) and not isinstance(ims, bool):
        return ims
    if isinstance(iat, int) and not isinstance(iat, bool):
        return iat * 1000
    return None


@dataclass(slots=True)
class StreamGrant:
    """Decoded contents of a /stream/{token}."""

    profile_id: str
    source_id: str
    url: str
    headers: dict[str, str]
    mode: str
    live: bool
    channel_key: str | None
    transcode: bool
    recovery_generation: int | None = None
    content_ref: str | None = None
    profile_version: int | None = None
    session_id: str | None = None
    policy_at: str | None = None
    policy_until: str | None = None
    pair_lease_id: str | None = None
    audio_variant: str | None = None
    audio_consent: bool = False
    audio_preferred: list[str] | None = None
    # Web VOD served as HLS (see ``web_vod_plan``): "copy" or "transcode" for the video,
    # the input codec and width for the encoder, the audio track and the start offset.
    vod_video: str | None = None
    vod_codec: str | None = None
    vod_width: int | None = None
    # The source's height and the viewer's quality cap, when the cap applies (``capped_height``).
    vod_height: int | None = None
    color_convert: bool = False
    max_height: int | None = None
    # A TV's converted form (``tv_quality``): the video rate it is held to, and the HEVC profile when it is HEVC.
    max_kbps: int | None = None
    hevc: str | None = None
    audio_track: int | None = None
    # A TV's converted form of a file with several audio tracks: every track, each as (language, name),
    # offered as alternative audio in the playlist (``audio_track`` is the one it starts with).
    audio_renditions: list[list[str]] | None = None
    # With them, each text subtitle as [its number among the file's subtitles, language, name, forced].
    subtitle_renditions: list[list[Any]] | None = None
    # How each of the file's audio tracks goes in (``device_fit.converted_sound``); absent: stereo AAC.
    audio_out: list[str] | None = None
    # A picture subtitle drawn into the converted picture: its number among the file's subtitles.
    burn_subtitle: int | None = None
    burn_hdr: bool = False  # the picture stays HDR (HEVC with the source's colours): dim the subtitle
    start_s: int = 0
    # The descriptor gave the client the film's length, so it can tell a stream that stopped short
    # from one that ended, and carry on from there (what a parked session relies on).
    length_known: bool = False
    # What is playing, for the profile a busy source turns away (absent for adult titles).
    title: str | None = None
    kind: str | None = None
    # The user behind the profile and the version of their role and limits the grant was issued
    # under: every request made with the grant checks both again (``GrantGuard``).
    user_id: str | None = None
    user_version: int | None = None
    client: str | None = None
    # A watch room's member on a source that limits connections: the stream is the room's one
    # session (``RoomPlayback``), whatever the fields above say about start and audio.
    room: str | None = None
    canvas: bool = False
    # Older ordinary HLS tokens predate this grant. Their existing behavior is preserved.
    buffer_allowed: bool | None = None
    # When the token was issued, in milliseconds: a stream the owner stopped is told from one started
    # after the stop (``StreamRegistry.stopped``). Older tokens only know their second (``iat``).
    issued_ms: int | None = None


@dataclass(slots=True)
class WebVod:
    """What ``_resolve_title`` learned about one file for a web client."""

    video: str | None  # None: the browser decodes the file itself
    codec: str | None
    width: int | None
    tracks: list[dict[str, Any]]
    audio_track: int | None
    start_s: int
    duration_ms: int | None
    color_convert: bool = False
    height: int | None = None
    max_height: int | None = None  # the quality cap in force; None when none was asked for or the source is no taller
    # A TV's converted form (``tv_quality``): its rate ceiling and, when it is HEVC, the profile.
    max_kbps: int | None = None
    hevc: str | None = None
    # The source's colours, for that choice: a PQ or HLG transfer, more than 8 bits, Dolby Vision without either.
    hdr: bool = False
    deep: bool = False
    dolby_only: bool = False
    # Every audio track goes into the stream as an alternative (a TV's converted form; ``rendition_names``),
    # and every text subtitle beside it (``subtitle_names``).
    renditions: bool = False
    subtitles: list[dict[str, Any]] = field(default_factory=list)
    # A TV's converted form: surround kept or encoded as surround (``device_fit.converted_sound``).
    sound: list[str] = field(default_factory=list)
    # A TV's converted form only: the picture subtitles it can draw into the picture, and the one it draws.
    picture_subtitles: list[list[Any]] = field(default_factory=list)
    burn_subtitle: int | None = None


def _language_name(code: str) -> str | None:
    """A language's name for a track label; none for "und", whose name ("Unknown") says nothing."""
    return None if code == "und" else LANG_NAMES.get(code)


def rendition_names(tracks: list[dict[str, Any]]) -> list[list[str]]:
    """Each audio track as (language, the name a player shows): its own title, else its language."""
    out: list[list[str]] = []
    for i, track in enumerate(tracks[:MAX_RENDITIONS]):
        language = str(track.get("language") or "und")
        title = str(track.get("title") or "").strip()[:40]
        name = title or _language_name(language) or f"Track {i + 1}"
        out.append([language, name])
    return out


# Subtitles that are text, which a converted stream can carry as WebVTT. Pictures (PGS, VobSub) cannot.
TEXT_SUBTITLES = frozenset({"subrip", "srt", "ass", "ssa", "mov_text", "webvtt", "text"})


def subtitle_names(subtitles: list[dict[str, Any]]) -> list[list[Any]]:
    """Each text subtitle of a file as [its number among the file's subtitles, language, name, forced]."""
    out: list[list[Any]] = []
    for i, sub in enumerate(subtitles):
        if str(sub.get("codec") or "").lower() not in TEXT_SUBTITLES:
            continue
        language = str(sub.get("language") or "und")
        name = str(sub.get("title") or "").strip()[:40] or _language_name(language) or f"Subtitles {len(out) + 1}"
        out.append([i, language, name, bool(sub.get("forced"))])
        if len(out) >= MAX_RENDITIONS:
            break
    return out


# Subtitles that are pictures (Blu-ray PGS, DVD VobSub, DVB, DivX XSUB). A converted stream cannot send them
# beside the picture, so it draws the one the viewer picks into the picture itself (``burn_subtitle``).
PICTURE_SUBTITLES = frozenset({"hdmv_pgs_subtitle", "pgssub", "dvd_subtitle", "dvdsub", "dvb_subtitle", "xsub"})


def picture_subtitle_names(subtitles: list[dict[str, Any]]) -> list[list[Any]]:
    """Each picture subtitle of a file as [its number among the file's subtitles, language, name, forced]."""
    out: list[list[Any]] = []
    for i, sub in enumerate(subtitles):
        if str(sub.get("codec") or "").lower() not in PICTURE_SUBTITLES:
            continue
        language = str(sub.get("language") or "und")
        name = str(sub.get("title") or "").strip()[:40] or _language_name(language) or f"Subtitles {i + 1}"
        out.append([i, language, name, bool(sub.get("forced"))])
        if len(out) >= MAX_RENDITIONS:
            break
    return out


def _subtitle_renditions(raw: Any) -> list[list[Any]] | None:
    if not isinstance(raw, list) or not raw:
        return None
    return [
        [int(r[0]), str(r[1]), str(r[2]), bool(r[3])]
        for r in raw
        if isinstance(r, list) and len(r) == 4 and isinstance(r[0], int)
    ]


def _sound(raw: Any) -> list[str] | None:
    if not isinstance(raw, list) or not raw:
        return None
    return [r if isinstance(r, str) else "" for r in raw]


def _renditions(raw: Any) -> list[list[str]] | None:
    if not isinstance(raw, list) or not raw:
        return None
    return [[str(r[0]), str(r[1])] for r in raw if isinstance(r, list) and len(r) == 2]


@dataclass(slots=True)
class RoomScope:
    """A watch room resolving its title for one member (see ``app.services.room_playback``).

    A file from a source that limits connections, or that is always proxied, is played to the
    whole room from one upstream. The resolver then plans that session instead of the member's
    own, starting at ``position_ms``, and reports here what it found.
    """

    code: str
    position_ms: int
    shared: bool = False  # the resolver's answer: this title plays from the room's one session
    source_id: str = ""
    url: str = ""
    headers: dict[str, str] = field(default_factory=dict)
    max_connections: int | None = None
    variant_id: str = ""  # the row that plays
    vod: WebVod | None = None
    title: str | None = None  # absent for adult titles
    kind: str | None = None


def vod_start_s(position_ms: int | None, duration_ms: int | None) -> int:
    """Where a restart-at-offset session starts for a position: on the ``VOD_START_STEP_S`` grid."""
    start_s = max(0, int(position_ms or 0)) // 1000 // VOD_START_STEP_S * VOD_START_STEP_S
    return 0 if duration_ms and start_s * 1000 >= duration_ms else start_s


# A converted stream carries at most this many audio tracks (each is encoded): more is not a film.
MAX_RENDITIONS = 12


class StreamTokens:
    def __init__(self, crypto: Crypto, ttl_s: int) -> None:
        self._crypto = crypto
        self.ttl_s = ttl_s
        self._generation = secrets.token_hex(16)

    def revoke_all(self) -> None:
        self._generation = secrets.token_hex(16)

    @property
    def generation(self) -> str:
        """What tokens are issued under now; stored so a restart keeps it (``use_generation``)."""
        return self._generation

    def use_generation(self, generation: str) -> None:
        """Adopt the stored generation, so tokens issued before a restart still play after it."""
        self._generation = generation

    def issue(self, grant: StreamGrant) -> str:
        return self._crypto.encrypt_json(
            {
                "p": grant.profile_id,
                "ref": grant.content_ref,
                "ver": grant.profile_version,
                "sid": grant.session_id,
                "at": grant.policy_at,
                "until": grant.policy_until,
                "pair": grant.pair_lease_id,
                "av": grant.audio_variant,
                "ac": grant.audio_consent,
                "ap": grant.audio_preferred,
                "s": grant.source_id,
                "u": grant.url,
                "h": grant.headers,
                "m": grant.mode,
                "l": grant.live,
                "c": grant.channel_key,
                "t": grant.transcode,
                "vv": grant.vod_video,
                "canvas": grant.canvas,
                "buffer_allowed": grant.buffer_allowed,
                "vc": grant.vod_codec,
                "vw": grant.vod_width,
                "vh": grant.vod_height,
                "cc": grant.color_convert,
                "mh": grant.max_height,
                "mb": grant.max_kbps,
                "hv": grant.hevc,
                "atr": grant.audio_track,
                "ar": grant.audio_renditions,
                "sr": grant.subtitle_renditions,
                "ao": grant.audio_out,
                "bs": grant.burn_subtitle,
                "bh": grant.burn_hdr,
                "ss": grant.start_s,
                "lk": grant.length_known,
                "ti": grant.title,
                "k": grant.kind,
                "uid": grant.user_id,
                "uv": grant.user_version,
                "cl": grant.client,
                "rm": grant.room,
                "iat": int(time.time()),
                "ims": int(time.time() * 1000),
                "generation": self._generation,
            }
        )

    def stopped(self, token: str) -> bool:
        """A token of ours, still in date, that ``verify`` turns away only because "Stop all streams"
        ended its generation (``revoke_all``). Its player is told so, and asks for playback again."""
        d = self._crypto.try_decrypt_json(token, ttl=self.ttl_s)
        return isinstance(d, dict) and "generation" in d and d["generation"] != self._generation

    def verify(self, token: str) -> StreamGrant | None:
        d = self._crypto.try_decrypt_json(token, ttl=self.ttl_s)
        if not isinstance(d, dict) or d.get("generation") != self._generation:
            return None
        return StreamGrant(
            profile_id=str(d["p"]),
            content_ref=d.get("ref"),
            profile_version=d.get("ver"),
            session_id=d.get("sid"),
            policy_at=d.get("at"),
            policy_until=d.get("until"),
            pair_lease_id=d.get("pair"),
            audio_variant=d.get("av"),
            audio_consent=bool(d.get("ac")),
            audio_preferred=d.get("ap"),
            source_id=str(d["s"]),
            url=str(d["u"]),
            headers=dict(d.get("h") or {}),
            mode=str(d.get("m") or "proxy"),
            live=bool(d.get("l")),
            channel_key=d.get("c"),
            transcode=bool(d.get("t")),
            vod_video=d.get("vv"),
            canvas=bool(d.get("canvas")),
            buffer_allowed=d.get("buffer_allowed"),
            vod_codec=d.get("vc"),
            vod_width=d.get("vw"),
            vod_height=d.get("vh"),
            color_convert=bool(d.get("cc")),
            max_height=d.get("mh"),
            max_kbps=d.get("mb"),
            hevc=d.get("hv"),
            audio_track=d.get("atr"),
            audio_renditions=_renditions(d.get("ar")),
            subtitle_renditions=_subtitle_renditions(d.get("sr")),
            audio_out=_sound(d.get("ao")),
            burn_subtitle=d.get("bs") if isinstance(d.get("bs"), int) else None,
            burn_hdr=bool(d.get("bh")),
            start_s=int(d.get("ss") or 0),
            length_known=bool(d.get("lk")),
            title=d.get("ti"),
            kind=d.get("k"),
            user_id=d.get("uid"),
            user_version=d.get("uv"),
            client=d.get("cl"),
            room=d.get("rm"),
            issued_ms=_issued_ms(d),
        )


class ActiveStreams:
    """Port-free counter the proxy updates; lets the resolver see concurrent use per source."""

    def __init__(self) -> None:
        self._by_source: dict[str, int] = {}

    def inc(self, source_id: str) -> None:
        self._by_source[source_id] = self._by_source.get(source_id, 0) + 1

    def dec(self, source_id: str) -> None:
        n = self._by_source.get(source_id, 0) - 1
        if n <= 0:
            self._by_source.pop(source_id, None)
        else:
            self._by_source[source_id] = n

    def count(self, source_id: str) -> int:
        return self._by_source.get(source_id, 0)


def decide_mode(
    *,
    client: str,
    url: str,
    mime: str | None,
    live: bool,
    headers: dict[str, str],
    source_policy: str,
    global_mode: str,
    https_site: bool,
    max_connections: int | None,
    active_on_source: int,
    cors_ok: bool = True,
) -> PlaybackMode:
    """Pure decision function (see module docstring)."""
    policy = (source_policy or "auto").lower()
    gmode = (global_mode or "auto").lower()
    ts_live = live and (mime or "").lower() == "video/mp2t"
    if client == "web_hls" and ts_live:
        if policy == "never" or gmode == "never":
            return PlaybackMode.DIRECT
        return PlaybackMode.HLS
    if policy == "hls":
        return PlaybackMode.HLS
    if policy == "always" or gmode == "always":
        return PlaybackMode.PROXY
    if policy == "never" or gmode == "never":
        return PlaybackMode.DIRECT
    # Normalize live transport timestamps without re-encoding. Keep VOD unchanged.
    if ts_live:
        return PlaybackMode.HLS
    # auto
    if max_connections == 1 and active_on_source >= 1:
        return PlaybackMode.PROXY  # one upstream, fanned out by the shared proxy
    if client not in ("web", "web_hls"):
        return PlaybackMode.DIRECT
    if not cors_ok:
        # browser can't fetch it directly; raw MPEG-TS is remuxed so hls.js can play it
        return PlaybackMode.HLS if ts_live else PlaybackMode.PROXY
    if https_site and url.startswith("http://"):
        return PlaybackMode.PROXY
    if any(k.lower() in ("user-agent", "referer", "origin", "cookie") for k in headers):
        return PlaybackMode.PROXY
    return PlaybackMode.DIRECT


BROWSER_CONTAINERS = {"mp4", "mov"}
BROWSER_AUDIO = {"aac", "mp3"}
BROWSER_PIXELS = {None, "yuv420p", "yuvj420p"}  # 8-bit 4:2:0; a missing value is not a reason to transcode


def web_vod_plan(probe: dict[str, Any] | None, audio_track: int | None) -> str | None:
    """How a browser gets this file: ``None`` as it is, else HLS with the video ``copy``/``transcode``.

    As it is means H.264 with AAC or MP3 in an MP4/MOV container, on the first audio track (a browser
    cannot switch tracks in a progressive file). Otherwise H.264 is copied and anything else, or a
    file that could not be probed, is transcoded. In HLS the audio is always encoded to AAC stereo.
    """
    if probe is None:
        return "transcode"
    raw_video = probe.get("video")
    video = raw_video if isinstance(raw_video, dict) else {}
    h264 = not video or (video.get("codec") == "h264" and video.get("pix_fmt") in BROWSER_PIXELS)
    if not h264:
        return "transcode"
    tracks = probe_tracks({"probe": probe})
    index = audio_track or 0
    codec = tracks[index]["codec"] if index < len(tracks) else None
    container = set(str(probe.get("container") or "").split(","))
    if container & BROWSER_CONTAINERS and index == 0 and (not tracks or codec in BROWSER_AUDIO):
        return None
    return "copy"


def _own_library(src: Any) -> bool:
    """Plex or Jellyfin: files the household keeps itself."""
    return getattr(src, "type", None) in LIBRARY_SOURCE_TYPES


def _best_option(options: list[dict[str, Any]], preferred: list[str]) -> dict[str, Any] | None:
    """The source to play without asking: the first (by priority) with preferred audio, else the first."""
    return next((o for o in options if not preferred or o["preferred_audio_available"]), None) or (
        options[0] if options else None
    )


class PlaybackResolver:
    def __init__(
        self,
        *,
        sources: SourceService,
        catalog: CatalogService,
        channels: ChannelService,
        availability: AvailabilityService,
        progress: ProgressService,
        settings: SettingsService,
        deeplinks: DeeplinkProvider,
        meta: MetadataProvider,
        tokens: StreamTokens,
        active: ActiveStreams,
        buffer_live_channels: bool = False,
    ) -> None:
        self._sources = sources
        self._catalog = catalog
        self._channels = channels
        self._availability = availability
        self._progress = progress
        self._settings = settings
        self._deeplinks = deeplinks
        self._meta = meta
        self.tokens = tokens
        self.active = active
        self._buffer_live_channels = buffer_live_channels
        self._probing: dict[str, asyncio.Future[dict[str, Any] | None]] = {}
        self._probe_retry: dict[str, float] = {}
        self._recording_probes: dict[str, tuple[tuple[str, int], dict[str, Any]]] = {}
        self._extras: dict[tuple[str, str], tuple[float, PlaybackExtras]] = {}
        self._navigator = EpisodeNavigator(
            title_row=catalog.title_row,
            stored_children=lambda row: catalog.children_rows(row, fetch=False),
            fetch_children=catalog.children_rows,
            copies=self._series_copies,
        )

    content_policy: Any = None
    auth: Any = None
    # ``MediaProbe`` and the proxy's admission gate for it; without them nothing is ever probed.
    probe: Any = None
    probe_slot: Any = None
    # ``StreamProxy.pin``: the probe opens the file as the viewer's playback will, so a source that
    # hands out per-viewer sessions sees one viewer and not two back to back.
    pin: Any = None
    # ``StreamRegistry``: who is streaming what, for the per-user stream limit.
    streams: Any = None
    # ``RecorderService``: finished recordings play as ``rec:<id>``.
    recorder: Any = None
    # ``ThumbnailService``: signs scrub-preview URLs; without it no descriptor offers previews.
    thumbnails: Any = None
    # ``ChapterFrames``: signs chapter-frame URLs for files with chapters but no chapter images.
    chapter_frames: Any = None
    # ``MediaAnalysis``: scrub previews and intro/credits markers the hub made for files without them.
    analysis: Any = None
    # ``StreamProxy.background_slot``: background work's admission, giving way to viewers.
    background_slot: Any = None

    async def _require_slot(self) -> None:
        """409 ``user_stream_limit`` when the caller's other devices already use every stream they may play."""
        from app.services.content_policy import active_principal

        principal = active_principal.get()
        if self.streams is not None and principal is not None and principal.user_id:
            await self.streams.require_slot(principal.user_id, principal.session_id, principal.limits.max_streams)

    async def _require_iptv(self, src: Any) -> None:
        """403 ``iptv_disabled`` / 409 ``user_iptv_limit`` for a stream from an IPTV source the caller may not open."""
        from app.services.content_policy import active_principal

        principal = active_principal.get()
        if self.streams is not None and principal is not None and principal.user_id and is_iptv(src):
            await self.streams.require_iptv(principal.user_id, principal.session_id, principal.limits)

    def _admit(
        self,
        principal: Any,
        profile_id: str,
        ref: str,
        title: str | None,
        kind: str | None,
        client: str,
        src: Any = None,
        delivery: Delivery | None = None,
    ) -> None:
        if self.streams is not None and principal is not None and principal.user_id:
            self.streams.admit(
                principal.user_id,
                profile_id,
                principal.session_id,
                ref,
                title=title,
                kind=kind,
                client=client,
                limit=principal.limits.max_streams,
                iptv=src is not None and is_iptv(src),
                source_id=src.id if src is not None else None,
                iptv_limit=principal.limits.max_iptv_streams,
                delivery=delivery,
            )

    def _governed(self) -> bool:
        """Does the content policy apply to whoever is asking? Under the legacy flag, to everyone;
        otherwise to a caller their own rating limits restrict."""
        from app.services.content_policy import active_principal

        return self.content_policy is not None and self.content_policy.applies_to(active_principal.get())

    async def _require_content(self, profile_id: str, ref: str, at: datetime | None = None) -> None:
        if self._governed():
            await self.content_policy.require(profile_id, ref, at=at)

    async def resolve(
        self,
        profile_id: str,
        hub_id: str,
        *,
        source_id: str | None = None,
        variant_id: str | None = None,
        allow_unverified_audio: bool = False,
        client: str = "web",
        catchup_programme_id: str | None = None,
        rewind_at: datetime | None = None,
        https_site: bool = False,
        audio_track: int | None = None,
        start_position_ms: int | None = None,
        room: RoomScope | None = None,
        max_height: int | None = None,
        preview_only: bool = False,
        max_bitrate_kbps: int | None = None,
        video_hevc: str | None = None,
        screen_hdr: bool | None = None,
        device_audio: list[str] | None = None,
        burn_subtitle: int | None = None,
    ) -> dict[str, Any]:
        """``max_height`` caps the quality of a film this server converts for a browser (see
        ``capped_height``), or for a TV that asked for the converted form of a selected file
        (``android_tv_compatible``). It is not for a TV playing the file itself, nor for a room, whose
        members share one stream or are steered together; a channel is delivered as it is.
        ``max_bitrate_kbps``, ``video_hevc`` and ``screen_hdr`` (whether the TV's screen shows HDR, ``None``
        when it did not say) belong to that TV form alone (``tv_quality``), as does ``device_audio`` (the
        sound the TV plays, for its surround: ``device_fit.converted_sound``) and ``burn_subtitle`` (a
        picture subtitle drawn into the picture: ``picture_subtitle_names``)."""
        if rewind_at is not None and (catchup_programme_id or not hub_id.startswith("ch:")):
            raise ServiceError("Rewind requires a channel and cannot be combined with programme catch-up.")
        requested_ref.set(catchup_programme_id or hub_id)
        policy_at = rewind_at
        if catchup_programme_id:
            await self._require_content(profile_id, catchup_programme_id)
            policy_at = (await self._channels.programme(catchup_programme_id)).start
        await self._require_content(profile_id, hub_id.removeprefix("trailer:"), at=policy_at)
        if (
            hub_id.startswith("trailer:")
            and self.content_policy is not None
            and self.content_policy.enabled
            and self.content_policy.is_restricted(await self.content_policy.profile(profile_id))
        ):
            raise Forbidden("External trailers require owner access", code="content_restricted")
        compatible = client == "android_tv_compatible"
        if compatible and (room or not variant_id or not hub_id.startswith(("lib:", "tmdb:"))):
            raise ServiceError("Compatible TV playback requires a selected file.")
        client = client if client in ("web", "web_hls", "web_canvas", "android_tv", "android_tv_compatible") else "web"
        web = client != "android_tv"
        if not web or room is not None:
            max_height = None
        if not compatible:
            max_bitrate_kbps = video_hevc = screen_hdr = device_audio = burn_subtitle = None
            if max_height == 2160:
                max_height = None  # a browser is sent 1080p at most
        if hub_id.startswith("rec:"):
            return await self._resolve_recording(profile_id, hub_id, client, audio_track, start_position_ms, max_height)
        if not web and room is None:
            # The TV plays the file itself and switches tracks itself; the field is accepted, not used.
            audio_track = start_position_ms = None
        if hub_id.startswith("trailer:"):
            return await self._resolve_trailer(profile_id, hub_id)
        if hub_id.startswith("prog:") and not catchup_programme_id:
            catchup_programme_id = hub_id
            prog = await self._channels.programme(hub_id)
            chans = await self._channels_for_epg(prog.epg_channel, prog.feed)
            if not chans:
                raise NotFound("no channel for programme")
            hub_id = ids.channel_id(chans[0].source_id, chans[0].ext_id)
        try:
            h = ids.parse(hub_id)
        except ValueError as exc:
            raise NotFound("unknown id") from exc
        if h.scheme == "ch":
            if source_id and source_id != h.a:
                raise NotFound("channel does not belong to the selected source")
            await self._check_channel_audio(profile_id, hub_id, variant_id, allow_unverified_audio)
            return await self._resolve_channel(
                profile_id,
                hub_id,
                client,
                catchup_programme_id,
                https_site,
                rewind_at,
                bool(variant_id and allow_unverified_audio),
                max_height=max_height,
                buffer_allowed=not preview_only and room is None,
            )
        if h.scheme == "lib":
            row = await self._catalog.title_row(h.a, h.b)
            if row is None:
                raise NotFound("title not found")
            row, audio_track = await self._select_audio(
                profile_id,
                [row],
                variant_id,
                allow_unverified_audio,
                source_id,
                audio_track=audio_track,
                probe=web and not compatible,
                hub_id=hub_id,
            )
            playback_id = ids.lib_id(row.source_id, row.ext_id) if row.kind == "episode" else hub_id
            return await self._resolve_title(
                profile_id,
                row,
                playback_id,
                client,
                https_site,
                audio_consent=bool(variant_id and allow_unverified_audio),
                audio_track=audio_track,
                start_position_ms=start_position_ms,
                room=room,
                max_height=max_height,
                preview_only=preview_only,
                max_bitrate_kbps=max_bitrate_kbps,
                video_hevc=video_hevc,
                screen_hdr=screen_hdr,
                device_audio=device_audio,
                burn_subtitle=burn_subtitle,
            )
        if h.scheme == "tmdb" and h.a in ("movie", "tv") and h.b.isdigit():
            return await self._resolve_tmdb(
                profile_id,
                h.a,
                int(h.b),
                hub_id,
                source_id,
                client,
                https_site,
                variant_id,
                allow_unverified_audio,
                audio_track=audio_track,
                start_position_ms=start_position_ms,
                room=room,
                max_height=max_height,
                preview_only=preview_only,
                max_bitrate_kbps=max_bitrate_kbps,
                video_hevc=video_hevc,
                screen_hdr=screen_hdr,
                device_audio=device_audio,
                burn_subtitle=burn_subtitle,
            )
        raise NotFound("unknown id")

    async def device_gaps(self, variant_id: str, device: dict[str, Any]) -> list[str]:
        """What of a selected library file a TV cannot play, by what it says it decodes (``device_fit``)."""
        try:
            h = ids.parse(variant_id)
        except ValueError:
            return []
        if h.scheme != "lib":
            return []
        row = await self._catalog.title_row(h.a, h.b)
        return device_fit.gaps(row.extra, device) if row is not None else []

    # ------------------------------------------------------------------ media probe
    def _probe_applies(self, src: Source, target: StreamTarget) -> bool:
        """A file this server may open and ffprobe can read; manifests describe themselves."""
        if self.probe is None or not self.probe.available or target.live:
            return False
        if "never" in (self._sources.proxy_policy(src).lower(), str(self._settings.get("proxy_mode") or "").lower()):
            return False  # the owner said this server does not open the source's streams
        path = target.url.split("?", 1)[0].lower()
        mime = (target.mime or "").lower()
        if path.endswith((".m3u8", ".mpd")) or "mpegurl" in mime or "dash" in mime:
            return False
        return target.url.startswith(("http://", "https://"))

    async def _probe_file(
        self, row: Title, src: Source, target: StreamTarget, profile_id: str, pin_key: str | None = None
    ) -> dict[str, Any] | None:
        """This row's probe, from the cache or by asking the file now. ``None``: could not be learned.

        Only ever called for the one title being opened: a probe holds an upstream connection for up
        to ten seconds, so it also has to be admitted like a stream on a connection-limited source.
        """
        cached = cached_probe(row.extra)
        if cached is not None:
            return cached
        key = ids.lib_id(row.source_id, row.ext_id)
        if self._probe_retry.get(key, 0.0) > time.monotonic():
            return None
        running = self._probing.get(key)
        if running is None:
            from app.services.content_policy import active_principal

            principal = active_principal.get()
            viewer = pin_key or play_key(
                src.id, target.url, profile_id, principal.session_id if principal is not None else None
            )
            running = asyncio.ensure_future(self._run_probe(key, row, src, target, viewer))
            self._probing[key] = running
            running.add_done_callback(lambda _: self._probing.pop(key, None))
        # Shielded: a second request for the same title may be waiting on this probe.
        found = await asyncio.shield(running)
        if found is not None:
            row.extra = {**(row.extra or {}), "probe": found}
        return found

    async def _run_probe(
        self, key: str, row: Title, src: Source, target: StreamTarget, viewer: str
    ) -> dict[str, Any] | None:
        from sqlalchemy import select

        found: dict[str, Any] | None = None
        try:
            async with contextlib.AsyncExitStack() as stack:
                if self.probe_slot is not None:
                    await stack.enter_async_context(self.probe_slot(src.id, self._sources.max_connections(src)))
                url = target.url
                if self.pin is not None:
                    url = await self.pin(viewer, url, dict(target.headers))
                found = await self.probe.run(url, dict(target.headers))
        except Conflict:
            return None  # every connection is in use; never take one from a viewer to probe
        except Exception as exc:
            log.warning("media probe failed", extra={"source": src.id, "err": type(exc).__name__})
        if found is None:
            self._probe_retry[key] = time.monotonic() + PROBE_RETRY_S
            return None
        async with self._sources._db.session() as s:
            stored = (
                await s.execute(select(Title).where(Title.source_id == row.source_id, Title.ext_id == row.ext_id))
            ).scalar_one_or_none()
            if stored is not None:
                stored.extra = {**(stored.extra or {}), "probe": found}
                await s.commit()
        return found

    async def _probe_row(self, row: Title, profile_id: str) -> None:
        """Probe a listed variant whose source reported no audio tracks (``/playback/options``)."""
        if self.probe is None or not self.probe.available or cached_probe(row.extra) is not None:
            return
        try:
            src, prov = await self._sources.provider_for(row.source_id)
            if not src.enabled or not isinstance(prov, PlaybackProvider):
                return
            target = await prov.stream_for_item(row_to_item(row))
        except Exception:
            return  # resolving the stream fails loudly at playback; options stay unverified
        if self._probe_applies(src, target):
            await self._probe_file(row, src, target, profile_id)

    async def _audio_options(self, profile_id: str, rows: list[Title], probe: bool = False) -> list[dict[str, Any]]:
        sources = await self._sources.rows_by_id()
        preferred = await self._catalog.audio_languages(profile_id)
        options = []
        probes = MAX_OPTION_PROBES if probe else 0
        allowed = None
        if self._governed():
            allowed = await self.content_policy.allowed_refs(
                profile_id, [ids.lib_id(r.source_id, r.ext_id) for r in rows]
            )
        for row in sorted(
            rows, key=lambda r: (getattr(sources.get(r.source_id), "priority", 100), r.source_id, r.ext_id)
        ):
            src = sources.get(row.source_id)
            if allowed is not None and ids.lib_id(row.source_id, row.ext_id) not in allowed:
                continue
            if src is None or not src.enabled:
                continue
            evidence_row = row
            if row.kind in ("show", "series", "season"):
                try:
                    evidence_row = await self._next_episode(profile_id, row)
                except NotFound:
                    continue
            extra = evidence_row.extra or {}
            if probes > 0 and not has_provider_tracks(extra) and cached_probe(extra) is None:
                probes -= 1
                await self._probe_row(evidence_row, profile_id)
                extra = evidence_row.extra or {}
            info = audio_info(extra, label=row.title, group=row.group_name, language=row.language)
            tracks = probe_tracks(extra)
            wanted = preferred_track(tracks, preferred)
            options.append(
                {
                    "variant_id": ids.lib_id(row.source_id, row.ext_id),
                    "source_id": row.source_id,
                    "source_name": src.name,
                    "provider_label": row.title,
                    **edition_info(row, rows),
                    "kind": row.kind,
                    "year": row.year,
                    **info,
                    "audio_tracks": tracks,
                    "preferred_audio_track": wanted,
                    # Its picture and sound (4K, HDR, Atmos), for the version picker; None when unknown.
                    "media_quality": quality_of(extra, evidence_row.quality),
                    # A probed file's tracks can each be selected, so any of them may satisfy the profile.
                    # A file in the household's own library with no language tag on its audio is a file
                    # the household chose, not an unknown dub in a provider's catalog: it is not passed
                    # over for another source. One tagged in other languages only still is.
                    "preferred_audio_available": preferred_audio(info, preferred)
                    or wanted is not None
                    or (not info["audio_verified"] and _own_library(src)),
                }
            )
        return options

    async def _channel_audio_option(self, profile_id: str, hub_id: str) -> dict[str, Any]:
        ch = await self._authorized_channel(profile_id, hub_id)
        src = await self._sources.get(ch.source_id)
        preferred = await self._catalog.audio_languages(profile_id)
        info = audio_info(ch.data or {}, label=ch.name, group=ch.group_name)
        # Even a provider language tag is only a hint unless actual audio-track
        # metadata was retained. Never promote inferred Channel.language to proof.
        info["language_hint"] = normalise_code(ch.language) or info["language_hint"]
        return {
            "variant_id": ids.channel_id(ch.source_id, ch.ext_id),
            "source_id": ch.source_id,
            "source_name": src.name,
            "provider_label": ch.name,
            "kind": "channel",
            "year": None,
            **info,
            "preferred_audio_available": preferred_audio(info, preferred),
        }

    async def _check_channel_audio(
        self, profile_id: str, hub_id: str, variant_id: str | None, allow_unverified_audio: bool
    ) -> None:
        """A channel plays when it is opened: the household asked never to be stopped to confirm a
        channel's audio. Almost no channel carries track evidence, so a confirmation stood in front
        of every channel change. A channel has one source, so there is nothing to choose between;
        the player still picks a track in the profile's languages when a stream tags its tracks."""
        option = await self._channel_audio_option(profile_id, hub_id)
        if variant_id is not None and variant_id != option["variant_id"]:
            raise NotFound("audio variant does not belong to this channel")

    @staticmethod
    def _audio_signature(option: dict[str, Any], index: int | None, preferred: list[str]) -> dict[str, Any]:
        return {
            "languages": option["audio_languages"],
            "default": option["default_audio_language"],
            "tracks": [[t["index"], t["language"], t.get("title")] for t in option["audio_tracks"]],
            "preferred": preferred,
            "index": index,
        }

    async def _remembered(
        self, profile_id: str, hub_id: str, options: list[dict[str, Any]], preferred: list[str]
    ) -> tuple[bool, dict[str, Any] | None, int | None]:
        saved = await self._progress.source_preference(profile_id, hub_id)
        if saved is None:
            return False, None, None
        option = next((o for o in options if o["variant_id"] == saved.variant_id), None)
        index = saved.audio.get("index")
        if option and option["audio_verified"] and saved.audio == self._audio_signature(option, index, preferred):
            return True, option, index
        return True, None, None

    async def remember(self, profile_id: str, hub_id: str, variant_id: str | None, index: int | None) -> None:
        if not hub_id.startswith(("lib:", "tmdb:")):
            raise ServiceError("Choose a library edition to remember.")
        await self._require_content(profile_id, hub_id)
        if variant_id is None:
            await self._progress.save_source_preference(profile_id, hub_id, None, {})
            return
        choices = await self.options(profile_id, hub_id)
        option = next((o for o in choices["options"] if o["variant_id"] == variant_id), None)
        if option is None:
            raise NotFound("This edition is unavailable.")
        await self._require_content(profile_id, variant_id)
        if not option["audio_verified"]:
            raise Conflict("Audio must be verified before this edition can be remembered.")
        if index is None:
            index = option["preferred_audio_track"]
        if index is None and not option["default_audio_language"]:
            raise Conflict("Choose an identified audio track before remembering this edition.")
        if index is not None and not any(
            t["index"] == index and t["language"] != "und" for t in option["audio_tracks"]
        ):
            raise Conflict("Choose an available, identified audio track.")
        signature = self._audio_signature(option, index, choices["preferred_languages"])
        await self._progress.save_source_preference(profile_id, hub_id, variant_id, signature)

    async def options(
        self, profile_id: str, hub_id: str, source_id: str | None = None, *, probe: bool = True
    ) -> dict[str, Any]:
        await self._require_content(profile_id, hub_id)
        try:
            h = ids.parse(hub_id)
        except ValueError as exc:
            raise NotFound("unknown id") from exc
        rows: list[Title] = []
        channel_id = hub_id if h.scheme == "ch" else None
        if h.scheme == "prog":
            prog = await self._channels.programme(hub_id)
            channels = await self._channels_for_epg(prog.epg_channel, prog.feed)
            if not channels:
                raise NotFound("no channel for programme")
            channel_id = ids.channel_id(channels[0].source_id, channels[0].ext_id)
        if channel_id:
            option = await self._channel_audio_option(profile_id, channel_id)
            if source_id and source_id != option["source_id"]:
                raise NotFound("channel does not belong to the selected source")
            # A channel is never held for an audio choice (see ``_check_channel_audio``).
            preferred = await self._catalog.audio_languages(profile_id)
            return {
                "id": hub_id,
                "preferred_languages": preferred,
                "options": [option],
                "automatic_variant_id": option["variant_id"],
                "selection_required": False,
            }
        if h.scheme == "lib":
            row = await self._catalog.title_row(h.a, h.b)
            if row is not None:
                rows = [row]
        elif h.scheme == "tmdb" and h.a in ("movie", "tv") and h.b.isdigit():
            sources = await self._sources.rows_by_id()
            meta = await self._meta.details(h.a, int(h.b)) if self._meta.enabled else None
            _, rows = await self._availability.badges_for(
                h.a,
                tmdb_id=int(h.b),
                imdb_id=meta.imdb_id if meta else None,
                title=meta.title if meta else None,
                year=meta.year if meta else None,
                sources=sources,
                is_in_app=self._sources.registry.is_in_app,
            )
        elif h.scheme != "ch":
            raise NotFound("unknown id")
        if source_id:
            rows = [row for row in rows if row.source_id == source_id]
        options = await self._audio_options(profile_id, rows, probe=probe)
        preferred = await self._catalog.audio_languages(profile_id)
        remembered, chosen, track = await self._remembered(profile_id, hub_id, options, preferred)
        automatic = chosen if remembered else _best_option(options, preferred)
        return {
            "id": hub_id,
            "preferred_languages": preferred,
            "options": options,
            "automatic_variant_id": automatic["variant_id"] if automatic else None,
            "remembered": remembered,
            "remembered_audio_track": track,
            "selection_required": remembered and chosen is None,
        }

    async def _select_audio(
        self,
        profile_id: str,
        rows: list[Title],
        variant_id: str | None,
        allow_unverified_audio: bool,
        source_id: str | None = None,
        *,
        audio_track: int | None = None,
        probe: bool = False,
        hub_id: str,
    ) -> tuple[Title, int | None]:
        """The variant that plays: the one named, else the best guess for the profile's languages.

        Never held for a confirmation (the owner's decision: "if there is only one stream, never ask me";
        "if one Spanish one sneaks through, my ears aren't going to bleed"). Provider audio is almost
        never verified, so a hold stood in front of nearly every film. Preferred languages still steer:
        a source with verified or listed preferred audio wins, and the player picks a tagged track in
        those languages when a file has several. The viewer can still pick any source themselves.
        """
        if source_id:
            rows = [row for row in rows if row.source_id == source_id]
        options = await self._audio_options(profile_id, rows, probe=probe)
        preferred = await self._catalog.audio_languages(profile_id)
        remembered, chosen, saved_track = await self._remembered(profile_id, hub_id, options, preferred)
        if remembered and not chosen and not (variant_id and allow_unverified_audio):
            raise Conflict(
                "Your saved edition or audio changed. Choose again.",
                code="audio_selection_required",
                extra={"remembered_edition_changed": True},
            )
        if chosen and (not variant_id or variant_id == chosen["variant_id"]):
            variant_id = chosen["variant_id"]
            if audio_track is None:
                audio_track = saved_track
        if variant_id:
            selected = next((o for o in options if o["variant_id"] == variant_id), None)
            if selected is None:
                raise NotFound("variant does not belong to this title or source")
        else:
            selected = _best_option(options, await self._catalog.audio_languages(profile_id))
            if selected is None:
                raise NotFound("no playable variants for this title")
        row = next(r for r in rows if ids.lib_id(r.source_id, r.ext_id) == selected["variant_id"])
        if row.kind in ("show", "series", "season"):
            row = await self._next_episode(profile_id, row)
        return row, audio_track

    async def _resolve_trailer(self, profile_id: str, hub_id: str) -> dict[str, Any]:
        """``trailer:<title id>`` → hand-off to the YouTube app (specific video if TMDB knows one)."""
        title_id = hub_id.split(":", 1)[1]
        try:
            h = ids.parse(title_id)
        except ValueError as exc:
            raise NotFound("unknown id") from exc
        title: str | None = None
        year: int | None = None
        poster: str | None = None
        media_type: str | None = None
        tmdb_id: int | None = None
        if h.scheme == "tmdb" and h.b.isdigit():
            media_type, tmdb_id = h.a, int(h.b)
            meta = await self._meta.details(media_type, tmdb_id) if self._meta.enabled else None
            if meta:
                title, year, poster = meta.title, meta.year, meta.poster
        elif h.scheme == "lib":
            row = await self._catalog.title_row(h.a, h.b)
            if row is None:
                raise NotFound("title not found")
            title, year = row.title, row.year
            if row.tmdb_id:
                media_type, tmdb_id = ids.tmdb_type_for_kind(row.kind), row.tmdb_id
        else:
            raise NotFound("unknown id")
        if not title:
            raise NotFound("title not found")
        key = None
        if media_type and tmdb_id and self._meta.enabled:
            try:
                key = await self._meta.trailer_key(media_type, tmdb_id)
            except Exception:
                key = None
        if key:
            url = f"https://www.youtube.com/watch?v={quote(key, safe='')}"
        else:
            query = " ".join(x for x in (title, str(year) if year else "", "trailer") if x)
            url = f"https://www.youtube.com/results?search_query={quote_plus(query)}"
        return {
            "id": hub_id,
            "mode": PlaybackMode.HANDOFF.value,
            "url": None,
            "mime": None,
            "headers": {},
            "live": False,
            "resume_position_ms": 0,
            "duration_ms": None,
            "title": title,
            "subtitle": "Trailer on YouTube",
            "poster": poster,
            "channel_context": None,
            "handoff": {
                "service_key": "youtube",
                "android_package": "com.google.android.youtube.tv",
                "android_uri": url,
                "android_component": None,
                "android_extras": {},
                "web_url": url,
                "supports_title_link": key is not None,
            },
        }

    async def _channels_for_epg(self, epg_channel: str, feed: str) -> list[Channel]:
        from sqlalchemy import select

        async with self._sources._db.session() as s:
            return list(
                (
                    await s.execute(
                        select(Channel)
                        .join(Source, Source.id == Channel.source_id)
                        .where(
                            Channel.epg_id == epg_channel,
                            Channel.source_id == feed,
                            Source.enabled.is_(True),
                        )
                        .order_by(Channel.id)
                    )
                ).scalars()
            )

    async def rewind_capability(self, profile_id: str, hub_id: str) -> dict[str, Any]:
        ch = await self._authorized_channel(profile_id, hub_id)
        return archive_window(ch)

    async def _authorized_channel(self, profile_id: str, hub_id: str, at: datetime | None = None) -> Channel:
        async with self._sources._db.session() as session:
            if await session.get(Profile, profile_id) is None:
                raise NotFound("profile not found")
        await self._require_content(profile_id, hub_id, at=at)
        from app.services.content_policy import active_policy

        reset = active_policy.set(None)
        try:
            ch = await self._channels.channel_by_hub_id(hub_id)
        finally:
            active_policy.reset(reset)
        src = await self._sources.get(ch.source_id)
        if not src.enabled:
            raise NotFound("channel source is disabled")
        return ch

    # ------------------------------------------------------------------ channels
    async def _resolve_channel(
        self,
        profile_id: str,
        hub_id: str,
        client: str,
        catchup_programme_id: str | None,
        https_site: bool,
        rewind_at: datetime | None = None,
        audio_consent: bool = False,
        max_height: int | None = None,
        buffer_allowed: bool = False,
    ) -> dict[str, Any]:
        policy_at = rewind_at
        if catchup_programme_id:
            await self._require_content(profile_id, catchup_programme_id)
            policy_at = (await self._channels.programme(catchup_programme_id)).start
        ch = await self._authorized_channel(profile_id, hub_id, at=policy_at)
        await self._require_slot()
        src, prov = await self._sources.provider_for(ch.source_id)
        await self._require_iptv(src)
        if not isinstance(prov, LiveProvider):
            raise ServiceError("source cannot play live channels")
        info = row_to_channel(ch)
        target: StreamTarget | None
        title = display_name(ch.name)
        subtitle = None
        archive_start = archive_end = None
        if rewind_at is not None:
            archive_start, archive_end = archive_request(ch, rewind_at)
            pinfo = ProgrammeInfo(
                channel=ch.epg_id or ch.ext_id, start=archive_start, stop=archive_end, title="Provider archive"
            )
            if self._governed():
                await self.content_policy.require_channel_interval(profile_id, hub_id, pinfo.start, pinfo.stop)
            target = await prov.catchup_for_channel(info, pinfo)
            if target is None:
                raise ServiceError("Provider did not supply the advertised archive.", code="rewind_unavailable")
            subtitle = "Provider archive · " + archive_start.isoformat()
        elif catchup_programme_id:
            await self._require_content(profile_id, catchup_programme_id)
            prog = await self._channels.programme(catchup_programme_id)
            now = datetime.now(UTC)
            if prog.feed != ch.source_id or prog.epg_channel != ch.epg_id:
                raise NotFound("programme does not belong to this channel")
            if ch.catchup_days <= 0 or prog.start < now - timedelta(days=ch.catchup_days) or prog.stop > now:
                raise ServiceError("Programme is outside provider archive retention.", code="catchup_unavailable")
            archive_start, archive_end = prog.start, prog.stop
            pinfo = ProgrammeInfo(channel=prog.epg_channel, start=prog.start, stop=prog.stop, title=prog.title)
            if self._governed():
                await self.content_policy.require_channel_interval(profile_id, hub_id, pinfo.start, pinfo.stop)
            target = await prov.catchup_for_channel(info, pinfo)
            if target is None:
                raise ServiceError("catch-up not available for this programme", code="catchup_unavailable")
            subtitle = prog.title
        else:
            target = await prov.stream_for_channel(info)
        # channel context: position within the profile's current default list
        ctx = None
        try:
            ctx = await self._channels.context_for_channel(profile_id, ch.id)
        except Exception:
            ctx = None
        desc = self._descriptor(
            profile_id,
            src,
            hub_id,
            target,
            client,
            https_site,
            channel_key=None if catchup_programme_id or rewind_at is not None else f"{src.id}:{ch.ext_id}",
            title=title,
            subtitle=subtitle,
            poster=self._catalog.image_fn({src.id: src})(src, ch.logo, ids.channel_id(ch.source_id, ch.ext_id)),
            policy_ref=hub_id,
            policy_at=archive_start,
            policy_until=archive_end,
            kind="channel",
            canvas_height=max_height if client == "web_canvas" else None,
            buffer_allowed=buffer_allowed and target.live and not catchup_programme_id and rewind_at is None,
        )
        # A channel is never held for its audio: the preferred languages only steer the track choice.
        desc.update(await self._runtime_audio(profile_id, ch.data or {}))
        desc["archive_start"] = archive_start
        desc["archive_end"] = archive_end
        desc["channel_context"] = ctx
        return desc

    # ------------------------------------------------------------------ titles
    async def _next_episode(self, profile_id: str, show: Title) -> Title:
        await self._progress.merge_account_state(profile_id, [show])
        kids = await self._catalog.children_rows(show)
        eps = [k for k in kids if k.kind == "episode"]
        if not eps:
            raise NotFound("no episodes")
        for e in eps:
            p = await self._progress.get(profile_id, ids.lib_id(e.source_id, e.ext_id))
            if p is None or not p.completed:
                return e
        return eps[0]

    async def room_episode(
        self, profile_id: str, hub_id: str, variant_id: str | None = None
    ) -> tuple[Title, Title] | None:
        """The (show, episode) a watch room made from ``hub_id`` is on, or None when that is not a show.

        The episode is the one ``resolve`` would start for this profile now: the next one of the
        variant named, or of the variant ``resolve`` would pick. It is asked once, for whoever
        makes the room, because members who each resolved the show would each get their own.
        Nothing is probed or opened, and nothing is refused over audio: each member's own
        resolution of the episode still answers for that.
        """
        try:
            h = ids.parse(hub_id)
        except ValueError:
            return None
        rows: list[Title] = []
        if h.scheme == "lib":
            row = await self._catalog.title_row(h.a, h.b)
            rows = [row] if row is not None else []
        elif h.scheme == "tmdb" and h.a == "tv" and h.b.isdigit():
            rows = (await self._tmdb_matches(h.a, int(h.b)))[3]
        rows = [r for r in rows if r.kind in ("show", "series", "season")]
        if not rows:
            return None
        options = await self._audio_options(profile_id, rows)
        if variant_id:
            chosen = next((o for o in options if o["variant_id"] == variant_id), None)
            if chosen is None:
                raise NotFound("variant does not belong to this title or source")
        elif options:
            chosen = _best_option(options, await self._catalog.audio_languages(profile_id)) or options[0]
        else:
            raise NotFound("no playable variants for this title")
        show = next(r for r in rows if ids.lib_id(r.source_id, r.ext_id) == chosen["variant_id"])
        return show, await self._next_episode(profile_id, show)

    async def _resolve_title(
        self,
        profile_id: str,
        row: Title,
        hub_id: str,
        client: str,
        https_site: bool,
        progress_ids: list[str] | None = None,
        display_title: str | None = None,
        audio_consent: bool = False,
        audio_track: int | None = None,
        start_position_ms: int | None = None,
        room: RoomScope | None = None,
        max_height: int | None = None,
        preview_only: bool = False,
        max_bitrate_kbps: int | None = None,
        video_hevc: str | None = None,
        screen_hdr: bool | None = None,
        device_audio: list[str] | None = None,
        burn_subtitle: int | None = None,
    ) -> dict[str, Any]:
        await self._require_content(profile_id, ids.lib_id(row.source_id, row.ext_id))
        await self._require_slot()
        display_title = display_title or await self._catalog.display_title(row)
        src, prov = await self._sources.provider_for(row.source_id)
        await self._require_iptv(src)
        if not isinstance(prov, PlaybackProvider):
            raise ServiceError("source cannot play titles")
        try:
            target = await prov.stream_for_item(row_to_item(row))
        except LookupError as exc:
            raise NotFound(str(exc)) from exc
        except Exception as exc:
            raise BadGateway("could not resolve stream from source") from exc
        lib = ids.lib_id(row.source_id, row.ext_id)
        keys = [hub_id, lib, self._catalog.item_hub_id(row), *(progress_ids or [])]
        # The one user linked to the library server's account resumes where that account is, if newer.
        await self._progress.merge_account_state(profile_id, [row])
        p = await self._progress.get(profile_id, *keys)
        # Provider resume belongs to the shared source account, not this profile.
        canonical = self._catalog.item_hub_id(row)
        kind = ids.tmdb_type_for_kind(row.kind)
        peers = await self._catalog.rows_for_tmdb(kind, row.tmdb_id) if kind and row.tmdb_id else [row]
        edition = edition_info(row, peers)
        duration = target.duration_ms or edition["runtime_ms"]
        resume = await self._progress.edition_resume(profile_id, canonical, edition["edition_id"], lib, duration, p)
        target.resume_position_ms = safe_position(resume, duration)
        if start_position_ms is not None:
            start_position_ms = safe_position(start_position_ms, duration)
            target.resume_position_ms = start_position_ms
        subtitle = target.subtitle
        if row.kind == "episode":
            subtitle = f"S{row.season_number or 0:02d}E{row.episode_number or 0:02d}" + (
                f" · {target.subtitle}" if target.subtitle else ""
            )
        image = self._catalog.image_fn({src.id: src})
        can_retry = src.type == SourceType.PLEX.value and room is None and self._probe_applies(src, target)
        vod = None
        if client == "android_tv_compatible":
            if not can_retry:
                raise Conflict("Compatible playback is unavailable for this file.", code="compatible_unavailable")
            # A direct decoder already rejected this file, or the viewer asked for another quality.
            # Even an H.264 input may have an unsupported profile or level, so emit a fresh stream: the
            # quality the viewer chose when there is one, else H.264 at 1080p at most (``tv_quality`` says
            # which codec, size and rate), with stereo AAC, or the surround the TV plays (``converted_sound``).
            vod = await self._web_vod(
                profile_id, row, src, target, audio_track, start_position_ms, max_height=max_height or 1080
            )
            vod.video = "transcode"
            vod.max_height, vod.max_kbps, vod.hevc = tv_quality(
                asked=max_height,
                kbps=max_bitrate_kbps,
                decodes=video_hevc,
                hw=str(self._settings.get("transcode_hw") or "none"),
                height=vod.height,
                hdr=vod.hdr,
                deep=vod.deep,
                dolby_only=vod.dolby_only,
                screen_hdr=screen_hdr,
            )
            vod.max_kbps = held_to_cap(vod.max_height, vod.max_kbps, playback_cap_kbps.get())
            if audio_track is not None:
                vod.audio_track = audio_track
            # Every language the file has, not only the one it starts in, and its text subtitles: the TV
            # switches among them itself, as it does in the file.
            vod.renditions = bool(vod.tracks) and (len(vod.tracks) > 1 or bool(subtitle_names(vod.subtitles)))
            vod.sound = device_fit.converted_sound(vod.tracks, device_audio)
            # Picture subtitles cannot travel beside the stream, so the TV is told which there are and may
            # ask for one drawn into the picture.
            vod.picture_subtitles = picture_subtitle_names(vod.subtitles)
            if burn_subtitle is not None:
                if burn_subtitle not in {n for n, *_ in vod.picture_subtitles}:
                    raise ServiceError("That subtitle cannot be shown on this stream.", code="subtitle_unavailable")
                vod.burn_subtitle = burn_subtitle
            client = "android_tv"
        elif room is not None and self._room_shares(src, target):
            # One session for every member, whatever their client: planned as for a browser, opened
            # (and probed) as the room so the source sees a single viewer.
            vod = await self._web_vod(
                profile_id, row, src, target, audio_track, room.position_ms, pin_key=f"room:{room.code}"
            )
            room.shared = True
            room.source_id, room.url, room.headers = src.id, target.url, dict(target.headers)
            room.max_connections = self._sources.max_connections(src)
            room.variant_id, room.vod = lib, vod
            room.title, room.kind = None if row.adult else display_title, row.kind
        elif client == "web_canvas" or (client != "android_tv" and self._probe_applies(src, target)):
            vod = await self._web_vod(
                profile_id, row, src, target, audio_track, start_position_ms, max_height=max_height
            )
        if client == "web_canvas" and vod is not None:
            vod.max_height = max_height
        desc = self._descriptor(
            profile_id,
            src,
            hub_id,
            target,
            client,
            https_site,
            channel_key=None,
            title=display_title,
            subtitle=subtitle,
            poster=image(src, row.poster, ids.lib_id(row.source_id, row.ext_id)),
            vod=vod,
            kind=row.kind,
            private=bool(row.adult),
            room=room.code if room is not None and room.shared else None,
            # Whatever a probe has already learned; nothing is probed for the sake of this.
            probe=cached_probe(row.extra),
        )

        desc["tv_compatible_available"] = can_retry and client == "android_tv" and vod is None
        # Whether the converted form can be HEVC (a picture above 1080p, HDR kept): said with the
        # file and with the converted form alike, so the TV's list of qualities stays the same.
        desc["tv_hevc_available"] = (
            can_retry and client == "android_tv" and str(self._settings.get("transcode_hw") or "none") == "nvenc"
        )
        desc.update(await self._runtime_audio(profile_id, row.extra or {}))
        if room is None:
            # A watch room plays on together: no skipping or moving on by one member.
            desc.update(await self._player_extras(profile_id, row, src, prov, self._probe_applies(src, target)))
        if vod is not None and vod.tracks and desc["audio_track"] is not None:
            # The server encodes exactly one track, so that track is the whole answer.
            track = vod.tracks[desc["audio_track"]]
            known = track["language"] != "und"
            desc.update(
                audio_languages=[track["language"]] if known else [],
                audio_verified=known,
                audio_evidence="media_probe" if known else "unknown",
                default_audio_language=track["language"] if known else None,
            )
            if audio_track is not None:
                desc["audio_language_required"] = False
        desc.update(edition)
        desc["variant_id"] = lib
        if room is None and not preview_only:
            desc["progress_session_id"] = await self._progress.start_edition(
                profile_id, canonical, edition["edition_id"], lib
            )
        return desc

    # ------------------------------------------------------------------ player extras
    async def _player_extras(
        self, profile_id: str, row: Title, src: Source, prov: Any, openable: bool = False
    ) -> dict[str, Any]:
        """``markers``, ``chapters``, ``thumbnails``, and for an episode ``show``, its numbers, ``next``
        and ``previous``.

        Looked up side by side within ``EXTRAS_TIMEOUT_S``; a part that fails or is late is simply
        absent (empty markers and chapters, null previews and neighbours). Playback never waits
        longer or fails for it. ``openable``: this server may open the file itself (``_probe_applies``),
        so a chapter without an image of its own can be offered a frame taken from the file.
        """
        out: dict[str, Any] = {
            "markers": [],
            "chapters": [],
            "thumbnails": None,
            "show": None,
            "season_number": row.season_number if row.kind == "episode" else None,
            "episode_number": row.episode_number if row.kind == "episode" else None,
            "next": None,
            "previous": None,
        }

        async def extras() -> None:
            if not isinstance(prov, PlaybackExtrasProvider):
                return
            found = await self._file_extras(src, prov, row)
            out["markers"] = [{"type": m.type, "start_ms": m.start_ms, "end_ms": m.end_ms} for m in found.markers]
            if found.preview_index_url and self.thumbnails is not None:
                out["thumbnails"] = self.thumbnails.descriptor(src.id, found.preview_index_url, absolute)
            if found.chapters:
                image = self._catalog.image_fn({src.id: src})
                out["chapters"] = [
                    {
                        "title": c.title,
                        "start_ms": c.start_ms,
                        "end_ms": c.end_ms,
                        "thumb": image(src, c.thumb_url, None) if c.thumb_url else None,
                    }
                    for c in found.chapters
                ]

        async def neighbours() -> None:
            if row.kind != "episode":
                return
            near = await self._navigator.neighbours(row)
            srcs = await self._sources.rows_by_id()
            image = self._catalog.image_fn(srcs)
            if near.show is not None:
                out["show"] = {"id": hub_id_for_title(near.show), "title": near.show.title}
            for key, ep in (("next", near.next), ("previous", near.previous)):
                if ep is not None and await self._may_offer(profile_id, ep, srcs):
                    out[key] = up_next(ep, image(srcs.get(ep.source_id), ep.poster, None))
                    if key == "next" and ep.source_id == src.id and isinstance(prov, DownloadProvider) and not ep.adult:
                        out["download_next_id"] = ids.lib_id(ep.source_id, ep.ext_id)

        async def bounded(part: Any, name: str) -> None:
            try:
                await asyncio.wait_for(part(), EXTRAS_TIMEOUT_S)
            except Exception as exc:
                log.info("player extras left out", extra={"part": name, "err": type(exc).__name__})

        await asyncio.gather(bounded(extras, "markers"), bounded(neighbours, "episodes"))
        await bounded(lambda: self._hub_made(row, src, out, openable), "analysis")
        if not out["chapters"]:
            # The file's own chapters, when a probe has already read them; nothing is probed for this.
            probe = cached_probe(row.extra) or {}
            out["chapters"] = [{**c, "thumb": None} for c in probe.get("chapters") or [] if isinstance(c, dict)]
        out["chapters"] = self._finish_chapters(out["chapters"], row, src, openable and out["thumbnails"] is None)
        return out

    async def _hub_made(self, row: Title, src: Source, out: dict[str, Any], openable: bool) -> None:
        """Fill in the scrub previews and markers the source lacks from what the hub made itself
        (``MediaAnalysis``), and queue what is still missing for a file the hub can open."""
        if self.analysis is None or row.kind not in ("movie", "episode", "vod"):
            return
        found = await self.analysis.lookup(row)
        if out["thumbnails"] is None and found.preview_interval_ms and self.thumbnails is not None:
            out["thumbnails"] = self.thumbnails.local_descriptor(
                src.id, row.ext_id, found.preview_interval_ms, absolute
            )
        if not out["markers"] and found.markers:
            out["markers"] = [
                {"type": m["type"], "start_ms": m["start_ms"], "end_ms": m["end_ms"]}
                for m in found.markers
                if m.get("type") in ("intro", "credits")
            ]
        if openable:
            self.analysis.played(
                row,
                previews=out["thumbnails"] is None and found.previews_state is None,
                intro=row.kind == "episode" and not out["markers"] and found.intro_state is None,
            )

    def _finish_chapters(
        self, chapters: list[dict[str, Any]], row: Title, src: Source, frames: bool
    ) -> list[dict[str, Any]]:
        """Names unnamed chapters "Chapter N", ends each open one where the next starts, and gives a
        chapter without an image a frame of the file when ``frames`` (there is no scrub preview to
        fall back on). With a scrub preview ``thumb`` stays null: the player asks it at ``start_ms``."""
        offer = frames and self.chapter_frames is not None and self.chapter_frames.available
        out: list[dict[str, Any]] = []
        for i, c in enumerate(chapters):
            following = chapters[i + 1]["start_ms"] if i + 1 < len(chapters) else None
            end = c.get("end_ms")
            if end is None and following is not None and following > c["start_ms"]:
                end = following
            thumb = c.get("thumb")
            if thumb is None and offer:
                thumb = self.chapter_frames.url(src.id, row.ext_id, c["start_ms"], absolute)
            out.append(
                {
                    "title": c.get("title") or f"Chapter {i + 1}",
                    "start_ms": c["start_ms"],
                    "end_ms": end,
                    "thumb": thumb,
                }
            )
        return out

    @contextlib.asynccontextmanager
    async def open_for_frames(self, source_id: str, ext_id: str) -> AsyncIterator[tuple[str, dict[str, str]]]:
        """The URL and headers to read one title's file for a chapter frame (``ChapterFrames``).

        Opened as a media probe is: only a file this server may open, admitted against the source's
        connection limit (``Conflict`` when every connection is in use) and pinned like a playback.
        """
        row = await self._catalog.title_row(source_id, ext_id)
        if row is None:
            raise NotFound("title not found")
        src, prov = await self._sources.provider_for(source_id)
        if not src.enabled or not isinstance(prov, PlaybackProvider):
            raise NotFound("title not found")
        target = await prov.stream_for_item(row_to_item(row))
        if not self._probe_applies(src, target):
            raise NotFound("file cannot be opened here")
        async with contextlib.AsyncExitStack() as stack:
            if self.probe_slot is not None:
                await stack.enter_async_context(self.probe_slot(src.id, self._sources.max_connections(src)))
            url = target.url
            if self.pin is not None:
                url = await self.pin(f"chapter-frames:{src.id}:{ext_id}", url, dict(target.headers))
            yield url, dict(target.headers)

    @contextlib.asynccontextmanager
    async def open_for_analysis(
        self, source_id: str, ext_id: str, stop: Callable[[], None]
    ) -> AsyncIterator[tuple[str, dict[str, str]]]:
        """The URL and headers to read one title's file for background analysis (``MediaAnalysis``).

        Only a file this server may open. On a connection-limited source only while nobody plays from
        it and into a free connection, and ``stop`` is called the moment a viewer needs it (anyone
        resolving a title of the source, or the proxy admitting anything: ``background_slot``). Never
        pinned to a viewer's session. ``NotFound`` when the file cannot be opened here, ``Conflict``
        when every connection is in use.
        """
        row = await self._catalog.title_row(source_id, ext_id)
        if row is None:
            raise NotFound("title not found")
        src, prov = await self._sources.provider_for(source_id)
        if not src.enabled or not isinstance(prov, PlaybackProvider):
            raise NotFound("title not found")
        target = await prov.stream_for_item(row_to_item(row))
        if not self._probe_applies(src, target):
            raise NotFound("file cannot be opened here")
        limit = self._sources.max_connections(src)
        # A merged title (tmdb:...) may be any source's: it counts as this one's too.
        prefixes = (f"lib:{src.id}:", f"ch:{src.id}:", "tmdb:")
        async with contextlib.AsyncExitStack() as stack:
            if limit and self.streams is not None:
                # A viewer playing straight from the source holds a connection the proxy cannot see.
                if self.streams.source_active(src.id):
                    raise Conflict("Source connection limit is occupied.", code="source_busy")

                def on_admit(ref: str) -> None:
                    if ref.startswith(prefixes):
                        stop()

                self.streams.on_admit.append(on_admit)
                stack.callback(self.streams.on_admit.remove, on_admit)
            if self.background_slot is not None:
                await stack.enter_async_context(self.background_slot(src.id, limit, stop))
            yield target.url, dict(target.headers)

    async def source_extras(self, row: Title) -> PlaybackExtras | None:
        """What the title's own library server offers (markers, previews), or None if it offers nothing."""
        src, prov = await self._sources.provider_for(row.source_id)
        if not isinstance(prov, PlaybackExtrasProvider):
            return None
        return await self._file_extras(src, prov, row)

    async def _file_extras(self, src: Source, prov: PlaybackExtrasProvider, row: Title) -> PlaybackExtras:
        key, now = (src.id, row.ext_id), time.monotonic()
        hit = self._extras.get(key)
        if hit is not None and now - hit[0] < EXTRAS_TTL_S:
            return hit[1]
        found = await prov.playback_extras(row_to_item(row))
        if len(self._extras) > 1024:
            self._extras.clear()
        self._extras[key] = (now, found)
        return found

    async def _may_offer(self, profile_id: str, row: Title, srcs: dict[str, Source]) -> bool:
        """Would a resolve of this episode be allowed? Its source, the adult unlock and the rating limits."""
        src = srcs.get(row.source_id)
        if src is None or not src.enabled:
            return False
        if row.adult:
            from app.services.content_policy import active_principal

            principal = active_principal.get()
            permitted = principal is not None and "watch.adult" in getattr(principal, "permissions", ())
            if not (permitted and getattr(principal, "adult_unlocked", False)):
                return False
        if self._governed():
            ref = ids.lib_id(row.source_id, row.ext_id)
            return ref in await self.content_policy.allowed_refs(profile_id, [ref])
        return True

    async def _series_copies(self, show: Title) -> list[Title]:
        """Every library copy of ``show``'s series (the same TMDB id), the show itself first."""
        if not show.tmdb_id:
            return [show]
        rows = await self._catalog.rows_for_tmdb("tv", show.tmdb_id)
        return [show, *(r for r in rows if (r.source_id, r.ext_id) != (show.source_id, show.ext_id))]

    def _room_shares(self, src: Source, target: StreamTarget) -> bool:
        """Does a watch room play this from one upstream? A file this server may open, from a source
        that limits connections or is always proxied. Other titles cost no budget: each member plays their own."""
        policy = self._sources.proxy_policy(src).lower()
        if target.live or "never" in (policy, str(self._settings.get("proxy_mode") or "").lower()):
            return False
        if not target.url.startswith(("http://", "https://")):
            return False
        return bool(self._sources.max_connections(src)) or policy == "always"

    async def _web_vod(
        self,
        profile_id: str,
        row: Title,
        src: Source,
        target: StreamTarget,
        audio_track: int | None,
        start_position_ms: int | None,
        pin_key: str | None = None,
        max_height: int | None = None,
    ) -> WebVod:
        """Probe the file and plan its delivery to a browser (see ``web_vod_plan``).

        Seeking in the HLS form is restart-at-offset: the session starts at ``start_s`` (the requested
        position, else the profile's resume position, floored to ``VOD_START_STEP_S``) and the client
        asks for a new start when the viewer seeks outside what that session has produced.

        ``pin_key`` is a watch room planning its one session: the probe uses the room's upstream
        session, a file that cannot be probed is still planned (transcoded), and so is one a browser
        would have played as it is (copied).
        """
        probe = None
        if self._probe_applies(src, target):
            probe = await self._probe_file(row, src, target, profile_id, pin_key)
        vod = await self._plan_vod(
            profile_id, probe, target.duration_ms, target.resume_position_ms, audio_track, start_position_ms, max_height
        )
        if pin_key is not None and vod.video is None:
            vod.video = "copy"  # a room's members share one HLS session even when a browser could play the file
        return vod

    async def _plan_vod(
        self,
        profile_id: str,
        probe: dict[str, Any] | None,
        duration_ms: int | None,
        resume_ms: int | None,
        audio_track: int | None,
        start_position_ms: int | None,
        max_height: int | None = None,
    ) -> WebVod:
        """A probed (or unprobeable) file as a browser gets it: audio track, video plan, start offset.

        A quality cap below the source's height makes it a transcode whatever the browser could have
        decoded; a source that is no taller, or whose height is unknown, is planned as without one.
        So does a file whose bit rate is over the server's cap for where the request comes from
        (``playback_cap_kbps``), and any transcode is then held to that cap."""
        tracks = probe_tracks({"probe": probe}) if probe else []
        if audio_track is not None and probe is not None and audio_track >= len(tracks):
            raise ServiceError("This file has no such audio track.", code="audio_track_invalid")
        selected = audio_track if probe is not None else None
        if selected is None and tracks:
            preferred = await self._catalog.audio_languages(profile_id)
            wanted = preferred_track(tracks, preferred)
            selected = wanted if wanted is not None else default_track(tracks)
        raw_video = probe.get("video") if probe else None
        video = raw_video if isinstance(raw_video, dict) else {}
        duration_ms = duration_ms or (probe.get("duration_ms") if probe else None)
        start_ms = resume_ms if start_position_ms is None else start_position_ms
        start_s = vod_start_s(start_ms, duration_ms)
        cap = capped_height(video.get("height"), max_height)
        # Older probes may have only the 10-bit HEVC pixel format for a Dolby Vision file.
        color_convert = bool(
            video.get("dolby_vision")
            or video.get("transfer") in ("smpte2084", "arib-std-b67")
            or (video.get("codec") == "hevc" and "10" in str(video.get("pix_fmt")))
        )
        hdr = video.get("transfer") in ("smpte2084", "arib-std-b67")
        limit = playback_cap_kbps.get()
        bit_rate = probe.get("bit_rate") if probe else None
        over = limit is not None and isinstance(bit_rate, int) and bit_rate > limit * 1000
        plan = "transcode" if cap or color_convert or over else web_vod_plan(probe, selected)
        return WebVod(
            hdr=hdr,
            # "yuv420p10le", "p010le" and the like: more than 8 bits a sample.
            deep=hdr or bool(re.search(r"p0?1[02](le|be)?$", str(video.get("pix_fmt") or ""))),
            dolby_only=bool(video.get("dolby_vision")) and not hdr,
            color_convert=color_convert,
            video=plan,
            codec=video.get("codec"),
            width=video.get("width"),
            tracks=tracks,
            audio_track=selected,
            start_s=start_s,
            duration_ms=duration_ms,
            height=video.get("height") if isinstance(video.get("height"), int) else None,
            max_height=cap,
            subtitles=[s for s in (probe or {}).get("subtitles") or [] if isinstance(s, dict)],
            max_kbps=held_to_cap(cap, None, limit) if plan == "transcode" else None,
        )

    # ------------------------------------------------------------------ recordings
    async def _resolve_recording(
        self,
        profile_id: str,
        hub_id: str,
        client: str,
        audio_track: int | None,
        start_position_ms: int | None,
        max_height: int | None = None,
    ) -> dict[str, Any]:
        """``rec:<recording id>``: a recording's file, to anyone who may see the recording.

        The TV gets the file itself, with Range. A browser gets what it gets for any VOD file:
        the file is probed and, since it is Matroska, served as HLS with the video copied
        (H.264) or transcoded and one audio track encoded.
        """
        from app.services.content_policy import active_principal

        principal = active_principal.get()
        if self.recorder is None or principal is None:
            raise NotFound("recording not found")
        row, path = await self.recorder.playable(principal, hub_id.removeprefix("rec:"))
        await self._require_slot()
        p = await self._progress.get(profile_id, hub_id)
        resume = 0 if p is None or p.completed else p.position_ms
        vod: WebVod | None = None
        probe: dict[str, Any] | None = None
        if client != "android_tv":
            probe = await self._probe_recording(row.id, path)
            vod = await self._plan_vod(profile_id, probe, None, resume, audio_track, start_position_ms, max_height)
        canvas = client == "web_canvas"
        if canvas and vod is not None:
            vod.video = "canvas"
            vod.max_height = max_height
        plan = vod if vod is not None and vod.video is not None else None
        mode = PlaybackMode.HLS if plan is not None else PlaybackMode.PROXY
        device = client if client == "android_tv" else "web"
        title = row.title[:80]
        delivery = Delivery.plan(
            mode.value,
            video=plan.video if plan else None,
            codec=plan.codec if plan else None,
            source_height=plan.height if plan else None,
            max_height=plan.max_height if plan else None,
        )
        self._admit(principal, profile_id, hub_id, title, "recording", device, delivery=delivery)
        token = self.tokens.issue(
            StreamGrant(
                profile_id=profile_id,
                content_ref=hub_id,
                profile_version=principal.token_version,
                session_id=principal.session_id,
                source_id="",
                url=hub_id,  # the file is looked up when the grant is used, never named in it
                headers={},
                mode=mode.value,
                live=False,
                channel_key=None,
                transcode=False,
                canvas=canvas,
                vod_video=plan.video if plan else None,
                vod_codec=plan.codec if plan else None,
                vod_width=plan.width if plan else None,
                vod_height=plan.height if plan else None,
                color_convert=plan.color_convert if plan else False,
                max_height=plan.max_height if plan else None,
                audio_track=plan.audio_track if plan else None,
                start_s=plan.start_s if plan else 0,
                title=title,
                kind="recording",
                user_id=principal.user_id or None,
                user_version=principal.user_version,
                client=device,
            )
        )
        hls = mode == PlaybackMode.HLS
        desc: dict[str, Any] = {
            "id": hub_id,
            "mode": mode.value,
            "canvas": canvas,
            "url": absolute(f"/api/v1/stream/{token}/index.m3u8" if hls else f"/api/v1/stream/{token}"),
            "mime": "application/x-mpegURL" if hls else "video/x-matroska",
            "headers": {},
            "live": False,
            "resume_position_ms": int(resume or 0),
            "duration_ms": vod.duration_ms if vod is not None else None,
            "audio_tracks": vod.tracks if vod is not None else [],
            "audio_track": plan.audio_track if plan else None,
            "start_position_ms": plan.start_s * 1000 if plan else None,
            "picture_subtitles": [
                {"number": n, "language": lang, "name": name, "forced": forced}
                for n, lang, name, forced in (plan.picture_subtitles if plan else [])
            ],
            "burned_subtitle": plan.burn_subtitle if plan else None,
            "media_info": media_info(
                source_name=row.channel_name or None,
                probe=probe,
                audio_track=vod.audio_track if vod is not None else None,
                mode=mode.value,
                video_plan="canvas" if canvas else plan.video if plan else None,
                hw=str(self._settings.get("transcode_hw") or "none"),
                max_height=plan.max_height if plan else None,
            ),
            "title": row.title,
            "subtitle": row.subtitle or row.channel_name or None,
            "poster": None,
            "channel_context": None,
            "handoff": None,
            "drm": None,
        }
        desc.update(await self._runtime_audio(profile_id, {"probe": probe} if probe else {}))
        return desc

    async def _probe_recording(self, recording_id: str, path: Any) -> dict[str, Any] | None:
        """Probe a recording's file once per file; ``None`` without ffprobe or when it cannot be read."""
        if self.probe is None or not self.probe.available:
            return None
        stamp = (str(path), path.stat().st_size)
        held = self._recording_probes.get(recording_id)
        if held is not None and held[0] == stamp:
            return held[1]
        found: dict[str, Any] | None = await self.probe.run(str(path), {})
        if found is not None:
            if len(self._recording_probes) >= 256:
                self._recording_probes.clear()
            self._recording_probes[recording_id] = (stamp, found)
        return found

    async def _runtime_audio(self, profile_id: str, extra: dict[str, Any]) -> dict[str, Any]:
        preferred = await self._catalog.audio_languages(profile_id)
        info = audio_info(extra)
        return {
            "preferred_audio_languages": preferred,
            # Players steer to a preferred track when one is tagged, and never stop for one.
            "audio_language_required": False,
            **{
                key: info[key]
                for key in ("audio_languages", "audio_verified", "audio_evidence", "default_audio_language")
            },
        }

    async def _tmdb_matches(
        self, media_type: str, tmdb_id: int
    ) -> tuple[dict[str, Source], Any, list[dict[str, Any]], list[Title]]:
        """Where a TMDB title can be had: (sources, metadata, badges, the rows of enabled sources)."""
        sources = await self._sources.rows_by_id()
        meta = await self._meta.details(media_type, tmdb_id) if self._meta.enabled else None
        badges, matches = await self._availability.badges_for(
            media_type,
            tmdb_id=tmdb_id,
            imdb_id=meta.imdb_id if meta else None,
            title=meta.title if meta else None,
            year=meta.year if meta else None,
            sources=sources,
            is_in_app=self._sources.registry.is_in_app,
        )
        return sources, meta, badges, [m for m in matches if m.source_id in sources and sources[m.source_id].enabled]

    async def _resolve_tmdb(
        self,
        profile_id: str,
        media_type: str,
        tmdb_id: int,
        hub_id: str,
        source_id: str | None,
        client: str,
        https_site: bool,
        variant_id: str | None = None,
        allow_unverified_audio: bool = False,
        audio_track: int | None = None,
        start_position_ms: int | None = None,
        room: RoomScope | None = None,
        max_height: int | None = None,
        preview_only: bool = False,
        max_bitrate_kbps: int | None = None,
        video_hevc: str | None = None,
        screen_hdr: bool | None = None,
        device_audio: list[str] | None = None,
        burn_subtitle: int | None = None,
    ) -> dict[str, Any]:
        sources, meta, badges, matches = await self._tmdb_matches(media_type, tmdb_id)
        if matches and (not source_id or any(m.source_id == source_id for m in matches)):
            row, audio_track = await self._select_audio(
                profile_id,
                matches,
                variant_id,
                allow_unverified_audio,
                source_id,
                audio_track=audio_track,
                probe=client not in ("android_tv", "android_tv_compatible"),
                hub_id=hub_id,
            )
            playback_id = ids.lib_id(row.source_id, row.ext_id) if row.kind == "episode" else hub_id
            return await self._resolve_title(
                profile_id,
                row,
                playback_id,
                client,
                https_site,
                display_title=meta.title if meta and row.kind in ("movie", "vod") else None,
                audio_consent=bool(variant_id and allow_unverified_audio),
                audio_track=audio_track,
                start_position_ms=start_position_ms,
                room=room,
                max_height=max_height,
                preview_only=preview_only,
                max_bitrate_kbps=max_bitrate_kbps,
                video_hevc=video_hevc,
                screen_hdr=screen_hdr,
                device_audio=device_audio,
                burn_subtitle=burn_subtitle,
            )
        if not variant_id and not source_id and await self._progress.source_preference(profile_id, hub_id):
            raise Conflict(
                "Your saved edition is unavailable. Choose again.",
                code="audio_selection_required",
                extra={"remembered_edition_changed": True},
            )
        if variant_id:
            raise NotFound("variant does not belong to this title or source")
        chosen = None
        if source_id:
            chosen = next((b for b in badges if b["source_id"] == source_id), None)
            if chosen is None:
                raise NotFound("title not available on that source")
        elif badges:
            chosen = badges[0]
        if chosen is None:
            raise NotFound("no source can play this title")
        if (
            self.content_policy is not None
            and self.content_policy.enabled
            and self.content_policy.is_restricted(await self.content_policy.profile(profile_id))
        ):
            raise Forbidden("External app playback requires owner access", code="content_restricted")
        # hand-off
        svc = sources[chosen["source_id"]]
        link = await self._deeplinks.link_for(
            svc.service_key or "", tmdb_type=media_type, tmdb_id=tmdb_id, title=meta.title if meta else ""
        )
        if link is None:
            raise NotFound("service not in registry")
        return {
            "id": hub_id,
            "mode": PlaybackMode.HANDOFF.value,
            "url": None,
            "mime": None,
            "headers": {},
            "live": False,
            "resume_position_ms": 0,
            "duration_ms": (meta.runtime_min * 60000) if meta and meta.runtime_min else None,
            "title": meta.title if meta else svc.name,
            "subtitle": f"Open in {link.name}",
            "poster": meta.poster if meta else None,
            "channel_context": None,
            "handoff": {
                "service_key": link.service_key,
                "android_package": link.android_package or "",
                "android_uri": link.android_uri,
                "android_component": link.android_component,
                "android_extras": link.android_extras,
                "web_url": link.web_url,
                "supports_title_link": link.supports_title_link,
            },
        }

    # ------------------------------------------------------------------ descriptor
    def _descriptor(
        self,
        profile_id: str,
        src: Source,
        hub_id: str,
        target: StreamTarget,
        client: str,
        https_site: bool,
        *,
        channel_key: str | None,
        title: str,
        subtitle: str | None,
        poster: str | None,
        policy_ref: str | None = None,
        policy_at: datetime | None = None,
        policy_until: datetime | None = None,
        vod: WebVod | None = None,
        kind: str | None = None,
        private: bool = False,
        room: str | None = None,
        canvas_height: int | None = None,
        buffer_allowed: bool = False,
        probe: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        if client == "web_canvas" and "never" in (
            self._sources.proxy_policy(src).lower(),
            str(self._settings.get("proxy_mode") or "").lower(),
        ):
            raise Conflict(
                "This source does not allow server playback. Turn off Canvas streaming to play it.",
                code="canvas_unavailable",
            )
        mode = decide_mode(
            client=client,
            url=target.url,
            mime=target.mime,
            live=target.live,
            headers=target.headers,
            source_policy=self._sources.proxy_policy(src),
            global_mode=str(self._settings.get("proxy_mode") or "auto"),
            https_site=https_site,
            max_connections=self._sources.max_connections(src),
            active_on_source=self.active.count(src.id),
            cors_ok=self._sources.decrypt_config(src).get("cors", True) is not False,
        )
        if (
            self._buffer_live_channels
            and target.live
            and channel_key
            and "never"
            not in (self._sources.proxy_policy(src).lower(), str(self._settings.get("proxy_mode") or "").lower())
        ):
            # Produce one seekable HLS feed for the full tune, including remotely hosted HLS sources.
            mode = PlaybackMode.HLS
        if self._governed():
            # Only what this server serves itself is checked again while it plays.
            if target.live:
                mode = PlaybackMode.HLS
            elif mode == PlaybackMode.DIRECT:
                mode = PlaybackMode.PROXY
        from app.services.content_policy import active_principal

        principal = active_principal.get()
        if mode == PlaybackMode.DIRECT and not (principal is not None and principal.can("sources.manage")):
            # An upstream URL carries the source's credentials: a Plex token, an Xtream username
            # and password, a provider's signed query. It goes only to someone who manages the
            # sources and so holds them already. Everyone else plays through this server, whatever
            # the proxy settings say about the route.
            raw_live = target.live and (target.mime or "").lower() == "video/mp2t"
            mode = PlaybackMode.HLS if raw_live else PlaybackMode.PROXY
        # A file the browser cannot decode is served as HLS whatever the routing above chose.
        canvas = client == "web_canvas"
        if canvas and vod is not None:
            vod.video = "canvas"
        plan = vod if vod is not None and vod.video is not None else None
        if canvas or plan is not None:
            mode = PlaybackMode.HLS
        transcode = str(self._settings.get("transcode_hw") or "none") != "none" and bool(
            self._sources.decrypt_config(src).get("transcode")
        )
        url = target.url
        mime = target.mime
        headers = dict(target.headers)
        # Adult rows stay out of everything nobody asked for by id, a busy answer included.
        shown = None if private else title[:80]
        device = client if client == "android_tv" else "web"
        delivery = Delivery.plan(
            mode.value,
            video=plan.video if plan else "canvas" if canvas else None,
            codec=plan.codec if plan else None,
            source_height=plan.height if plan else None,
            max_height=plan.max_height if plan else canvas_height,
            max_kbps=plan.max_kbps if plan else None,
            hevc=plan.hevc if plan else None,
            live_transcode=transcode and plan is None and not canvas and mode == PlaybackMode.HLS,
            source_id=src.id,
        )
        self._admit(principal, profile_id, policy_ref or hub_id, shown, kind, device, src, delivery)
        if mode in (PlaybackMode.PROXY, PlaybackMode.HLS):
            token = self.tokens.issue(
                StreamGrant(
                    profile_id=profile_id,
                    content_ref=policy_ref or hub_id,
                    profile_version=principal.token_version if principal is not None else None,
                    session_id=principal.session_id if principal is not None else None,
                    policy_at=policy_at.isoformat() if policy_at else None,
                    policy_until=policy_until.isoformat() if policy_until else None,
                    source_id=src.id,
                    url=target.url,
                    headers=target.headers,
                    mode=mode.value,
                    live=target.live,
                    channel_key=channel_key,
                    transcode=transcode,
                    canvas=canvas,
                    buffer_allowed=buffer_allowed,
                    vod_video=plan.video if plan else None,
                    vod_codec=plan.codec if plan else None,
                    vod_width=plan.width if plan else None,
                    vod_height=plan.height if plan else None,
                    color_convert=plan.color_convert if plan else False,
                    max_height=plan.max_height if plan else canvas_height,
                    max_kbps=plan.max_kbps if plan else None,
                    hevc=plan.hevc if plan else None,
                    audio_track=plan.audio_track if plan else None,
                    audio_renditions=rendition_names(plan.tracks) if plan and plan.renditions else None,
                    subtitle_renditions=(subtitle_names(plan.subtitles) or None) if plan and plan.renditions else None,
                    audio_out=(plan.sound or None) if plan else None,
                    burn_subtitle=plan.burn_subtitle if plan else None,
                    burn_hdr=bool(
                        plan and plan.burn_subtitle is not None and plan.hevc and plan.hdr and not plan.color_convert
                    ),
                    start_s=plan.start_s if plan else 0,
                    length_known=bool(plan and plan.duration_ms),
                    title=shown,
                    kind=kind,
                    user_id=(principal.user_id or None) if principal is not None else None,
                    user_version=principal.user_version if principal is not None else None,
                    client=device,
                    room=room if plan is not None else None,
                )
            )
            if mode == PlaybackMode.HLS:
                url = absolute(f"/api/v1/stream/{token}/index.m3u8")
                mime = "application/x-mpegURL"
            else:
                url = absolute(f"/api/v1/stream/{token}")
            headers = {}
        return {
            "id": hub_id,
            "mode": mode.value,
            "url": url,
            "mime": mime,
            "canvas": canvas,
            "headers": headers,
            "live": target.live,
            "resume_position_ms": int(target.resume_position_ms or 0),
            "duration_ms": vod.duration_ms if vod is not None else target.duration_ms,
            "audio_tracks": vod.tracks if vod is not None else [],
            "audio_track": plan.audio_track if plan else None,
            "start_position_ms": plan.start_s * 1000 if plan else None,
            # As on the title's own resolve: a source pick (variant_id) plays the same converted form.
            "picture_subtitles": [
                {"number": n, "language": lang, "name": name, "forced": forced}
                for n, lang, name, forced in (plan.picture_subtitles if plan else [])
            ],
            "burned_subtitle": plan.burn_subtitle if plan else None,
            "media_info": media_info(
                source_name=src.name,
                probe=probe,
                audio_track=vod.audio_track if vod is not None else None,
                mode=mode.value,
                video_plan="canvas" if canvas else plan.video if plan else None,
                hw=str(self._settings.get("transcode_hw") or "none"),
                live_transcode=transcode and plan is None,
                max_height=plan.max_height if plan else canvas_height,
                max_bitrate_kbps=plan.max_kbps if plan else None,
            ),
            "title": title,
            "subtitle": subtitle,
            "poster": poster,
            "channel_context": None,
            "handoff": None,
            "drm": None,
        }


def episode_name(row: Title) -> str:
    """An episode's own name for the player (``Pilot``), else ``Episode 4``: no ``E4 ·`` prefix."""
    shown = ids.episode_display_title(row.title, row.episode_number)
    prefix = f"E{row.episode_number} · "
    return shown.removeprefix(prefix) if row.episode_number is not None else shown


def episode_code(row: Title) -> str:
    """``S2 · E3`` (or as much of it as is known)."""
    parts = [
        f"S{row.season_number}" if row.season_number is not None else "",
        f"E{row.episode_number}" if row.episode_number is not None else "",
    ]
    return " · ".join(p for p in parts if p)


def up_next(row: Title, image: str | None) -> dict[str, Any]:
    """The ``UpNext`` shape of a descriptor's ``next``/``previous``: what the player shows of an episode."""
    return {
        "id": ids.lib_id(row.source_id, row.ext_id),
        "title": episode_name(row),
        "subtitle": episode_code(row),
        "image": image,
        "duration_ms": row.duration_ms,
    }


def is_library(src: Source) -> bool:
    return SourceType(src.type) in LIBRARY_SOURCE_TYPES


def is_iptv(src: Any) -> bool:
    """An Xtream or M3U source: what the per-user IPTV allowance (``Limits.iptv``) governs."""
    return str(getattr(src, "type", "")) in {t.value for t in IPTV_SOURCE_TYPES}
