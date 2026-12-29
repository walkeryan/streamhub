"""Pydantic v2 models mirroring contracts/openapi.yaml components."""

from __future__ import annotations

from datetime import datetime
from typing import Annotated, Any, Literal

from pydantic import (
    AwareDatetime,
    BaseModel,
    ConfigDict,
    Field,
    SerializerFunctionWrapHandler,
    StrictBool,
    StringConstraints,
    model_serializer,
    model_validator,
)

SourceTypeL = Literal["plex", "jellyfin", "xtream", "m3u", "streaming_service"]
MediaKindL = Literal["movie", "show", "season", "episode", "channel", "vod", "series"]
RequestStateL = Literal["pending_approval", "approved", "sent", "available", "declined", "failed"]
RequestPhaseL = Literal[
    "requested",
    "approved",
    "searching",
    "downloading",
    "importing",
    "partially_available",
    "available",
    "declined",
    "failed",
    "stalled",
    "unknown",
]
RecordingStateL = Literal["scheduled", "recording", "done", "failed", "missed", "cancelled"]

# The one secret a person signs in with on shared devices is one of three kinds, each asked for its own way.
PinKindL = Literal["pin", "arrows", "password"]
_KIND = "pin: 4 to 8 digits; arrows: 4 to 8 of 2, 4, 6, 8; password: 6 to 64 characters. Wins over arrows"
_KIND_OUT = "how the PIN is asked for: a keypad, D-pad arrows or a password; null when there is none"
# Anywhere the person's own secret is checked rather than chosen it may be a password: the hash decides.
_SECRET_MAX = 64


class _M(BaseModel):
    model_config = ConfigDict(extra="ignore")


class _Known(_M):
    """A model that is sent without the fields nobody knows: absent, not null."""

    @model_serializer(mode="wrap")
    def _leave_out_unknown(self, handler: SerializerFunctionWrapHandler) -> dict[str, Any]:
        return {key: value for key, value in handler(self).items() if value is not None}


class Error(_M):
    remembered_edition_changed: bool | None = None
    code: str
    message: str
    missing: list[str] | None = Field(default=None, description="403 only: the permissions the caller lacks")


class StreamRecoveryConfirm(_M):
    confirm: Literal[True]


class Profile(_M):
    id: str
    name: str
    avatar: str | None = None
    is_admin: bool
    theme_id: str
    languages: list[str]
    has_pin: bool
    pin_kind: PinKindL | None = Field(default=None, description=_KIND_OUT)
    pin_arrows: int | None = Field(default=None, description="the PIN's length when it is an arrow pattern")
    kids: bool
    disclaimer_accepted_version: str | None = None

    has_password: bool = False
    content_restricted: bool = False


class ProfileWrite(_M):
    """Profile body for POST/PATCH (all fields optional; server-owned fields ignored)."""

    id: str | None = None
    name: str | None = None
    avatar: str | None = None
    is_admin: bool | None = None
    theme_id: str | None = None
    languages: list[str] | None = None
    has_pin: bool | None = None
    kids: bool | None = None
    pin: str | None = Field(default=None, description="optional 4-digit PIN on create")
    password: str | None = Field(default=None, description="admin only: change admin password")


class AuthTokens(_M):
    access_token: str
    refresh_token: str
    profile: Profile


class PlayerToken(_M):
    access_token: str
    expires_in: int


class NativeToken(_M):
    native_token: str


class NativeRefreshRequest(_M):
    native_token: str = Field("", max_length=8192)


class NativeTokens(_M):
    access_token: str
    native_token: str
    profile: Profile


class LoginRequest(_M):
    profile_id: str
    pin: str | None = None
    password: str | None = None


class PlexSignInStart(_M):
    return_to: str = Field(default="/", max_length=64, description="/, /pair, /pair?code=XXXXXX or /settings")
    invite: str = Field(default="", max_length=64, repr=False)
    link: bool = Field(default=False, description="signed in: link the Plex account to one's own user")


class PlexSignInUrl(_M):
    auth_url: str = Field(description="Plex's own sign-in page; the browser goes there and Plex sends it back")


class PlexSignInComplete(_M):
    state: str = Field(default="", max_length=64, repr=False)


class PasswordSignIn(_M):
    # Bounds only: what is a valid name or password is never said to someone signing in.
    username: str = Field(default="", max_length=64)
    password: str = Field(default="", max_length=256, repr=False)


class PasswordChange(_M):
    current_password: str | None = Field(default=None, max_length=256, repr=False)
    new_password: str = Field(max_length=256, repr=False)
    username: str | None = Field(default=None, max_length=64, description="only when setting a first password")


class InviteLookupRequest(_M):
    token: str = Field(default="", max_length=64, repr=False)


class InviteLookup(_M):
    valid: bool
    display_name: str | None = None
    username: str | None = Field(default=None, description="a setup link for someone who already has a username")
    setup: bool = Field(default=False, description="a password setup link for one existing user")


class InviteAccept(_M):
    token: str = Field(default="", max_length=64, repr=False)
    username: str = Field(default="", max_length=64)
    password: str = Field(default="", max_length=256, repr=False)


class SetupStatus(_M):
    required: bool = Field(description="a fresh server: no owner password chosen, nobody signed in")
    allowed_here: bool = Field(description="this browser may finish it: it is on the home network")


class SetupAdmin(_M):
    name: str = Field(max_length=64)
    password: str = Field(max_length=256, repr=False)


class SetupPublicAddress(_M):
    address: str | None = Field(description="the household's internet address as just looked up, or null")
    counted_as_home: bool = Field(description="the home_public_address setting")


class SetupLink(_M):
    url: str = Field(description="/invite/<token>; the token is never shown again")
    expires_at: datetime


class RefreshRequest(_M):
    refresh_token: str = ""


class DeviceCode(_M):
    device_code: str
    user_code: str
    expires_in: int
    interval: int


class DeviceLookupRequest(_M):
    user_code: str = Field(default="", max_length=64)


class DeviceLookup(_M):
    user_code: str
    ip: str | None = Field(default=None, description="where the device asked from, as the server saw it")
    user_agent: str | None = None
    expires_in: int


class DevicePoll(_M):
    device_code: str = ""


class DeviceApprove(_M):
    user_code: str = ""
    profile_id: str | None = None
    shared_device: bool = Field(default=False, description="a shared household device; needs users.manage")


# A PIN chosen as a D-pad arrow pattern is sent as the keypad digits of its arrows.
_ARROWS = "the PIN is an arrow pattern, sent as keypad digits: up 2, left 4, right 6, down 8 (no other digit)"


class PinBody(_M):
    pin: str | None = None
    kind: PinKindL | None = Field(default=None, description=_KIND)
    arrows: bool = Field(default=False, description=_ARROWS)
    current_pin: str | None = Field(default=None, max_length=_SECRET_MAX, repr=False)
    current_password: str | None = Field(default=None, max_length=256, repr=False)


class Disclaimer(_M):
    version: str
    text: str


class DisclaimerAccept(_M):
    version: str | None = None


class Source(_M):
    id: str
    type: SourceTypeL
    name: str
    enabled: bool
    priority: int
    region: str = "US"
    status: Literal["ok", "syncing", "error", "unauthenticated"]
    last_sync: datetime | None = None
    counts: dict[str, int] = Field(default_factory=dict)
    service_key: str | None = None
    config_summary: dict[str, Any] = Field(default_factory=dict)


class SourceCreate(_M):
    type: SourceTypeL
    name: str
    region: str | None = None
    service_key: str | None = None
    config: dict[str, Any] = Field(default_factory=dict)


class SourcePatch(_M):
    type: SourceTypeL | None = None
    name: str | None = None
    region: str | None = None
    service_key: str | None = None
    enabled: bool | None = None
    priority: int | None = None
    config: dict[str, Any] | None = None


class TestResult(_M):
    ok: bool
    message: str


class PlexPin(_M):
    pin_id: int
    code: str
    link_url: str


class ServiceInfo(_M):
    service_key: str
    name: str
    android_package: str | None = None
    android_component: str | None = None
    android_title_uri_template: str | None = None
    web_url: str
    supports_title_link: bool
    tmdb_provider_ids: list[int]


class SourceBadge(_M):
    source_id: str
    source_type: SourceTypeL
    name: str
    playable_in_app: bool
    kind: Literal["library", "vod", "live", "flatrate", "free", "ads", "rent", "buy"] | None = None
    quality: str | None = None


class Programme(_M):
    id: str
    channel_id: str
    start: datetime
    stop: datetime
    title: str
    description: str | None = None
    category: str | None = None
    icon: str | None = None
    catchup_available: bool = False
    is_sport: bool = False
    teams: list[str] = Field(default_factory=list)
    recording_state: RecordingStateL | None = None


class TileRequestProgress(_M):
    """What the title's request is doing, for a chip and a bar; ``MediaRequest.progress`` has the rest."""

    phase: RequestPhaseL
    percent: int | None = Field(default=None, ge=0, le=100)


class Tile(_M):
    id: str
    kind: MediaKindL
    title: str
    subtitle: str | None = None
    year: int | None = None
    poster: str | None = None
    backdrop: str | None = None
    logo: str | None = None
    rating: float | None = None
    progress_pct: float | None = None
    is_favorite: bool = False
    sources: list[SourceBadge]
    now_playing: Programme | None = None
    request_state: RequestStateL | None = None
    request_progress: TileRequestProgress | None = None
    requestable: bool = False


class Row(_M):
    id: str
    title: str
    layout: Literal["poster", "landscape", "hero", "channel"] = "poster"
    tiles: list[Tile]
    # Client route for the row's "See all"; absent when the row has no fuller listing.
    browse_path: str | None = None


class Home(_M):
    hero: list[Tile]
    rows: list[Row]


class CastMember(_M):
    name: str
    character: str
    photo: str | None = None
    id: str | None = Field(default=None, description="The person's hub id (tmdb:person:31), for GET /people/{id}")


class CrewMember(_M):
    """A director, creator or writer of a title."""

    id: str | None = Field(default=None, description="The person's hub id (tmdb:person:31)")
    name: str
    job: str = Field(description="Director, Creator, Screenplay, Writer, Teleplay, Story, Novel or Characters")
    department: Literal["Directing", "Writing"]
    photo: str | None = None


class Studio(_M):
    """A production company; its titles are GET /discover/{section}?company={tmdb_id}."""

    id: str = Field(description="tmdb:company:420")
    tmdb_id: int
    name: str
    logo: str | None = None


class EpisodeTile(Tile):
    """A season or episode of a series as the title page lists it, with the numbers it is ordered by."""

    season_number: int | None = None
    episode_number: int | None = None
    runtime_min: int | None = None
    overview: str | None = Field(
        default=None,
        description="An episode's short summary (the library's own, else TMDB's), at most about 300 characters",
    )


class ParentShow(_M):
    id: str
    title: str
    backdrop: str | None = None


class ParentSeason(_M):
    id: str
    title: str
    number: int | None = None


class TitleParent(_M):
    """Where a season or an episode sits: its show, its season, and its place in that season."""

    show: ParentShow | None = None
    season: ParentSeason | None = None
    episode_number: int | None = None
    episode_count: int | None = None
    episode_title: str | None = Field(default=None, description="The episode's own name, without the release line")


class SubtitleTrack(_Known):
    """One subtitle track of a file (see services/video_quality.py)."""

    language: str = Field(description="ISO 639-3 code (eng, fra), und when the file does not say")
    codec: str | None = Field(default=None, description="srt, ass, pgs, vobsub, mov_text, webvtt...")
    forced: bool = False
    external: bool | None = Field(default=None, description="True for a sidecar file beside the video")
    title: str | None = None


class MediaQuality(_Known):
    """The picture and sound of the best copy that plays here (see services/video_quality.py)."""

    resolution: Literal["4k", "1080p", "720p", "sd"] | None = None
    width: int | None = None
    height: int | None = None
    dynamic_range: Literal["dolby_vision", "hdr10_plus", "hdr10", "hlg", "sdr"] | None = None
    audio_channels: int | None = None
    atmos: bool | None = None
    video_codec: str | None = Field(default=None, description="hevc, h264, av1, vp9, mpeg2video...")
    video_profile: str | None = Field(default=None, description="The codec profile as the file names it: Main 10")
    subtitles: list[SubtitleTrack] | None = Field(default=None, description="Absent when unknown, empty when none")


class TitleRating(_Known):
    """One critic or audience score, on its source's own scale (``value`` out of ``max``)."""

    source: Literal["rt_critics", "rt_audience", "imdb", "metacritic", "letterboxd", "trakt", "tmdb"]
    value: float
    max: float
    votes: int | None = None
    url: str | None = None


class TitleDetail(Tile):
    resume_position_ms: int = 0
    overview: str = ""
    genres: list[str] = Field(default_factory=list)
    runtime_min: int | None = None
    cast: list[CastMember] = Field(default_factory=list)
    crew: list[CrewMember] = Field(default_factory=list)
    studios: list[Studio] = Field(default_factory=list)
    seasons: list[EpisodeTile] = Field(default_factory=list)
    episodes: list[EpisodeTile] = Field(default_factory=list)
    attribution: str = ""
    request_seasons: list[int] = Field(default_factory=list)
    request_missing: bool = False
    parent: TitleParent | None = None
    content_rating: str | None = None
    release_date: str | None = None
    media_quality: MediaQuality | None = None
    ratings: list[TitleRating] = Field(default_factory=list)


class TitleActivityEntry(_M):
    """What one profile of the household last did with a title."""

    profile_id: str
    name: str
    avatar: str | None = None
    picture: str | None = None
    me: bool = False
    action: Literal["watching", "finished", "listed"]
    at: datetime
    season_number: int | None = None
    episode_number: int | None = None
    progress_pct: float | None = None
    minutes_left: int | None = None
    season_finished: bool = False


class TitleActivity(_M):
    id: str
    entries: list[TitleActivityEntry] = Field(default_factory=list)


class SimilarTitles(_M):
    id: str
    tiles: list[Tile] = Field(default_factory=list)


class TitleVideo(_M):
    """A trailer, teaser, clip, featurette or behind-the-scenes video of a title."""

    id: str
    name: str
    type: str = Field(description="Trailer, Teaser, Clip, Featurette, Behind the Scenes, Bloopers, Opening Credits")
    site: Literal["YouTube", "Vimeo"]
    key: str
    official: bool = False
    language: str | None = None
    published_at: str | None = None
    thumbnail: str | None = None
    url: str


class TitleReview(_M):
    """A user review from TMDB."""

    id: str
    author: str
    username: str | None = None
    avatar: str | None = None
    rating: float | None = Field(default=None, description="Out of 10, when the reviewer gave one")
    created_at: str | None = None
    updated_at: str | None = None
    excerpt: str
    content: str
    url: str | None = None


class TitleExtras(_M):
    id: str
    videos: list[TitleVideo] = Field(default_factory=list)
    reviews: list[TitleReview] = Field(default_factory=list)


class TitleRecap(_M):
    """The full plot of a film or an episode (spoilers included), for a page to show only when asked."""

    id: str
    available: bool = False
    paragraphs: list[str] = Field(default_factory=list)
    source: Literal["wikipedia", "tmdb", "library"] | None = None
    source_label: str | None = None
    source_title: str | None = Field(None, description="The Wikipedia article (or the overview's title) it is from")
    source_url: str | None = None
    license: str | None = Field(None, description="CC BY-SA 4.0 for Wikipedia text")
    license_url: str | None = None
    attribution: str | None = None


class BrowsePage(_M):
    tiles: list[Tile]
    page: int
    total: int
    has_more: bool = False
    page_size: int = 60


class BrowseJump(_M):
    label: str
    offset: int


class BrowseJumps(_M):
    sort: str
    page_size: int = 60
    jumps: list[BrowseJump] = Field(default_factory=list)


class Shelf(_M):
    name: str
    count: int
    items: list[Tile]
    browse_path: str


class ShelfList(_M):
    shelves: list[Shelf]


class ActorCredit(_M):
    id: str
    title: str
    kind: Literal["movie", "tv"]
    year: int | None = None
    poster: str | None = None
    roles: list[str]


class PersonCredit(_M):
    """One title a person worked on, with what they did on it and whether it plays here."""

    id: str
    title: str
    kind: Literal["movie", "tv"]
    year: int | None = None
    release_date: str | None = None
    poster: str | None = None
    backdrop: str | None = None
    rating: float | None = None
    roles: list[str] = Field(default_factory=list, description="Characters played")
    jobs: list[str] = Field(default_factory=list, description="Crew jobs held (Director, Screenplay...)")
    departments: list[str] = Field(default_factory=list, description="Acting, Directing, Writing, Production...")
    episode_count: int | None = None
    in_library: bool = False
    sources: list[SourceBadge] = Field(default_factory=list)


class Person(_M):
    id: str
    tmdb_id: int
    name: str
    photo: str | None = None
    known_for_department: str | None = None
    birthday: str | None = None
    deathday: str | None = None
    place_of_birth: str | None = None
    biography: str | None = None
    imdb_id: str | None = None
    known_for: list[PersonCredit] = Field(default_factory=list)
    credits: list[PersonCredit] = Field(default_factory=list)
    attribution: str = ""


class ActorFilmography(_M):
    name: str
    photo: str | None = None
    known_for: list[ActorCredit]
    credits: list[ActorCredit]
    page: int
    has_more: bool


class DiscoveryPage(_M):
    tiles: list[Tile]
    page: int
    page_size: int = 20
    total: int | None = None
    has_more: bool = False
    coverage_note: str


class Channel(_M):
    id: str
    source_id: str
    ext_id: str
    number: int
    name: str
    logo: str | None = None
    group: str
    language: str
    language_source: Literal["tag", "db", "country", "group", "flag", "name", "user"] | None = None
    country: str | None = None
    country_source: Literal["tag", "group", "flag"] | None = None
    epg_id: str | None = None
    catchup_days: int = 0
    is_favorite: bool
    now: Programme | None = None
    next: Programme | None = None


class ChannelList(_M):
    list_id: str
    channels: list[Channel]
    total: int | None = None
    offset: int = 0
    limit: int | None = None


class LiveProgrammeEntry(_M):
    recording_id: str | None = None
    recording_resume_ms: int | None = None
    buffer_start: datetime | None = None
    buffer_resume: datetime | None = None


class LineupChange(_M):
    channel_id: str = Field(max_length=256)
    action: Literal["top", "up", "down", "hide", "show"]


class ChannelPatch(_M):
    number: int | None = None
    language: str | None = None
    group: str | None = None
    epg_id: str | None = None
    name: str | None = None


class ChannelGroup(_M):
    id: str
    source_id: str
    name: str
    parent: str | None = None
    path: str
    channel_count: int
    hidden: bool
    language_override: str | None = None


class GroupPatch(_M):
    hidden: bool | None = None
    language_override: str | None = None
    sort: int | None = None


class LanguageCount(_M):
    code: str
    name: str
    count: int


class SearchFeed(_M):
    programme_id: str
    channel_id: str
    channel_number: int
    channel_name: str
    channel_logo: str | None = None


class SearchProgramme(Programme):
    """A guide broadcast found by title: the programme on its first channel, and every channel carrying it."""

    on_now: bool
    channel_number: int
    channel_name: str
    channel_logo: str | None = None
    feeds: list[SearchFeed]


class SearchSection(_M):
    count: int = 0
    more: bool = False


class SearchSections(_M):
    titles: SearchSection = Field(default_factory=SearchSection)
    channels: SearchSection = Field(default_factory=SearchSection)
    programmes: SearchSection = Field(default_factory=SearchSection)


SearchSectionL = Literal["programmes", "channels", "titles"]


class SearchMatch(_M):
    id: str
    name: str


class SearchResults(_M):
    actors: list[SearchMatch] = Field(default_factory=list)
    services: list[SearchMatch] = Field(default_factory=list)
    results: list[Tile] = Field(default_factory=list)
    metadata_available: bool = False
    discovery_note: str = ""
    play_here: list[Tile]
    open_in_app: list[Tile]
    channels: list[Channel]
    programmes: list[SearchProgramme] = Field(default_factory=list)
    # Ids of the results that metadata discovery added: titles the library's own search did not list.
    discovered: list[str] = Field(default_factory=list)
    sections: SearchSections = Field(default_factory=SearchSections)
    order: list[SearchSectionL] = Field(default_factory=list)
    attribution: str


class PlaybackDevice(_M):
    """What a TV decodes, sent with each request so the hub can say what of a file it cannot play."""

    video_codecs: list[Annotated[str, Field(max_length=24)]] = Field(default_factory=list, max_length=32)
    hevc_main10: bool | None = None
    audio_codecs: list[Annotated[str, Field(max_length=24)]] = Field(default_factory=list, max_length=32)
    # What the screen shows (``hdr10``, ``hlg``, ``dolby_vision``…); empty for an SDR screen, ``None`` when
    # the TV could not tell. A screen that shows no HDR is sent 4K tone-mapped here (``tv_quality``).
    hdr: list[Annotated[str, Field(max_length=24)]] | None = Field(default=None, max_length=8)
    # The Dolby Vision profiles its decoder plays (5, 7, 8…); ``None`` when it did not say. A TV with a
    # Dolby Vision decoder that lists them is held to them: many play 5 and 8 but not Blu-ray's 7.
    dolby_vision_profiles: list[Annotated[int, Field(ge=0, le=20)]] | None = Field(default=None, max_length=16)
    # Whether the sound out of the TV carries Dolby Atmos (E-AC-3 JOC or TrueHD to a receiver); ``None``
    # when it could not tell.
    atmos: bool | None = None


class PlaybackRequest(_M):
    preview_only: bool = False
    id: str
    variant_id: str | None = Field(default=None, max_length=512)
    allow_unverified_audio: bool = False
    source_id: str | None = None
    client: Literal["android_tv", "web"] = "web"
    multiview: bool = False
    companion_id: str | None = None
    prefer_hls: bool = False
    prefer_canvas: bool = False
    recovery_generation: str | None = Field(default=None, max_length=64)
    catchup_programme_id: str | None = None
    rewind_at: AwareDatetime | None = None
    audio_track: int | None = Field(default=None, ge=0, le=255)
    start_position_ms: int | None = Field(default=None, ge=0)
    max_height: Literal[480, 720, 1080, 2160] | None = None
    # A TV's quality choice for the converted form of a file: the video rate it is held to, and what
    # the TV's HEVC decoder takes at 2160p ("main": 8-bit, "main10": 10-bit too).
    max_bitrate_kbps: int | None = Field(default=None, ge=300, le=80000)
    video_hevc: Literal["main", "main10"] | None = None
    # The converted form only: a picture subtitle (``picture_subtitles``) to draw into the picture.
    burn_subtitle: int | None = Field(default=None, ge=0, le=255)
    # The live channel this device is switching away from (another feed of the same game): its stream
    # here is stopped at once when nobody else uses it, instead of keeping the source's connection.
    replaces: str | None = Field(default=None, max_length=512)
    # A TV playing a file itself: what it decodes (see PlaybackDescriptor.device_gaps).
    device: PlaybackDevice | None = None


class AlternateFeed(_M):
    channel_id: str
    channel_name: str
    channel_number: int | None = None
    programme_id: str


class PlaybackAlternates(_M):
    event_id: str | None = None
    title: str | None = None
    alternates: list[AlternateFeed] = Field(default_factory=list)


class MultiviewRequest(_M):
    panes: list[PlaybackRequest] = Field(min_length=2, max_length=2)
    recovery_generation: str = Field(max_length=64)


class MultiviewRelease(_M):
    lease_id: str = Field(min_length=1, max_length=64)


class ChannelContext(_M):
    list_id: str
    index: int
    count: int


class Handoff(_M):
    service_key: str
    android_package: str
    android_uri: str | None = None
    android_component: str | None = None
    android_extras: dict[str, str] = Field(default_factory=dict)
    web_url: str
    supports_title_link: bool


class BufferWindow(_M):
    mode: Literal["local_buffer"] = "local_buffer"
    start: datetime | None = None
    end: datetime | None = None
    buffered_seconds: float = 0
    target_seconds: int = 3600
    recording_enabled: bool = True


class BufferLeaseResponse(_M):
    lease_id: str
    session_id: str
    window: BufferWindow


class BufferSeekResponse(_M):
    url: str
    window: BufferWindow


class BufferLeaseRequest(_M):
    stream_token: str = Field(min_length=1, max_length=16384)


class BufferViewerRequest(BufferLeaseRequest):
    position_at: AwareDatetime | None = None
    lease_id: str = Field(min_length=1, max_length=128)
    paused: bool = False


class BufferSeekRequest(BufferViewerRequest):
    at: AwareDatetime | None = None


class RewindCapability(_M):
    mode: Literal["provider_archive", "unavailable"]
    advertised_start: datetime | None = None
    advertised_end: datetime | None = None
    verified: bool = False
    recording_enabled: bool = False
    granularity_seconds: int = 60
    reason: str


class PictureSubtitle(_M):
    """A subtitle that is pictures (PGS, VobSub): the converted form can draw it into the picture."""

    number: int  # among the file's subtitles; ask for it as ``burn_subtitle``
    language: str = "und"
    name: str = ""
    forced: bool = False


class AudioTrack(_M):
    index: int
    language: str = "und"
    codec: str | None = None
    channels: int | None = None
    title: str | None = None
    default: bool = False


class MediaInfoVideo(_Known):
    codec: str | None = None
    width: int | None = None
    height: int | None = None
    frame_rate: float | None = None
    dynamic_range: Literal["sdr", "hdr10", "hlg"] | None = None


class MediaInfoAudio(_Known):
    codec: str | None = None
    channels: int | None = None
    language: str | None = None


class MediaInfo(_Known):
    source_name: str | None = None
    container: str | None = None
    bitrate_kbps: int | None = None
    video: MediaInfoVideo | None = None
    audio: MediaInfoAudio | None = None
    delivery: Literal["direct", "remux", "transcode"]
    encoder: Literal["hardware", "software"] | None = None
    output_width: int | None = None
    output_height: int | None = None
    max_height: Literal[480, 720, 1080, 2160] | None = None
    max_bitrate_kbps: int | None = None


class PlaybackMarker(_M):
    type: Literal["intro", "credits"]
    start_ms: int
    end_ms: int


class ShowRef(_M):
    id: str
    title: str


class UpNext(_M):
    """An episode either side of the one playing: ``id`` is a hub id ``/playback/resolve`` accepts."""

    id: str
    title: str
    subtitle: str
    image: str | None = None
    duration_ms: int | None = None


class Chapter(_M):
    """One chapter of the file playing. ``title`` is the file's name for it or "Chapter N".

    ``thumb`` is an image URL the player can GET as it is (signed, no credentials needed); null
    when the descriptor's ``thumbnails`` can show the chapter: ``thumbnails.url?ms=<start_ms>``.
    """

    title: str
    start_ms: int
    end_ms: int | None = None
    thumb: str | None = None


class Thumbnails(_M):
    """Scrub previews: ``GET <url>?ms=<position>`` answers the nearest frame as ``image/jpeg``."""

    url: str
    interval_ms: int


class PlaybackDescriptor(_M):
    download_next_id: str | None = None
    variant_id: str | None = None
    edition_id: str | None = None
    edition_label: str | None = None
    progress_session_id: str | None = None
    canvas: bool = False
    media_info: MediaInfo | None = None
    audio_tracks: list[AudioTrack] = Field(default_factory=list)
    audio_track: int | None = None
    start_position_ms: int | None = None
    picture_subtitles: list[PictureSubtitle] = Field(default_factory=list)
    burned_subtitle: int | None = None
    stream_epoch: int | None = None
    preferred_audio_languages: list[str] = Field(default_factory=list)
    audio_language_required: bool = True
    audio_languages: list[str] = Field(default_factory=list)
    audio_verified: bool = False
    audio_evidence: Literal["unknown", "audio_track_metadata", "media_probe"] = "unknown"
    default_audio_language: str | None = None
    id: str
    mode: Literal["direct", "proxy", "hls", "handoff"]
    url: str | None = None
    mime: str | None = None
    headers: dict[str, str] = Field(default_factory=dict)
    live: bool = False
    tv_compatible_available: bool = False
    device_gaps: list[str] = Field(default_factory=list)
    tv_hevc_available: bool = False
    buffer_available: bool = False
    archive_start: datetime | None = None
    archive_end: datetime | None = None
    resume_position_ms: int = 0
    duration_ms: int | None = None
    title: str
    subtitle: str | None = None
    poster: str | None = None
    channel_context: ChannelContext | None = None
    handoff: Handoff | None = None
    drm: None = None
    # The player's extras (titles only; empty or null elsewhere and in watch rooms).
    markers: list[PlaybackMarker] = Field(default_factory=list)
    chapters: list[Chapter] = Field(default_factory=list)
    show: ShowRef | None = None
    season_number: int | None = None
    episode_number: int | None = None
    next: UpNext | None = None
    previous: UpNext | None = None
    thumbnails: Thumbnails | None = None


class MultiviewDescriptor(_M):
    lease_id: str
    expires_in_seconds: int = 60
    panes: list[PlaybackDescriptor]


class ProgressReport(_M):
    progress_session_id: str | None = Field(default=None, max_length=40)
    variant_id: str | None = None
    watched: bool | None = None
    expected_profile_id: str | None = Field(default=None, max_length=128)
    id: str
    source_id: str | None = None
    position_ms: int
    duration_ms: int | None = None
    state: Literal["playing", "paused", "stopped"]


class Favorite(_M):
    kind: MediaKindL
    id: str
    sort: int | None = None


class WatchlistPut(_M):
    id: str


class Theme(_M):
    id: str = ""
    name: str
    builtin: bool = False
    tokens: dict[str, Any]


class Settings(_M):
    tmdb_api_key_set: bool = False
    mdblist_api_key_set: bool = False
    fanart_api_key_set: bool = False
    request_manager_configured: bool = False
    region: str = "US"
    sleep_timer_min: int | None = None
    epg_refresh_hours: int = 12
    transcode_hw: Literal["none", "vaapi", "nvenc", "qsv"] = "none"
    proxy_mode: Literal["auto", "always", "never"] = "auto"
    signup_mode: Literal["approval", "invite_only"] = "approval"
    plex_sign_in: bool = True
    password_sign_in: bool = True
    plex_friends_auto_approve: bool = Field(
        default=False, description="a first Plex sign-in by someone the owner's Plex server is shared with is a Friend"
    )
    notify_webhook_set: bool = False
    home_networks: str | None = Field(default=None, description="system.manage only: the home networks, as CIDRs")
    home_public_address: bool | None = Field(
        default=None, description="system.manage only: the household's own internet address counts as home"
    )
    home_public_address_seen: str | None = Field(
        default=None, description="system.manage only: that address as last looked up; null when off or unknown"
    )
    home_max_bitrate_kbps: int | None = Field(default=None, description="video kbit/s playback at home is held to")
    away_max_bitrate_kbps: int | None = Field(default=None, description="video kbit/s playback away is held to")
    tailscale_is_home: bool = Field(default=False, description="Tailscale's 100.64.0.0/10 counts as home for the caps")
    home_shelves: list[str] | None = Field(default=None, description="system.manage only: Home's shelves, in order")
    home_shelves_unknown: list[str] | None = Field(
        default=None, description="system.manage only: the home_shelves entries no shelf has right now"
    )
    scrub_previews: bool = Field(
        default=True, description="make scrub previews with ffmpeg for files whose source has none"
    )
    intro_detection: bool = Field(
        default=True, description="find intros and credits of episodes whose source marks none"
    )
    direct_addresses: list[str] | None = Field(
        default=None, description="system.manage only: origins a player may fetch video from directly, in order"
    )
    public_url: str | None = Field(
        default=None, description="system.manage only: the address the hub is reached at from outside; null if unset"
    )


class Connections(_M):
    direct: list[str] = Field(description="origins to try for video before this one, in order; may be empty")
    probe_key: str = Field(description="hex key: a direct address is this server if it answers /direct/probe with it")
    https_port: int | None = Field(
        None, description="port of the pinned HTTPS home route on this server's hosts; null while it is off"
    )
    cert_sha256: str | None = Field(
        None, description="SHA-256 of that route's certificate (DER), 64 lower-case hex digits; the one to trust there"
    )


class DirectProbe(_M):
    answer: str = Field(description="hex HMAC-SHA256 of the nonce under the probe key")


RemoteCheckId = Literal[
    "public_url", "reachable", "client_address", "https", "trusted_proxies", "websocket", "throughput", "overlay"
]


class RemoteAccessCheckItem(_M):
    id: RemoteCheckId
    title: str
    status: Literal["ok", "warning", "problem", "skipped"]
    summary: str = Field(description="what was found, in plain words")
    fix: str | None = Field(default=None, description="what to change, when there is something to change")


class RemoteAccessReport(_M):
    public_url: str | None = Field(description="the address checked: the public_url setting; null when unset")
    detected_url: str | None = Field(
        description="the https address the administrator's own browser reached the hub at, when it looks public"
    )
    mbps: float | None = Field(description="rough rate of the test download through the public address")
    checks: list[RemoteAccessCheckItem]


class RemoteAccessProbe(_M):
    seen: bool


class SettingsPatch(_M):
    region: str | None = None
    sleep_timer_min: int | None = None
    epg_refresh_hours: int | None = None
    transcode_hw: Literal["none", "vaapi", "nvenc", "qsv"] | None = None
    proxy_mode: Literal["auto", "always", "never"] | None = None
    signup_mode: Literal["approval", "invite_only"] | None = None
    plex_sign_in: StrictBool | None = None
    password_sign_in: StrictBool | None = None
    plex_friends_auto_approve: StrictBool | None = None
    notify_webhook: str | None = Field(default=None, max_length=1024, description="empty or null clears it")
    home_networks: str | None = Field(default=None, max_length=1024, description="null restores the defaults")
    home_public_address: StrictBool | None = None
    home_max_bitrate_kbps: int | None = Field(default=None, ge=1400, le=80000, description="null: no cap")
    away_max_bitrate_kbps: int | None = Field(default=None, ge=1400, le=80000, description="null: no cap")
    tailscale_is_home: StrictBool | None = None
    home_shelves: list[Annotated[str, Field(max_length=200)]] | None = Field(
        default=None, max_length=24, description="null or empty lets Home choose its shelves"
    )
    scrub_previews: StrictBool | None = None
    intro_detection: StrictBool | None = None
    direct_addresses: list[Annotated[str, Field(max_length=255)]] | None = Field(
        default=None, max_length=4, description="null or empty: video is fetched from the address everything else is"
    )
    public_url: str | None = Field(
        default=None, max_length=255, description="https address of the proxy or tunnel; empty or null clears it"
    )


class ClassificationRun(_M):
    classified: int
    failed: int
    remaining: int = Field(description="titles with a TMDB id still lacking fresh rating evidence")


class MediaAnalysisKind(_M):
    enabled: bool
    states: dict[str, int] = Field(
        description="titles by state: queued, running, fingerprinted (waiting for its season), done, skipped, failed"
    )


class MediaAnalysisJob(_M):
    kind: Literal["previews", "intro"]
    title: str
    started_at: str


class MediaAnalysisFailure(_M):
    kind: str
    error: str | None = None
    at: str | None = None


class MediaAnalysisStatus(_M):
    available: bool = Field(description="ffmpeg is installed and files can be opened here")
    fingerprint: Literal["chromaprint", "bands"] = Field(
        description="how episode audio is fingerprinted: chromaprint (fpcalc) or ffmpeg's band filters"
    )
    previews: MediaAnalysisKind
    intro: MediaAnalysisKind
    running: MediaAnalysisJob | None = None
    cache_bytes: int
    cache_max_bytes: int
    recent_failures: list[MediaAnalysisFailure] = Field(default_factory=list)


DashboardModeL = Literal["direct", "proxy", "hls", "handoff"]


class DashboardSession(_M):
    id: str = Field(description="stable for one stream while it plays; names nothing")
    user_id: str
    user_name: str | None = None
    profile_id: str
    profile_name: str | None = None
    device_kind: str | None = Field(default=None, description="browser, tv or api: the signed-in device")
    device_label: str | None = Field(default=None, description='"Chrome on Linux", "TV"')
    client: str | None = Field(default=None, description="web or android_tv; null for a hand-off")
    content_id: str | None = Field(default=None, description="the id that was resolved; null when the title is")
    title: str | None = Field(default=None, description="null for adult titles")
    kind: str | None = None
    source_id: str | None = None
    source_name: str | None = None
    mode: DashboardModeL = Field(
        description="direct: from the source itself; proxy: through this server as it is; hls: converted here; "
        "handoff: opened in another app"
    )
    video: Literal["copy", "transcode", "canvas"] | None = Field(
        default=None, description="converted streams: the video remuxed as it is, encoded here, or drawn for canvas"
    )
    video_codec: str | None = None
    height: int | None = Field(default=None, description="the height an encode is held to, or a copied file's own")
    source_height: int | None = None
    max_bitrate_kbps: int | None = None
    handoff_service: str | None = None
    address: str | None = Field(default=None, description="the client address playback was asked from")
    at_home: bool | None = Field(default=None, description="that address is on the home networks; null when unknown")
    started_at: datetime
    idle_s: int | None = Field(default=None, description="seconds since the stream last showed activity")
    source_type: str | None = Field(
        default=None, description="the source's type: plex, jellyfin, xtream or m3u; null when unknown"
    )
    can_stop: bool = Field(description="the owner can stop it; false for a hand-off to another app")


class DashboardPerson(_M):
    user_id: str
    name: str
    profile_id: str | None = None
    status: Literal["active", "pending", "suspended"]
    last_seen_at: datetime | None = None
    screens_open: int = Field(description="signed-in devices that asked GET /inbox in the last 30 seconds")


class DashboardSyncRun(_M):
    status: Literal["ok", "error"] | None = None
    started_at: datetime | None = None
    finished_at: datetime | None = None
    message: str | None = None
    consecutive_failures: int = 0


class DashboardSource(_M):
    id: str
    name: str
    type: str
    enabled: bool
    status: str
    syncing: bool
    last_sync: datetime | None = None
    next_sync: datetime | None = None
    last_error: str | None = None
    catalog: DashboardSyncRun
    epg: DashboardSyncRun
    consecutive_failures: int = Field(description="the larger of the catalog's and the guide's failures in a row")
    connections_in_use: int
    max_connections: int | None = None


class DashboardError(_M):
    at: datetime
    level: Literal["warning", "error", "critical"]
    logger: str
    message: str = Field(description="redacted, at most 500 characters")
    exception: str | None = None
    context: dict[str, str] = Field(default_factory=dict)
    count: int = Field(description="the same record repeated straight after itself")


class AdminDashboard(_M):
    generated_at: datetime
    sessions: list[DashboardSession]
    people: list[DashboardPerson] = Field(
        description="every user, by name; their streams are the sessions with the same user_id"
    )
    sources: list[DashboardSource]
    errors: list[DashboardError] = Field(description="newest first")
    errors_dropped: int = Field(description="older entries pushed out of the list since the server started")
    errors_capacity: int


class StreamStopResult(_M):
    stopped: int = Field(description="how many streams were stopped")


class TvCrashReport(_M):
    """What a TV app wrote down when it stopped by itself, sent on its next start.

    It says where the code failed: no token, no address with a query, nothing a person typed or watched
    (the app removes those before it writes the file, and the server redacts the text again).
    """

    kind: Literal["crash", "background", "page_restart", "exit"] = Field(
        description="crash: the app stopped; background: a background job failed and the app went on; "
        "page_restart: the app started its hidden web page again; exit: Android's own reason for the app's end"
    )
    app_version: str = Field(min_length=1, max_length=32)
    version_code: int = Field(ge=0, le=10_000_000)
    at: datetime = Field(description="when it happened, on the device's clock")
    thread: str | None = Field(default=None, max_length=100)
    exception: str = Field(
        min_length=1, max_length=200, description="the exception's class name, or Android's exit reason"
    )
    message: str | None = Field(default=None, max_length=1000)
    stack: str | None = Field(default=None, max_length=12_000)
    screen: str | None = Field(
        default=None, max_length=100, description="the kind of screen in front, e.g. native:Title"
    )
    device: str | None = Field(default=None, max_length=100, description="maker and model")
    android: int | None = Field(default=None, ge=1, le=1000, description="Android API level")


class OwnerMessageRequest(_M):
    """A short message for one user's screens, for the screen that plays one stream, or for everyone."""

    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=200)]
    user_id: str | None = Field(default=None, min_length=1, max_length=64)
    stream_id: str | None = Field(default=None, min_length=1, max_length=64, description="DashboardSession.id")

    @model_validator(mode="after")
    def _one_target(self) -> OwnerMessageRequest:
        if self.user_id is not None and self.stream_id is not None:
            raise ValueError("name a user or a stream, not both")
        return self


class OwnerMessageResult(_M):
    id: str
    expires_at: datetime
    screens: int = Field(description="target devices that have the app open now")


class InboxMessage(_M):
    id: str
    text: str
    from_name: str | None = None
    sent_at: datetime


class InboxStop(_M):
    content_ids: list[str] = Field(description="the id that was resolved and the ids the player asked for")
    at: datetime


class Inbox(_M):
    poll_s: int = Field(description="ask again after this many seconds")
    messages: list[InboxMessage] = Field(description="oldest first; each is given to a device once")
    stopped: list[InboxStop] = Field(description="streams of this device the owner stopped")


class TvAppRelease(_M):
    version_code: int
    version_name: str
    apk_url: str = Field(description="a path on this server")
    sha256: str = Field(description="64 lower-case hex digits")


class TmdbKey(_M):
    api_key: str = ""


class MdblistKey(_M):
    api_key: str = Field(default="", max_length=128)


class FanartKey(_M):
    api_key: str = Field(default="", max_length=128)


class HomeLayoutRow(_M):
    id: str
    hidden: bool = False
    sort: int | None = None


class HomeLayout(_M):
    rows: list[HomeLayoutRow]


class Health(_M):
    status: str
    version: str
    db: bool


class Ready(_M):
    status: str  # "ready" | "not_ready"
    version: str
    checks: dict[str, bool]


class SportsListing(_M):
    id: str
    sport: str
    programme_id: str
    title: str
    category: str | None = None
    start: datetime
    stop: datetime
    channel_id: str
    channel_name: str
    channel_number: int
    source_name: str


class SportCount(_M):
    name: str
    count: int


class SportsCoverage(_M):
    eligible_channels: int
    channels_with_current_schedule: int


class SportsPage(_M):
    as_of: datetime
    items: list[SportsListing]
    total: int
    limit: int
    offset: int
    sports: list[SportCount]
    coverage: SportsCoverage


class SportsRecording(_M):
    title_id: str
    title: str
    source_id: str
    source_name: str
    sport: str
    originally_available_at: str | None = None
    duration_ms: int | None = None
    audio_languages: list[str]
    audio_verified: bool
    language_hint: str | None = None
    kind: Literal["library_video"] = "library_video"
    live: Literal[False] = False


class SportsRecordingsPage(_M):
    items: list[SportsRecording]
    total: int
    limit: int
    offset: int
    truncated: bool


class SportsFeed(_M):
    programme_id: str
    programme_start: datetime | None = None
    channel_id: str
    channel_name: str
    channel_number: int | None = None
    quality: str | None = None
    source_id: str
    source_name: str
    language: str | None = None
    language_verified: bool = False


class MatchupTeam(_M):
    name: str
    short_name: str
    color: str | None = None
    alt_color: str | None = None
    rank: int | None = None
    record: str | None = None
    conference_record: str | None = None


class WinProbability(_M):
    away: float
    home: float
    live: bool


class MatchupScore(_M):
    away: int
    home: int


class SportsMatchup(_M):
    away: MatchupTeam
    home: MatchupTeam
    status_detail: str | None = None
    score: MatchupScore | None = None
    win_probability: WinProbability | None = None
    art_url: str | None = None


class SportsEvent(_M):
    id: str
    kind: Literal["event", "channel"] = "event"
    title: str
    sport: str
    league: str | None = None
    home: str | None = None
    away: str | None = None
    start: datetime
    stop: datetime
    status: Literal["current", "upcoming", "ended", "unscheduled"]
    replay: bool
    live_evidence: bool
    grouping_evidence: Literal["matching_title_and_time", "matching_teams_and_time", "same_source_programme"]
    feeds: list[SportsFeed]
    matchup: SportsMatchup | None = None


class SportsChannel(_M):
    channel_id: str
    channel_name: str
    channel_number: int
    logo: str | None = None
    group: str
    quality: str | None = None
    language: str | None = None
    source_id: str
    now: Programme | None = None


class SportsChannelsPage(_M):
    channels: list[SportsChannel]
    total: int
    limit: int
    offset: int
    truncated: bool


class SportsEventsCoverage(_M):
    eligible_channels: int
    channels_with_sports_schedule: int


class SportsEventsPage(_M):
    as_of: datetime
    date: str
    timezone: str
    events: list[SportsEvent]
    total: int
    limit: int
    offset: int
    sports: list[SportCount]
    coverage: SportsEventsCoverage
    truncated: bool


class ContentPolicyWrite(_M):
    restricted: bool = False
    allowed_movie_codes: list[str] = Field(default_factory=list, max_length=5)
    allowed_tv_codes: list[str] = Field(default_factory=list, max_length=6)
    allow_unknown: bool = False


class ProfileSwitch(_M):
    profile_id: str
    pin: str | None = None
    password: str | None = None


class RequestProgress(_M):
    phase: RequestPhaseL
    last_phase: RequestPhaseL | None = None
    percent: int | None = Field(default=None, ge=0, le=100)
    eta: datetime | None = None
    detail: str | None = None
    checked_at: datetime | None = None


class MediaRequest(_M):
    id: str
    profile_id: str
    profile_name: str = ""
    media_type: Literal["movie", "tv"]
    tmdb_id: int
    title_id: str
    title: str
    year: int | None = None
    poster: str | None = None
    seasons: list[int] | None = None
    state: RequestStateL
    progress: RequestProgress
    note: str | None = None
    decided_by_profile_id: str | None = None
    created_at: datetime
    updated_at: datetime


class MediaRequestList(_M):
    requests: list[MediaRequest]
    can_approve: bool = False


class MediaRequestCreate(_M):
    media_type: Literal["movie", "tv"]
    tmdb_id: int = Field(gt=0)
    seasons: list[int] | None = Field(default=None, max_length=100)


class RequestDecision(_M):
    note: str | None = Field(default=None, max_length=500)


class Notice(_M):
    id: str
    kind: str
    title: str
    body: str = ""
    ref_id: str | None = None
    created_at: datetime
    read_at: datetime | None = None


class NoticeList(_M):
    notices: list[Notice]


class RequestManagerSettings(_M):
    url: str | None = None
    api_key_set: bool = False


class RequestManagerWrite(_M):
    url: str | None = Field(default=None, max_length=512)
    api_key: str | None = Field(default=None, max_length=512, description="omit to keep the stored key")


# ---------------------------------------------------------------- people
UserStatusL = Literal["pending", "active", "suspended"]


def _pin(**kw: Any) -> Any:
    """A secret being chosen: its kind's own rules are the service's (``validate_secret``), these only bound it."""
    return Field(min_length=4, max_length=_SECRET_MAX, repr=False, **kw)


def _proof(**kw: Any) -> Any:
    """The person's own secret, being checked: digits, an arrow pattern's digits or a password alike."""
    return Field(min_length=1, max_length=_SECRET_MAX, repr=False, **kw)


class Limits(_M):
    max_streams: int | None = None
    rating_ceiling_movie: str | None = None
    rating_ceiling_tv: str | None = None
    allow_unrated: bool = True
    iptv: bool = True
    max_iptv_streams: int | None = None


class LimitsWrite(_M):
    """Only the fields present are set; null lifts that limit."""

    model_config = ConfigDict(extra="forbid")
    max_streams: int | None = None
    rating_ceiling_movie: str | None = None
    rating_ceiling_tv: str | None = None
    allow_unrated: bool | None = None
    iptv: bool | None = None
    max_iptv_streams: int | None = None


class RoleRef(_M):
    id: str
    name: str
    builtin: bool


class Role(RoleRef):
    editable: bool
    permissions: list[str]
    limits: Limits
    on_shared_devices: bool
    user_count: int = 0
    updated_at: datetime


class RoleCreate(_M):
    name: str = Field(min_length=1, max_length=64)
    permissions: list[str] = []
    limits: LimitsWrite = LimitsWrite()
    on_shared_devices: bool = True


class RolePatch(_M):
    name: str | None = Field(default=None, min_length=1, max_length=64)
    permissions: list[str] | None = None
    limits: LimitsWrite | None = None
    on_shared_devices: bool | None = None


class NowPlaying(_M):
    model_config = ConfigDict(extra="allow")
    id: str
    title: str | None = None


SignInMethodL = Literal["google", "plex", "password"]


class User(_M):
    id: str
    kind: Literal["google", "plex", "password", "managed"]
    display_name: str
    email: str | None = None
    picture: str | None = None
    avatar: str | None = None
    status: UserStatusL
    role_id: str | None = None
    role_name: str | None = None
    profile_id: str | None = None
    has_pin: bool = False
    pin_kind: PinKindL | None = Field(default=None, description=_KIND_OUT)
    pin_arrows: int | None = Field(default=None, description="the PIN's length when it is an arrow pattern")
    on_shared_devices: bool = False
    plex_account_linked: bool = False
    username: str | None = None
    plex_username: str | None = None
    sign_in_methods: list[SignInMethodL] = []
    created_at: datetime
    approved_at: datetime | None = None
    last_seen_at: datetime | None = None


class UserListItem(User):
    now_playing: list[NowPlaying] = []


class AuthSession(_M):
    sid: str
    user_id: str
    kind: Literal["browser", "tv", "api"]
    label: str | None = None
    user_agent: str | None = None
    ip: str | None = None
    shared_device: bool = False
    created_at: datetime
    last_seen_at: datetime
    current: bool = False


class AuthSessionPatch(_M):
    shared_device: bool | None = Field(default=None, description="needs users.manage")
    label: str | None = Field(default=None, max_length=128, description="empty clears it")


class SwitchableUser(_M):
    id: str
    display_name: str
    avatar: str | None = None
    picture: str | None = None
    role_name: str
    has_pin: bool
    pin_kind: PinKindL | None = Field(default=None, description=_KIND_OUT)
    pin_arrows: int | None = Field(
        default=None, description="the PIN's length when it is an arrow pattern: how many D-pad presses to wait for"
    )
    current: bool


class SwitchableUsers(_M):
    users: list[SwitchableUser]


class SwitchRequest(_M):
    user_id: str = Field(min_length=1, max_length=32)
    pin: str | None = _proof(default=None)


class SwitchedUser(User):
    """The user now on the device: every field of a picker entry, and of ``/auth/me``'s user."""

    current: bool = True


class Switched(AuthTokens):
    user: SwitchedUser


class HistoryEntry(_M):
    ref_id: str
    kind: str | None = None
    position_ms: int = 0
    duration_ms: int | None = None
    completed: bool = False
    updated_at: datetime


class UserDetail(UserListItem):
    grants: list[str]
    denials: list[str]
    limit_overrides: dict[str, Any]
    on_shared_devices_override: bool | None = None
    permissions: list[str]
    limits: Limits
    sessions: list[AuthSession]
    history: list[HistoryEntry]


class UserCreate(_M):
    name: str = Field(min_length=1, max_length=64)
    avatar: str | None = Field(default=None, max_length=512)
    role_id: str = "family"
    pin: str | None = _pin(default=None)
    kind: PinKindL | None = Field(default=None, description=_KIND)
    arrows: bool = Field(default=False, description=_ARROWS)


class UserPatch(_M):
    name: str | None = Field(default=None, min_length=1, max_length=64)
    avatar: str | None = Field(default=None, max_length=512)
    role_id: str | None = None
    grants: list[str] | None = None
    denials: list[str] | None = None
    limits: LimitsWrite | None = None
    on_shared_devices: bool | None = None
    plex_account_linked: StrictBool | None = Field(
        default=None, description="whose Plex account the server's token is; setting it on one user clears the rest"
    )


class UserApprove(_M):
    role_id: str


class UserPin(_M):
    pin: str | None = _pin(default=None)
    kind: PinKindL | None = Field(default=None, description=_KIND)
    arrows: bool = Field(default=False, description=_ARROWS)
    current_pin: str | None = Field(
        default=None, max_length=_SECRET_MAX, repr=False, description="to change one's own (a password, if that is it)"
    )
    current_password: str | None = Field(default=None, max_length=256, repr=False, description="in its place")


class Me(_M):
    status: UserStatusL
    user: User
    role: RoleRef | None = None
    permissions: list[str]
    limits: Limits
    shared_device: bool = False
    adult_unlocked: bool = False
    tokens: AuthTokens | None = Field(
        default=None, description="set once, when a user who was waiting for approval has been approved"
    )


class AdultUnlockRequest(_M):
    pin: str = _proof()


class AdultUnlock(_M):
    adult_unlocked_until: datetime


class InviteCreate(_M):
    role_id: str
    expires_in_hours: int = Field(default=72, ge=1, le=720)
    max_uses: int = Field(default=1, ge=1, le=50)
    name: str | None = Field(default=None, max_length=64, description="who it is for; such an invite is used once")


class Invite(_M):
    id: str
    role_id: str
    role_name: str | None = None
    created_by_user_id: str | None = None
    created_by_name: str | None = None
    created_at: datetime
    expires_at: datetime
    max_uses: int
    uses: int
    state: Literal["open", "used", "expired", "revoked"]
    display_name: str | None = None
    user_id: str | None = Field(default=None, description="set on a password setup link: the user it is for")


class InviteCreated(Invite):
    url: str = Field(description="/invite/<token>; the token is never shown again")


class AuditEntry(_M):
    id: int
    at: datetime
    action: str
    actor_user_id: str | None = None
    actor_name: str | None = None
    target_user_id: str | None = None
    target_name: str | None = None
    detail: dict[str, Any] = {}


class RoomCreate(_M):
    id: str = Field(min_length=1, max_length=512)
    variant_id: str | None = Field(default=None, max_length=512)
    audio_track: int | None = Field(default=None, ge=0, le=255)
    public: bool = True


class RoomUpdate(_M):
    public: bool


class RoomJoin(_M):
    expected_id: str | None = Field(default=None, max_length=256)
    client: Literal["android_tv", "web"] = "web"
    prefer_hls: bool = False
    recovery_generation: str | None = Field(default=None, max_length=64)
    allow_unverified_audio: bool = False
    member_token: str | None = Field(
        default=None, max_length=2048, description="a seat this caller already holds: it is kept, not added to"
    )


class RoomTitle(_M):
    id: str
    kind: MediaKindL
    title: str
    subtitle: str | None = None
    year: int | None = None
    poster: str | None = None
    backdrop: str | None = None


class RoomMember(_M):
    id: str
    name: str
    host: bool
    buffering: bool


class RoomState(_M):
    playing: bool
    position_ms: int | None = None
    as_of_ms: int


class Room(_M):
    code: str
    join_path: str
    id: str
    live: bool
    variant_id: str | None = None
    audio_track: int | None = None
    host_name: str
    is_host: bool
    controls_locked: bool
    waiting_for: str | None = None
    max_members: int
    members: list[RoomMember]
    state: RoomState
    server_ms: int
    title: RoomTitle
    public: bool = True
    is_member: bool = False


class RoomList(_M):
    rooms: list[Room]


class RoomJoined(_M):
    title_revision: int = 0
    member_token: str
    member_id: str
    expires_in_seconds: int
    ws_path: str
    descriptor: PlaybackDescriptor


class Recording(_M):
    id: str
    profile_id: str
    profile_name: str = ""
    rule_id: str | None = None
    channel_id: str
    channel_name: str = ""
    title: str
    subtitle: str | None = None
    season: int | None = None
    episode: int | None = None
    is_sport: bool = False
    teams: list[str] = Field(default_factory=list)
    starts_at: datetime
    ends_at: datetime
    pad_before_s: int = 0
    pad_after_s: int = 0
    state: RecordingStateL
    error: str | None = None
    size_bytes: int | None = None
    has_file: bool = False
    created_at: datetime
    updated_at: datetime

    priority: int = 0
    protected: bool = False
    guide_review: bool = False
    captured_from: datetime | None = None
    captured_until: datetime | None = None
    replacement_for: str | None = None
    recovered_at: datetime | None = None


class DvrAiring(_M):
    programme_id: str
    title: str
    channel_id: str
    channel_name: str
    start: datetime
    stop: datetime


class RecordingPlan(_M):
    source_name: str | None
    overlapping_titles: list[str]
    conflict_count: int
    connection_limit: int | None
    alternates: list[DvrAiring]
    evictions: list[str]
    free_bytes: int | None
    reserve_bytes: int
    estimated_bytes: int | None


class RecordingChange(_M):
    priority: int | None = Field(default=None, ge=-1, le=1)
    protected: bool | None = None
    keep_original_time: bool = False
    airing: DvrAiring | None = None


class RecordingList(_M):
    enabled: bool
    can_schedule: bool = False
    recordings: list[Recording]


class RecordingIssue(_M):
    category: Literal["wrong_programme", "missing_start", "missing_end", "picture", "audio"]
    position_ms: int = Field(ge=0, le=604800000)


class RecordingCreate(_M):
    confirmed_conflicts: int | None = Field(default=None, ge=0)
    priority: int = Field(default=0, ge=-1, le=1)
    programme_id: str = Field(max_length=64)
    channel_id: str | None = Field(default=None, max_length=256)
    start: AwareDatetime | None = None


class RecordingRule(_M):
    id: str
    profile_id: str
    profile_name: str = ""
    kind: Literal["series", "team", "keyword"]
    match: str
    channel_id: str | None = None
    channel_name: str | None = None
    new_only: bool = False
    keep: int | None = None
    pad_before_s: int | None = Field(default=None, ge=0, le=21600)
    pad_after_s: int | None = Field(default=None, ge=0, le=21600)
    enabled: bool = True
    created_at: datetime


class RecordingRuleList(_M):
    enabled: bool
    can_schedule: bool = False
    rules: list[RecordingRule]


class RecordingRuleCreate(_M):
    kind: Literal["series", "team", "keyword"]
    match: str = Field(max_length=256)
    channel_id: str | None = Field(default=None, max_length=256)
    new_only: bool = False
    keep: int | None = None
    pad_before_s: int | None = Field(default=None, ge=0, le=21600)
    pad_after_s: int | None = Field(default=None, ge=0, le=21600)


class RecordingRulePatch(_M):
    match: str | None = Field(default=None, max_length=256)
    channel_id: str | None = Field(default=None, max_length=256)
    new_only: bool | None = None
    keep: int | None = None
    pad_before_s: int | None = Field(default=None, ge=0, le=21600)
    pad_after_s: int | None = Field(default=None, ge=0, le=21600)
    enabled: bool | None = None


class LoopStall(_M):
    at: float
    quiet_ms: int
    where: str


class LoopLag(_M):
    running: bool
    recent_max_ms: float
    recent_p99_ms: float
    max_ms: float
    stalls: int
    last_stall: LoopStall | None = None


class Backup(_M):
    name: str
    created_at: str
    reason: str
    app_version: str
    schema_revision: str | None = None
    size_bytes: int
    sha256: str
    includes_secret_key: bool


class Backups(_M):
    enabled: bool
    folder: str
    last: dict[str, Any] | None = None
    backups: list[Backup]
