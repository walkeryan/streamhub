"""Composition root: builds infra, adapters and services and wires them together.

This is the only place (besides ``app.adapters.register_builtin_adapters``) that
names concrete adapter classes.
"""

from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from typing import Any

import httpx

from app.adapters import register_builtin_adapters
from app.adapters.deeplink.registry import DeeplinkRegistry
from app.adapters.fanart.client import FanartClient
from app.adapters.language.inferrer import LanguageChain
from app.adapters.mdblist.client import MdblistClient
from app.adapters.plex.provider import PlexLinkFlow
from app.adapters.seerr import SeerrConnection
from app.adapters.tmdb.client import TmdbClient
from app.adapters.wikipedia.client import WikipediaClient
from app.adapters.xmltv.parser import XmltvEpgProvider
from app.domain.ports import AdapterContext, Cache
from app.infra.cache import SqlCache
from app.infra.crypto import Crypto
from app.infra.db import Database, alembic_head
from app.infra.http import Outbound
from app.infra.image_cache import ImageCache
from app.infra.loop_lag import LoopLagMonitor
from app.infra.settings import APP_VERSION, AppSettings
from app.proxy.capture import Capture
from app.proxy.dvr import DvrManager
from app.proxy.stream_proxy import StreamProxy
from app.services.auth import AuthService
from app.services.availability import AvailabilityService
from app.services.backups import BackupService, sqlite_path
from app.services.catalog import CatalogService
from app.services.channels import ChannelService
from app.services.chapter_frames import ChapterFrames
from app.services.classification import ClassificationStore
from app.services.classifier import ClassificationJob
from app.services.content_policy import ContentPolicy
from app.services.continue_watching import ContinueWatching
from app.services.dashboard import AdminDashboard
from app.services.disclaimer import DisclaimerService
from app.services.first_run import FirstRun
from app.services.google_auth import GoogleAuthService
from app.services.helmets import Helmets
from app.services.home import HomeService
from app.services.home_https import HomeHttps
from app.services.inbox import DeviceInbox
from app.services.intro_detection import Fingerprinter
from app.services.invites import InvitesService
from app.services.matchup_art import MatchupArt
from app.services.media_analysis import MediaAnalysis
from app.services.media_probe import MediaProbe
from app.services.notices import NoticeService
from app.services.owner_pin import OwnerPinService
from app.services.owner_reauth import OwnerReauthService
from app.services.passwords import PasswordAuth
from app.services.playback import ActiveStreams, PlaybackResolver, StreamTokens
from app.services.plex_auth import PlexAuthService
from app.services.public_address import PublicAddress, with_public
from app.services.ratings import RatingsService
from app.services.recaps import RecapService
from app.services.recorder import RecorderService
from app.services.registry import SourceRegistry
from app.services.release_dates import ReleaseDates
from app.services.remote_check import RemoteAccessCheck
from app.services.requests import RequestService
from app.services.room_hub import RoomHub, RoomTokens
from app.services.room_playback import RoomPlayback
from app.services.rooms import RoomRegistry
from app.services.scrub_previews import PreviewMaker
from app.services.services_registry import ServiceRegistryService
from app.services.sessions import SessionsService
from app.services.settings_service import SettingsService
from app.services.sources import SourceService
from app.services.sports_facts import SportsFacts
from app.services.streams import GrantGuard, StreamRegistry
from app.services.sync import SyncScheduler, SyncService
from app.services.themes import ThemeService
from app.services.throttle import RateLimiter
from app.services.thumbnails import ThumbnailService
from app.services.title_logos import TitleLogos
from app.services.user_state import (
    ClientPrefsService,
    FavoritesService,
    HomeLayoutService,
    ProgressService,
    WatchlistService,
)
from app.services.users import UsersService

log = logging.getLogger(__name__)

WIZARD_HINT = (
    "Easiest: open StreamHub in a browser on your home network, where the setup wizard lets you choose "
    "the owner's name and password. "
)


@dataclass
class Container:
    settings: AppSettings
    db: Database
    crypto: Crypto
    cache: Cache
    adapter_ctx: AdapterContext
    registry: SourceRegistry
    app_settings: SettingsService
    disclaimer: DisclaimerService
    auth: AuthService
    users: UsersService
    sessions: SessionsService
    invites: InvitesService
    google_auth: GoogleAuthService
    plex_auth: PlexAuthService
    passwords: PasswordAuth
    first_run: FirstRun
    limiter: RateLimiter
    language: LanguageChain
    tmdb: TmdbClient
    ratings: RatingsService
    recaps: RecapService
    sources: SourceService
    availability: AvailabilityService
    owner_reauth: OwnerReauthService
    owner_pin: OwnerPinService
    content_policy: ContentPolicy
    classifier: ClassificationJob
    catalog: CatalogService
    logos: TitleLogos
    channels: ChannelService
    favorites: FavoritesService
    watchlist: WatchlistService
    progress: ProgressService
    layout: HomeLayoutService
    client_prefs: ClientPrefsService
    themes: ThemeService
    service_registry: ServiceRegistryService
    deeplinks: DeeplinkRegistry
    plex_link: PlexLinkFlow
    sync: SyncService
    scheduler: SyncScheduler
    home: HomeService
    active: ActiveStreams
    tokens: StreamTokens
    streams: StreamRegistry
    guard: GrantGuard
    playback: PlaybackResolver
    proxy: StreamProxy
    image_cache: ImageCache
    thumbnails: ThumbnailService
    chapter_frames: ChapterFrames
    analysis: MediaAnalysis
    requests: RequestService
    notices: NoticeService
    rooms: RoomHub
    room_playback: RoomPlayback
    recorder: RecorderService
    matchup_art: MatchupArt
    sports_facts: SportsFacts
    public_address: PublicAddress
    remote_check: RemoteAccessCheck
    dashboard: AdminDashboard
    inbox: DeviceInbox
    home_https: HomeHttps
    http_factory: Any
    loop_lag: LoopLagMonitor
    backups: BackupService
    capture: Capture | None = None
    outbound: Outbound | None = None


def build_container(settings: AppSettings, http_factory: Any = None, cache: Cache | None = None) -> Container:
    outbound = None
    if http_factory is None:
        outbound = Outbound()
        http_factory = outbound.client
    settings.config_dir.mkdir(parents=True, exist_ok=True)
    db = Database(settings.db_url)
    crypto = Crypto(settings.resolved_secret_key)
    cache = cache or SqlCache(db)
    client_id = "streamhub-" + crypto.sign_json({"cid": 1}).split(".")[1][:16]
    ctx = AdapterContext(
        http_factory=http_factory,
        cache=cache,
        data_dir=settings.config_dir,
        client_id=client_id,
        product=settings.plex_product,
    )
    registry = SourceRegistry(ctx)
    register_builtin_adapters(registry)
    app_settings = SettingsService(db, crypto, settings.tmdb_api_key, settings.mdblist_api_key, settings.fanart_api_key)
    disclaimer = DisclaimerService(db)
    auth = AuthService(db, crypto, settings.access_token_ttl_s, settings.refresh_token_ttl_s)
    # One users service, the one the auth service validates against, now able to notify.
    auth.users = UsersService(db, sessions=auth.sessions, setting=app_settings.get, http_factory=http_factory)
    content_policy = ContentPolicy(db, settings)
    auth.content_policy = content_policy
    first_run = FirstRun(db, available=lambda: not settings.google_auth_required and not content_policy.enabled)
    auth.first_run = first_run
    owner_pin = OwnerPinService(auth, db, crypto)
    auth.owner_pin = owner_pin
    content_policy.owner_pin = owner_pin
    language = LanguageChain(ctx, settings.iptv_org_channels_url)
    tmdb = TmdbClient(ctx, app_settings.tmdb_key, ClassificationStore(db).record, ReleaseDates(db).record)
    # Critic and audience scores for the title page alone (see services/ratings.py).
    ratings = RatingsService(db, MdblistClient(ctx, app_settings.mdblist_key))
    # The full plot behind a film's or an episode's "Show full plot" (see services/recaps.py).
    recaps = RecapService(db, tmdb, WikipediaClient(ctx))
    sources = SourceService(db, crypto, registry, disclaimer, language)
    availability = AvailabilityService(db, tmdb)
    catalog = CatalogService(db, crypto, sources, availability, tmdb)
    # Clear logos for titles TMDB has none for, while a fanart.tv key is set.
    catalog.fanart = FanartClient(ctx, app_settings.fanart_key)
    # The logo a title page chose, kept for its tiles; missing ones are looked up in the background.
    logos = TitleLogos(db, catalog)
    catalog.logos = logos
    catalog.content_policy = content_policy
    channels = ChannelService(db, sources)
    channels.image_fn = catalog.image_fn
    favorites = FavoritesService(db)
    watchlist = WatchlistService(db)
    progress = ProgressService(db, sources)
    layout = HomeLayoutService(db)
    client_prefs = ClientPrefsService(db)
    themes = ThemeService(db)
    service_registry = ServiceRegistryService(db)
    deeplinks = DeeplinkRegistry(ctx, service_registry.get)
    plex_link = PlexLinkFlow(ctx)
    sync = SyncService(db, sources, XmltvEpgProvider(ctx), app_settings)

    def request_manager() -> SeerrConnection | None:
        configured = app_settings.request_manager()
        return SeerrConnection(http_factory, *configured) if configured else None

    requests = RequestService(db, availability, sources, tmdb, request_manager)
    requests.content_policy = content_policy
    sync.after_catalog_sync = requests.reconcile
    # Schedules only until the proxy exists: the capture backend is assigned below.
    recorder = RecorderService(
        db, channels, recordings_dir=settings.recordings_dir, min_free_gb=settings.recordings_min_free_gb
    )
    recorder.content_policy = content_policy
    sync.after_epg_refresh = recorder.refreshed
    classifier = ClassificationJob(db, tmdb, app_settings)
    backups = BackupService(
        db_path=sqlite_path(settings.db_url) if settings.backup_enabled else None,
        config_dir=settings.config_dir,
        backup_dir=settings.backup_path,
        keep=settings.backup_keep,
        keep_pre_migrate=settings.backup_keep_pre_migrate,
        app_version=APP_VERSION,
        notify=_webhook_alert(settings, http_factory),
    )
    scheduler = SyncScheduler(
        sync,
        requests.reconcile,
        recorder.run_tick,
        classifier.run_batch,
        poll_requests=requests.poll_due,
        backup=backups.scheduled if backups.enabled else None,
        backup_hour_utc=settings.backup_hour_utc,
    )
    active = ActiveStreams()
    tokens = StreamTokens(crypto, settings.stream_token_ttl_s)
    playback = PlaybackResolver(
        sources=sources,
        catalog=catalog,
        channels=channels,
        availability=availability,
        progress=progress,
        settings=app_settings,
        deeplinks=deeplinks,
        meta=tmdb,
        tokens=tokens,
        active=active,
        buffer_live_channels=settings.dvr_enabled,
    )

    async def series_copies(show: Any) -> list[Any]:
        return await catalog.rows_for_tmdb("tv", show.tmdb_id) if show.tmdb_id else [show]

    watching = ContinueWatching(
        db,
        stored_children=lambda row: catalog.children_rows(row, fetch=False),
        copies=series_copies,
        refresh=catalog.children_rows,
    )
    home = HomeService(
        catalog, channels, progress, layout, sources, availability, tmdb, playback, watchlist, watching=watching
    )
    playback.content_policy = content_policy
    playback.auth = auth
    streams = StreamRegistry(db, stopped_keep_s=float(settings.stream_token_ttl_s))
    playback.streams = streams
    auth.sessions.streams = streams

    def proxy_client(**kw: Any) -> httpx.AsyncClient:
        client: httpx.AsyncClient = http_factory(**kw)
        return client

    proxy = StreamProxy(
        proxy_client,
        settings.transcode_path,
        ffmpeg=settings.ffmpeg_path,
        vaapi_device=settings.vaapi_device,
        on_start=active.inc,
        on_stop=active.dec,
        dvr=DvrManager(
            settings.dvr_dir, enabled=settings.dvr_enabled, reserve_root=settings.dvr_reserve_dir, watched_session=True
        ),
    )
    playback.probe = MediaProbe(settings.ffprobe_path)
    recorder.probe = playback.probe
    playback.probe_slot = proxy.probe_slot
    playback.pin = proxy.pin
    playback.recorder = recorder
    thumbnails = ThumbnailService(crypto, sources, http_factory)
    playback.thumbnails = thumbnails
    image_cache = ImageCache(settings.image_cache_dir, settings.image_cache_max_mb * 1024 * 1024)
    chapter_frames = ChapterFrames(crypto, settings.ffmpeg_path, image_cache)
    if playback.probe.available:
        chapter_frames.open_file = playback.open_for_frames
    playback.chapter_frames = chapter_frames
    # A year: making a preview again costs a read of the whole file; the size cap does the evicting.
    previews = ImageCache(settings.preview_cache_dir, settings.preview_cache_max_mb * 1024 * 1024, 365 * 24 * 3600)
    thumbnails.local = previews
    analysis = MediaAnalysis(
        db,
        app_settings,
        catalog,
        previews=PreviewMaker(settings.ffmpeg_path, settings.cache_dir / "preview-work"),
        fingerprinter=Fingerprinter(settings.ffmpeg_path, settings.fpcalc_path),
        store=previews,
        thumbnails=thumbnails,
        available=playback.probe.available,
        previews_allowed=settings.preview_cache_max_mb > 0,
    )
    if playback.probe.available:
        analysis.open_file = playback.open_for_analysis
        analysis.source_extras = playback.source_extras
    playback.background_slot = proxy.background_slot
    playback.analysis = analysis
    capture: Capture | None = None
    if settings.recordings_dir:
        # Recording is configured: captures run through the proxy's shared upstreams and admission.
        capture = Capture(
            proxy,
            sources,
            db,
            recordings_dir=settings.recordings_dir,
            ffmpeg=settings.ffmpeg_path,
            min_free_gb=settings.recordings_min_free_gb,
        )
        recorder.capture = capture
        streams.external.append(capture.user_streams)
    google_auth = GoogleAuthService(settings, auth, lambda: app_settings.get("signup_mode"))

    async def plex_owner_tokens() -> list[str]:
        """The Plex account tokens behind the linked Plex servers: the owner's, by construction."""
        rows = [r for r in await sources.list() if r.type == "plex" and r.enabled]
        return [str(sources.decrypt_config(r).get("account_token") or "") for r in rows]

    plex_auth = PlexAuthService(
        ctx,
        auth,
        app_settings.get,
        plex_owner_tokens,
        # The legacy owner-PIN regime signs in with Google and the PIN, nothing else.
        available=lambda: not content_policy.enabled,
    )
    rooms = RoomHub(RoomRegistry(), RoomTokens(crypto))
    matchup_art = MatchupArt(
        settings.matchup_art_dir,
        api_key=settings.xai_api_key,
        model=settings.matchup_art_model,
        daily_limit=settings.matchup_art_daily_limit,
        client_factory=http_factory,
        sign=crypto.sign_json,
        policy=content_policy,
        helmets=Helmets(settings.helmet_overrides_path),
    )
    sports_facts = SportsFacts(http_factory, enabled=settings.sports_facts_enabled, art=matchup_art)
    public_address = PublicAddress(http_factory, enabled=lambda: bool(app_settings.get("home_public_address")))
    inbox = DeviceInbox()
    # A title started again on a device: a stop notice still waiting there is for the stream before it.
    streams.on_start.append(inbox.forget_stops)
    dashboard = AdminDashboard(
        db,
        streams,
        sources,
        sync,
        active,
        home_networks=lambda: with_public(
            str(app_settings.get("home_networks") or ""),
            public_address if app_settings.get("home_public_address") else None,
        ),
        proxy=proxy,
        inbox=inbox,
    )
    return Container(
        settings=settings,
        db=db,
        crypto=crypto,
        cache=cache,
        adapter_ctx=ctx,
        registry=registry,
        app_settings=app_settings,
        disclaimer=disclaimer,
        auth=auth,
        users=auth.users,
        sessions=auth.sessions,
        invites=InvitesService(db),
        google_auth=google_auth,
        plex_auth=plex_auth,
        limiter=RateLimiter(),
        passwords=PasswordAuth(
            db, auth, app_settings.get, available=lambda: not content_policy.enabled, throttle=auth.throttle
        ),
        first_run=first_run,
        language=language,
        tmdb=tmdb,
        ratings=ratings,
        recaps=recaps,
        sources=sources,
        availability=availability,
        catalog=catalog,
        logos=logos,
        content_policy=content_policy,
        classifier=classifier,
        owner_reauth=OwnerReauthService(auth, google_auth),
        owner_pin=owner_pin,
        channels=channels,
        favorites=favorites,
        watchlist=watchlist,
        progress=progress,
        layout=layout,
        client_prefs=client_prefs,
        themes=themes,
        service_registry=service_registry,
        deeplinks=deeplinks,
        plex_link=plex_link,
        sync=sync,
        scheduler=scheduler,
        home=home,
        active=active,
        tokens=tokens,
        streams=streams,
        guard=GrantGuard(auth, content_policy, streams),
        playback=playback,
        proxy=proxy,
        image_cache=image_cache,
        thumbnails=thumbnails,
        chapter_frames=chapter_frames,
        analysis=analysis,
        requests=requests,
        notices=NoticeService(db),
        rooms=rooms,
        room_playback=RoomPlayback(
            playback, proxy, db=db, sources=sources, content_policy=content_policy, settings=app_settings, hub=rooms
        ),
        recorder=recorder,
        matchup_art=matchup_art,
        sports_facts=sports_facts,
        public_address=public_address,
        remote_check=RemoteAccessCheck(
            http_factory, trusted_proxies=settings.forwarded_allow_ips, setting=app_settings.get
        ),
        dashboard=dashboard,
        inbox=inbox,
        home_https=HomeHttps(settings, crypto.hub_id),
        http_factory=http_factory,
        loop_lag=LoopLagMonitor(stall_s=settings.loop_stall_warn_s),
        backups=backups,
        capture=capture,
        outbound=outbound,
    )


async def adopt_playback_epochs(c: Container) -> None:
    """Use the stored stream-token generation and recovery epoch.

    Kept in the database so a restart or an update doesn't end everyone's playback; only "Stop
    all streams" renews them (and stores the new ones itself).
    """
    generation, epoch = await c.app_settings.playback_epochs()
    c.tokens.use_generation(generation)
    c.proxy.recovery_epoch = epoch


def _webhook_alert(settings: AppSettings, http_factory: Any) -> Any:
    url = settings.alert_webhook_url
    if not url:
        return None

    async def send(text: str) -> None:
        async with http_factory(timeout=10.0) as client:
            (await client.post(url, json={"text": text})).raise_for_status()

    return send


async def startup(c: Container, *, start_background: bool = True) -> None:
    # Migrations only go forward, so an existing database is copied first; a failed copy stops here.
    if c.backups.enabled:
        await c.backups.snapshot_before_migrate(await asyncio.to_thread(alembic_head))
    await c.db.migrate()
    await c.app_settings.load()
    await adopt_playback_epochs(c)
    await c.service_registry.seed()
    generated = await c.auth.ensure_admin(c.settings.admin_password)
    if generated and not c.settings.google_auth_required:
        # The wizard is the easy way in; the password stays for a server set up without a browser at home.
        easier = WIZARD_HINT if await c.first_run.open() else ""
        # Logged exactly once, at first boot. Deliberately bypasses the redaction registry.
        logging.getLogger("streamhub.bootstrap").warning(
            "Admin profile created. %sGenerated admin password, for headless setups (shown once): %s", easier, generated
        )
    if "*" in [part.strip() for part in c.settings.forwarded_allow_ips.split(",")]:
        log.warning(
            "FORWARDED_ALLOW_IPS is '*': forwarding headers are believed from anyone, so the client "
            "address is a guess. Name the reverse proxy's address or subnet instead."
        )
    await c.sync.reset_stuck()
    if start_background:
        c.loop_lag.start()
        c.proxy.start()
        c.rooms.start()
        c.matchup_art.start()
        c.public_address.start()
        if c.settings.enable_scheduler:
            c.analysis.start()
            c.logos.start()
        if c.settings.enable_scheduler:
            c.scheduler.start()


async def shutdown(c: Container) -> None:
    c.scheduler.shutdown()
    await c.loop_lag.shutdown()
    await c.analysis.shutdown()
    await c.logos.shutdown()
    await c.rooms.shutdown()
    await c.sports_facts.shutdown()
    await c.matchup_art.shutdown()
    await c.public_address.shutdown()
    await c.ratings.shutdown()
    await c.recaps.shutdown()
    await c.room_playback.shutdown()
    await c.recorder.shutdown()
    if c.capture is not None:
        await c.capture.shutdown()
    await c.sync.wait_idle()
    await c.proxy.shutdown()
    if c.outbound is not None:
        await c.outbound.aclose()
    await c.db.dispose()
