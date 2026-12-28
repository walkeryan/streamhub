"""User-editable runtime settings stored in the ``setting`` table."""

from __future__ import annotations

import secrets
from typing import Any
from urllib.parse import urlsplit

from sqlalchemy import select

from app.infra.crypto import Crypto
from app.infra.db import Database
from app.infra.logging import secret_registry
from app.infra.models import Setting
from app.services.network import DEFAULT_HOME_NETWORKS, clean_networks
from app.services.remote_check import clean_public_url

DEFAULTS: dict[str, Any] = {
    "region": "US",
    "sleep_timer_min": None,
    "epg_refresh_hours": 12,
    "transcode_hw": "none",
    "proxy_mode": "auto",
    # Who may sign in with Google unasked: anyone (then waits for approval) or invitees only.
    "signup_mode": "approval",
    "notify_webhook": None,
    # Which further ways of signing in the sign-in screen offers. Google is configured in the environment.
    "plex_sign_in": True,
    "password_sign_in": True,
    # Let someone the owner's Plex server is already shared with in at once, as a Friend.
    "plex_friends_auto_approve": False,
    # Where a user without remote.access may use the server from.
    "home_networks": DEFAULT_HOME_NETWORKS,
    # Count the household's own internet address as home too (see app/services/public_address.py).
    "home_public_address": False,
    # The video bit rate (kbit/s) playback is held to at home and away from it (``deps.bitrate_cap``);
    # None is no cap. Tailscale's range is away for these unless ``tailscale_is_home`` is on.
    "home_max_bitrate_kbps": None,
    "away_max_bitrate_kbps": None,
    "tailscale_is_home": False,
    # The shelves Home shows, in order ("Name", "movies:Name", "shows:Name"); empty: Home chooses.
    "home_shelves": [],
    # Background media analysis (``services/media_analysis``) for files the hub can open itself:
    # scrub previews made with ffmpeg, and intro/credits found by comparing a season's episodes.
    "scrub_previews": True,
    "intro_detection": True,
    # Addresses a player may fetch video from without the reverse proxy or tunnel in between, in the
    # order to try them (see ``clean_direct_addresses``). Empty: video goes the way everything else does.
    "direct_addresses": [],
    # The address the household reaches the hub at from outside, through its reverse proxy or tunnel;
    # what the remote-access check asks itself through (see ``app/services/remote_check.py``).
    "public_url": None,
}
ALLOWED = {
    "transcode_hw": {"none", "vaapi", "nvenc", "qsv"},
    "proxy_mode": {"auto", "always", "never"},
    "signup_mode": {"approval", "invite_only"},
}
SWITCHES = (
    "plex_sign_in",
    "password_sign_in",
    "plex_friends_auto_approve",
    "home_public_address",
    "tailscale_is_home",
    "scrub_previews",
    "intro_detection",
)
# The bit rate caps a server may set, in kbit/s: from the lowest quality it converts to (480p) up.
BITRATE_CAPS = ("home_max_bitrate_kbps", "away_max_bitrate_kbps")
MIN_BITRATE_CAP_KBPS = 1400
MAX_BITRATE_CAP_KBPS = 80000
MAX_HOME_SHELVES = 24
TMDB_KEY = "tmdb_api_key_enc"
MDBLIST_KEY = "mdblist_api_key_enc"
FANART_KEY = "fanart_api_key_enc"
REQUEST_MANAGER_URL = "request_manager_url"
REQUEST_MANAGER_KEY = "request_manager_api_key_enc"
# Never shown in settings: see playback_epochs.
STREAM_TOKEN_GENERATION = "stream_token_generation"
PLAYBACK_EPOCH = "playback_epoch"


def clean_bitrate_cap(value: object) -> int | None:
    """A bit rate cap in kbit/s, or None for no cap. Raises ``ValueError`` outside the range a server can hold to."""
    if value is None:
        return None
    if not isinstance(value, int) or isinstance(value, bool):
        raise ValueError("invalid bit rate cap")
    if not MIN_BITRATE_CAP_KBPS <= value <= MAX_BITRATE_CAP_KBPS:
        raise ValueError("invalid bit rate cap")
    return value


def clean_request_manager_url(url: str | None) -> str | None:
    """Base URL of the request manager, without credentials or the API path."""
    url = (url or "").strip().rstrip("/")
    if not url:
        return None
    if url.lower().endswith("/api/v1"):
        url = url[:-7].rstrip("/")
    try:
        parts = urlsplit(url)
        valid = parts.scheme in ("http", "https") and bool(parts.hostname) and parts.port != 0
    except ValueError:
        valid = False
    if not valid or parts.username or parts.password or parts.query or parts.fragment or len(url) > 512:
        raise ValueError("invalid request manager url")
    return url


MAX_DIRECT_ADDRESSES = 4


def clean_direct_addresses(value: Any) -> list[str]:
    """The ``direct_addresses`` setting in canonical form: a few http(s) origins, or ``ValueError``."""
    if value is None:
        return []
    if not isinstance(value, list) or len(value) > MAX_DIRECT_ADDRESSES:
        raise ValueError("invalid direct_addresses")
    cleaned: list[str] = []
    for item in value:
        url = str(item).strip().rstrip("/")
        try:
            parts = urlsplit(url)
            valid = parts.scheme in ("http", "https") and bool(parts.hostname) and parts.port != 0
        except ValueError:
            valid = False
        extras = parts.username or parts.password or parts.path or parts.query or parts.fragment
        if not valid or extras or len(url) > 255:
            raise ValueError("invalid direct_addresses")
        origin = f"{parts.scheme}://{parts.netloc.lower()}"
        if origin not in cleaned:
            cleaned.append(origin)
    return cleaned


def clean_webhook_url(url: Any) -> str | None:
    """An http(s) address to notify, or None to clear it."""
    url = str(url or "").strip()
    if not url:
        return None
    try:
        parts = urlsplit(url)
        valid = parts.scheme in ("http", "https") and bool(parts.hostname) and parts.port != 0
    except ValueError:
        valid = False
    if not valid or parts.fragment or len(url) > 1024:
        raise ValueError("invalid notify_webhook")
    return url


def clean_shelves(value: Any) -> list[str]:
    """A ``home_shelves`` list as it is stored: trimmed, in order, without blanks or repeats."""
    if value is None:
        return []
    if not isinstance(value, list) or not all(isinstance(name, str) for name in value):
        raise ValueError("invalid home_shelves")
    names = list(dict.fromkeys(name.strip() for name in value if name.strip()))
    if len(names) > MAX_HOME_SHELVES or any(len(name) > 200 for name in names):
        raise ValueError("invalid home_shelves")
    return names


def _origin(url: str | None) -> tuple[str, str, int | None] | None:
    if not url:
        return None
    parts = urlsplit(url)
    return parts.scheme, (parts.hostname or "").lower(), parts.port


class SettingsService:
    def __init__(
        self,
        db: Database,
        crypto: Crypto,
        env_tmdb_key: str | None = None,
        env_mdblist_key: str | None = None,
        env_fanart_key: str | None = None,
    ) -> None:
        self._db = db
        self._crypto = crypto
        self._env_tmdb = env_tmdb_key
        self._env_mdblist = env_mdblist_key
        self._cache: dict[str, Any] = {}
        self._tmdb_key: str | None = env_tmdb_key
        self._mdblist_key: str | None = env_mdblist_key
        self._env_fanart = env_fanart_key
        self._fanart_key: str | None = env_fanart_key
        self._request_manager_key: str | None = None
        secret_registry.add(env_tmdb_key)
        secret_registry.add(env_mdblist_key)
        secret_registry.add(env_fanart_key)

    async def load(self) -> None:
        async with self._db.session() as s:
            rows = (await s.execute(select(Setting))).scalars().all()
        self._cache = {r.key: r.value for r in rows}
        secret_registry.add(self._cache.get("notify_webhook"))
        enc = self._cache.get(TMDB_KEY)
        if isinstance(enc, str):
            val = self._crypto.try_decrypt_json(enc)
            if isinstance(val, str) and val:
                self._tmdb_key = val
                secret_registry.add(val)
        enc = self._cache.get(MDBLIST_KEY)
        if isinstance(enc, str):
            val = self._crypto.try_decrypt_json(enc)
            if isinstance(val, str) and val:
                self._mdblist_key = val
                secret_registry.add(val)
        enc = self._cache.get(FANART_KEY)
        if isinstance(enc, str):
            val = self._crypto.try_decrypt_json(enc)
            if isinstance(val, str) and val:
                self._fanart_key = val
                secret_registry.add(val)
        enc = self._cache.get(REQUEST_MANAGER_KEY)
        val = self._crypto.try_decrypt_json(enc) if isinstance(enc, str) else None
        self._request_manager_key = val if isinstance(val, str) and val else None
        secret_registry.add(self._request_manager_key)

    def get(self, key: str) -> Any:
        return self._cache.get(key, DEFAULTS.get(key))

    def tmdb_key(self) -> str | None:
        return self._tmdb_key

    def mdblist_key(self) -> str | None:
        return self._mdblist_key

    def fanart_key(self) -> str | None:
        return self._fanart_key

    def public(self) -> dict[str, Any]:
        return {
            "tmdb_api_key_set": bool(self._tmdb_key),
            "mdblist_api_key_set": bool(self._mdblist_key),
            "fanart_api_key_set": bool(self._fanart_key),
            "request_manager_configured": self.request_manager() is not None,
            "region": self.get("region"),
            "sleep_timer_min": self.get("sleep_timer_min"),
            "epg_refresh_hours": int(self.get("epg_refresh_hours") or 12),
            "transcode_hw": self.get("transcode_hw"),
            "proxy_mode": self.get("proxy_mode"),
            "signup_mode": self.get("signup_mode"),
            **{key: bool(self.get(key)) for key in SWITCHES},
            # The address may embed a secret path; only whether one is set is public.
            "notify_webhook_set": bool(self.get("notify_webhook")),
            "home_networks": self.get("home_networks") or DEFAULT_HOME_NETWORKS,
            **{key: self.get(key) for key in BITRATE_CAPS},
            "home_shelves": list(self.get("home_shelves") or []),
            "direct_addresses": list(self.get("direct_addresses") or []),
            "public_url": self.get("public_url") or None,
        }

    async def _put(self, key: str, value: Any) -> None:
        async with self._db.session() as s:
            row = await s.get(Setting, key)
            if row is None:
                s.add(Setting(key=key, value=value))
            else:
                row.value = value
            await s.commit()
        self._cache[key] = value

    async def update(self, patch: dict[str, Any]) -> dict[str, Any]:
        for k, v in patch.items():
            if k not in DEFAULTS:
                continue
            if k in ALLOWED and v not in ALLOWED[k]:
                raise ValueError(f"invalid {k}")
            if k == "region" and v is not None:
                v = str(v).upper()[:2]
            if k == "epg_refresh_hours" and v is not None:
                v = max(1, min(int(v), 168))
            if k == "signup_mode" and v is None:
                continue
            if k in SWITCHES:
                if v is None:
                    continue
                if not isinstance(v, bool):
                    raise ValueError(f"invalid {k}")
            if k == "notify_webhook":
                v = clean_webhook_url(v)
                secret_registry.add(v)
            if k == "home_networks":
                # Null goes back to the defaults; anything else must be a list of networks.
                v = DEFAULT_HOME_NETWORKS if v is None else clean_networks(v)
            if k in BITRATE_CAPS:
                v = clean_bitrate_cap(v)
            if k == "home_shelves":
                v = clean_shelves(v)
            if k == "direct_addresses":
                v = clean_direct_addresses(v)
            if k == "public_url":
                v = clean_public_url(v)
            await self._put(k, v)
        return self.public()

    async def set_tmdb_key(self, key: str | None) -> None:
        key = (key or "").strip() or None
        await self._put(TMDB_KEY, self._crypto.encrypt_json(key) if key else None)
        self._tmdb_key = key or self._env_tmdb
        secret_registry.add(key)

    async def set_mdblist_key(self, key: str | None) -> None:
        """Stored encrypted, like the TMDB key; an empty key clears it (back to ``MDBLIST_API_KEY``, if set)."""
        key = (key or "").strip() or None
        await self._put(MDBLIST_KEY, self._crypto.encrypt_json(key) if key else None)
        self._mdblist_key = key or self._env_mdblist
        secret_registry.add(key)

    async def set_fanart_key(self, key: str | None) -> None:
        """Stored encrypted, like the TMDB key; an empty key clears it (back to ``FANART_API_KEY``, if set)."""
        key = (key or "").strip() or None
        await self._put(FANART_KEY, self._crypto.encrypt_json(key) if key else None)
        self._fanart_key = key or self._env_fanart
        secret_registry.add(key)

    def request_manager_url(self) -> str | None:
        url = self._cache.get(REQUEST_MANAGER_URL)
        return url if isinstance(url, str) and url else None

    def request_manager(self) -> tuple[str, str] | None:
        """(base url, api key) once both are stored. The key never leaves the server."""
        url = self.request_manager_url()
        return (url, self._request_manager_key) if url and self._request_manager_key else None

    def request_manager_public(self) -> dict[str, Any]:
        return {"url": self.request_manager_url(), "api_key_set": bool(self._request_manager_key)}

    async def set_request_manager(self, url: str | None, api_key: str | None) -> dict[str, Any]:
        """``api_key=None`` keeps the stored key, ``""`` clears it."""
        url = clean_request_manager_url(url)
        key = self._request_manager_key if api_key is None else (api_key.strip() or None)
        # A stored key belongs to the server it was entered for: never carry it to another
        # origin, and drop it when the server is removed.
        if url is None or (api_key is None and _origin(url) != _origin(self.request_manager_url())):
            key = None
        await self._put(REQUEST_MANAGER_URL, url)
        await self._put(REQUEST_MANAGER_KEY, self._crypto.encrypt_json(key) if key else None)
        self._request_manager_key = key
        secret_registry.add(key)
        return self.request_manager_public()

    async def playback_epochs(self) -> tuple[str, str]:
        """The stream-token generation and the recovery epoch players resolve against, kept across restarts.

        Both used to be new on every start, so a restart or an update ended everyone's playback:
        their stream tokens stopped verifying and the web player was refused when it resolved again.
        Only "Stop all streams" changes them now (``store_playback_epochs``). They are made on first use.
        """
        tokens, epoch = self.get(STREAM_TOKEN_GENERATION), self.get(PLAYBACK_EPOCH)
        if not isinstance(tokens, str) or not tokens:
            tokens = secrets.token_hex(16)
            await self._put(STREAM_TOKEN_GENERATION, tokens)
        if not isinstance(epoch, str) or not epoch:
            epoch = secrets.token_hex(16)
            await self._put(PLAYBACK_EPOCH, epoch)
        return tokens, epoch

    async def store_playback_epochs(self, tokens: str, epoch: str) -> None:
        """Keep the pair "Stop all streams" just switched to. It makes them once, in memory, before
        anything is awaited; a second pair made here would kill what was handed out meanwhile."""
        await self._put(STREAM_TOKEN_GENERATION, tokens)
        await self._put(PLAYBACK_EPOCH, epoch)
