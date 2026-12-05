"""fanart.tv adapter: a second source of clear logos (and backgrounds) for titles TMDB has none for.

One request per title, only while a project API key is set (``FANART_API_KEY`` or Settings):

- a film: ``GET https://webservice.fanart.tv/v3/movies/{tmdb_id}`` (``hdmovielogo``, ``movielogo``,
  ``moviebackground``);
- a series: ``GET https://webservice.fanart.tv/v3/tv/{tvdb_id}`` (``hdtvlogo``, ``clearlogo``,
  ``showbackground``): fanart.tv keys series by their TheTVDB id, which TMDB's external ids give.

The key travels in the ``api-key`` header, never in a URL, a log line or a cache key, and never
reaches a client. Answers (an empty one too, for a title fanart.tv does not know) are cached like
TMDB's. The image URLs are public CDN addresses (``assets.fanart.tv``) with no credential in them, so
they are handed to clients the way TMDB's own artwork is.
"""

from __future__ import annotations

import logging
from collections.abc import Callable
from typing import Any

import httpx

from app.domain.ports import AdapterContext
from app.infra.http import request_with_retry

log = logging.getLogger(__name__)

API = "https://webservice.fanart.tv/v3"
FANART_ATTRIBUTION = "Artwork from fanart.tv"
TTL = 3 * 24 * 3600
TIMEOUT_S = 6.0
# Best first: the HD logo, then the older, smaller one.
KINDS = {
    "movie": {"logo": ("hdmovielogo", "movielogo"), "background": ("moviebackground",)},
    "tv": {"logo": ("hdtvlogo", "clearlogo"), "background": ("showbackground",)},
}
ASSET_HOSTS = ("https://assets.fanart.tv/", "http://assets.fanart.tv/")


def _likes(image: dict[str, Any]) -> int:
    try:
        return int(image.get("likes") or 0)
    except (TypeError, ValueError):
        return 0


def pick(data: dict[str, Any], names: tuple[str, ...]) -> str | None:
    """The best image among the named lists: English, then language-less, then any; most liked first."""
    for name in names:
        images = [
            i
            for i in data.get(name) or []
            if isinstance(i, dict) and isinstance(i.get("url"), str) and i["url"].startswith(ASSET_HOSTS)
        ]
        if not images:
            continue
        rank = {"en": 0, "": 1, "00": 1}
        images.sort(key=lambda i: (rank.get(str(i.get("lang") or ""), 2), -_likes(i)))
        return "https://" + images[0]["url"].split("://", 1)[1]
    return None


class FanartUnavailable(Exception):
    """fanart.tv could not answer (network, rate limit, server error): not the same as "no artwork"."""


class FanartClient:
    def __init__(self, ctx: AdapterContext, key_getter: Callable[[], str | None]) -> None:
        self._ctx = ctx
        self._key_getter = key_getter

    @property
    def enabled(self) -> bool:
        return bool(self._key_getter())

    async def artwork(self, media_type: str, ext_id: int, *, strict: bool = False) -> dict[str, str | None]:
        """``{"logo": url | None, "background": url | None}`` for a film (TMDB id) or a series (TVDB id).

        ``strict`` raises ``FanartUnavailable`` when fanart.tv could not answer, instead of answering
        empty, so a background job does not remember a failed request as "no logo".
        """
        empty: dict[str, str | None] = {"logo": None, "background": None}
        key = self._key_getter()
        if not key or media_type not in KINDS or ext_id <= 0:
            return empty
        path = f"/{'movies' if media_type == 'movie' else 'tv'}/{ext_id}"
        cache_key = "fanart:" + path
        data = await self._ctx.cache.get(cache_key)
        if not isinstance(data, dict):
            try:
                async with self._ctx.http_factory(
                    timeout=TIMEOUT_S, headers={"Accept": "application/json", "api-key": key}
                ) as client:
                    resp = await request_with_retry(client, "GET", f"{API}{path}", retries=2)
            except httpx.HTTPError as exc:
                log.info("fanart request failed", extra={"path": path, "err": type(exc).__name__})
                if strict:
                    raise FanartUnavailable(type(exc).__name__) from exc
                return empty
            if resp.status_code == 404:
                data = {}
            elif resp.status_code >= 400:
                log.info("fanart error", extra={"path": path, "status": resp.status_code})
                if strict:
                    raise FanartUnavailable(str(resp.status_code))
                return empty
            else:
                try:
                    body = resp.json()
                except ValueError:
                    return empty
                data = body if isinstance(body, dict) else {}
            await self._ctx.cache.set(cache_key, data, TTL)
        kinds = KINDS[media_type]
        return {"logo": pick(data, kinds["logo"]), "background": pick(data, kinds["background"])}
