"""Shared outbound HTTP helpers."""

from __future__ import annotations

import asyncio
import json
import logging
import urllib.request
from typing import Any

import httpx

from app.infra.breaker import Breakers, CircuitOpen, GuardedClient
from app.infra.logging import redact_url

log = logging.getLogger(__name__)

DEFAULT_UA = "StreamHub/1.0 (+https://github.com/streamhub)"
REDIRECTS = (301, 302, 303, 307, 308)
# Bodies bigger than this are decoded off the event loop: a big provider catalog takes seconds.
JSON_IN_THREAD_BYTES = 256 * 1024


def make_client(
    timeout: float | httpx.Timeout | None = 20.0, *, breakers: Breakers | None = None, **kw: Any
) -> httpx.AsyncClient:
    """Build the shared outbound client.

    ``timeout`` may be a number (seconds; ``None`` = no limit) or a ready-made ``httpx.Timeout``,
    which is used as-is. A plain number gets a 10 s connect timeout. With ``breakers``, a host
    that keeps failing is skipped for a while (see ``app.infra.breaker``).
    """
    headers = {"User-Agent": DEFAULT_UA}
    headers.update(kw.pop("headers", {}) or {})
    to = timeout if isinstance(timeout, httpx.Timeout) else httpx.Timeout(timeout, connect=10.0)
    if breakers is not None:
        return GuardedClient(timeout=to, follow_redirects=True, headers=headers, breakers=breakers, **kw)
    return httpx.AsyncClient(
        timeout=to,
        follow_redirects=True,
        headers=headers,
        **kw,
    )


class _Borrowed(httpx.AsyncBaseTransport):
    """The shared pool, lent to one client: closing the client leaves the pool open for the next."""

    def __init__(self, pool: httpx.AsyncHTTPTransport) -> None:
        self._pool = pool

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        return await self._pool.handle_async_request(request)

    async def aclose(self) -> None:
        return None


# Options that change how connections are made; a client given any of these gets its own pool.
_OWN_POOL = frozenset({"transport", "mounts", "verify", "cert", "http1", "http2", "limits", "proxy", "trust_env"})


class Outbound:
    """Every outbound client the hub makes: one connection pool, and one breaker per upstream host.

    Adapters still open a client per call (``async with ctx.http_factory(...)``), but the clients
    share kept-alive connections instead of each paying for a new connection and TLS handshake,
    and a host that keeps failing is skipped for all of them at once. When the environment sets a
    proxy, each client keeps its own pool so httpx still routes it through the proxy.
    """

    def __init__(self, breakers: Breakers | None = None, *, pool: bool = True) -> None:
        self.breakers = breakers or Breakers()
        self._pool: httpx.AsyncHTTPTransport | None = None
        if pool and not _env_proxies():
            # Streams hold their connection for as long as someone watches, so the pool has no cap.
            limits = httpx.Limits(max_connections=None, max_keepalive_connections=32, keepalive_expiry=30.0)
            self._pool = httpx.AsyncHTTPTransport(limits=limits)

    def client(self, timeout: float | httpx.Timeout | None = 20.0, **kw: Any) -> httpx.AsyncClient:
        if self._pool is not None and not (kw.keys() & _OWN_POOL):
            kw["transport"] = _Borrowed(self._pool)
        return make_client(timeout, breakers=self.breakers, **kw)

    async def aclose(self) -> None:
        if self._pool is not None:
            await self._pool.aclose()


def _env_proxies() -> bool:
    return any(k in ("http", "https", "all") for k in urllib.request.getproxies())


async def request_with_retry(
    client: httpx.AsyncClient,
    method: str,
    url: str,
    *,
    retries: int = 3,
    backoff: float = 0.5,
    retry_statuses: tuple[int, ...] = (429, 502, 503, 504),
    **kw: Any,
) -> httpx.Response:
    """Request with exponential backoff; honours ``Retry-After`` on 429."""
    attempt = 0
    while True:
        try:
            resp = await client.request(method, url, **kw)
        except httpx.TransportError as exc:
            # A skipped host is skipped for every attempt; waiting out the backoff would only slow the page.
            if attempt >= retries or isinstance(exc, CircuitOpen):
                raise
            delay = backoff * (2**attempt)
            log.warning("http transport error, retrying", extra={"url": redact_url(url), "err": str(exc)})
        else:
            if resp.status_code not in retry_statuses or attempt >= retries:
                return resp
            delay = backoff * (2**attempt)
            ra = resp.headers.get("Retry-After")
            if ra:
                try:
                    delay = max(delay, min(float(ra), 30.0))
                except ValueError:
                    pass
            log.info("http retryable status", extra={"url": redact_url(url), "status": resp.status_code})
        attempt += 1
        await asyncio.sleep(delay)


async def pin_upstream_session(http: httpx.AsyncClient, url: str, headers: dict[str, str] | None = None) -> str:
    """The URL one viewer keeps using for a file: its same-origin redirect target, when there is one.

    Some panels answer the first request for a file with a redirect that carries a per-viewer
    session in its query and count every later request without it as another viewer. A player that
    asks for the original URL again on each seek (ffmpeg does) is then refused at the source's
    connection limit. One request, not followed, finds the target; ``Range: bytes=0-0`` keeps a
    server that answers directly from sending the file. One hop, same origin: a redirect elsewhere
    is ordinary and left to normal redirect handling. Anything else returns ``url`` unchanged.
    """
    resp: httpx.Response | None = None
    try:
        request = http.build_request("GET", url, headers={**(headers or {}), "Range": "bytes=0-0"})
        resp = await http.send(request, stream=True, follow_redirects=False)
        location = resp.headers.get("location")
        if resp.status_code in REDIRECTS and location:
            target = request.url.join(location)
            if (target.scheme, target.host, target.port) == (request.url.scheme, request.url.host, request.url.port):
                return str(target)
    except (httpx.HTTPError, httpx.InvalidURL, OSError) as exc:
        # Both URLs embed credentials; the target is never logged at all.
        log.info("upstream session not pinned", extra={"url": redact_url(url), "err": type(exc).__name__})
    finally:
        if resp is not None:
            await resp.aclose()
    return url


async def json_body(resp: httpx.Response) -> Any:
    """``resp.json()``, decoded in a worker thread when the body is large.

    Raises ``ValueError`` on a body that isn't JSON, like ``resp.json()`` does.
    """
    body = resp.content
    if len(body) < JSON_IN_THREAD_BYTES:
        return resp.json()
    return await asyncio.to_thread(json.loads, body)
