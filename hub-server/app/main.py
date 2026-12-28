"""FastAPI application factory. Run: ``uvicorn app.main:app --port 8787``."""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from app.api.deps import playback_watch_gate
from app.api.routers import (
    auth,
    cast,
    catalog,
    diagnostics,
    discovery,
    metrics,
    owner_pin,
    playback,
    recordings,
    remote_access,
    requests,
    room_tools,
    rooms,
    setup,
    sources,
    system,
    users,
    viewing,
)
from app.container import Container, build_container, shutdown, startup
from app.infra.logging import configure_logging
from app.infra.settings import APP_VERSION, AppSettings
from app.services.context import is_https, public_base
from app.services.errors import PermissionDenied, ServiceError
from app.services.home_https import PINNED_SCOPE_KEY
from app.services.named_proxies import NamedProxies, NamedProxyMiddleware
from app.services.network import is_trusted_proxy, vouched_for

log = logging.getLogger(__name__)
API_PREFIX = "/api/v1"

# On every response. A response that set one of these itself (a stricter referrer policy on a
# sign-in redirect, the web app's own content policy) keeps what it set.
SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "same-origin",
    "X-Frame-Options": "DENY",
    "Content-Security-Policy": "frame-ancestors 'none'",
}
HSTS = "max-age=31536000"
# For the web app's HTML, written against what the built app loads: its own scripts and one
# stylesheet (React sets inline style attributes), posters and channel logos from wherever the
# sources keep them, the QR code and icons as data: URLs, video through Media Source Extensions
# (blob:) or straight from a source when it is not proxied, the players' blob: workers, and the
# API and room socket. A trailer on YouTube opens in a new tab and needs nothing here.
WEB_APP_CSP = "; ".join(
    (
        "default-src 'self'",
        # Google's Cast sender library, which Chromium browsers load to play on a Chromecast.
        "script-src 'self' https://www.gstatic.com",
        "style-src 'self' 'unsafe-inline'",
        "img-src 'self' data: blob: https: http:",
        "media-src 'self' data: blob: https: http:",
        "connect-src 'self' data: blob: https: http: ws: wss:",
        "worker-src 'self' blob:",
        "font-src 'self' data:",
        "object-src 'none'",
        "base-uri 'self'",
        "form-action 'self'",
        "frame-ancestors 'none'",
    )
)


# A stream address is its own credential (the token in its path), and a Chromecast's player fetches
# playlists and segments from Google's page, not this site's: any origin may read them, without cookies.
STREAM_PREFIX = f"{API_PREFIX}/stream/"
STREAM_CORS = {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Expose-Headers": "Accept-Ranges, Content-Length, Content-Range",
}
STREAM_PREFLIGHT = {
    **STREAM_CORS,
    "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
    "Access-Control-Allow-Headers": "Range",
    "Access-Control-Max-Age": "600",
}


async def _stream_cors(request: Request, call_next: Callable[[Request], Awaitable[Response]]) -> Response:
    if request.method == "OPTIONS" and "access-control-request-method" in request.headers:
        return Response(status_code=204, headers=STREAM_PREFLIGHT)
    response = await call_next(request)
    for name, value in STREAM_CORS.items():
        response.headers.setdefault(name, value)
    return response


def secure(response: Response, https: bool) -> Response:
    for name, value in SECURITY_HEADERS.items():
        response.headers.setdefault(name, value)
    if https:
        # Only over HTTPS as a trusted proxy reports it: on plain HTTP the header means nothing,
        # and a client must not be able to make the server pin itself.
        response.headers.setdefault("Strict-Transport-Security", HSTS)
    return response


def _err(
    status: int,
    code: str,
    message: str,
    headers: dict[str, str] | None = None,
    extra: dict[str, Any] | None = None,
) -> JSONResponse:
    return JSONResponse({**(extra or {}), "code": code, "message": message}, status_code=status, headers=headers)


def create_app(
    settings: AppSettings | None = None,
    *,
    container: Container | None = None,
    start_background: bool = True,
) -> FastAPI:
    settings = settings or AppSettings()
    configure_logging(settings.log_level, settings.log_format)
    c = container or build_container(settings)

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        await startup(c, start_background=start_background)
        if start_background:
            # The pinned HTTPS home route: this same app on a second port (services/home_https.py).
            await c.home_https.start(app)
        log.info("StreamHub started", extra={"version": APP_VERSION})
        try:
            yield
        finally:
            await c.home_https.stop()
            await shutdown(c)

    app = FastAPI(
        title="StreamHub API",
        version=APP_VERSION,
        description="Unified streaming hub. Base path /api/v1.",
        lifespan=lifespan,
        # The whole API described to whoever asks: only where the operator asked for it.
        docs_url="/api/docs" if settings.api_docs_enabled else None,
        redoc_url=None,
        openapi_url="/api/openapi.json" if settings.api_docs_enabled else None,
    )
    app.state.container = c

    if settings.cors_origin_list:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=settings.cors_origin_list,
            allow_credentials=True,
            allow_methods=["*"],
            allow_headers=["*"],
        )

    @app.middleware("http")
    async def request_context(request: Request, call_next: Callable[[Request], Awaitable[Response]]) -> Response:
        # What the outside world calls this server is a trusted proxy's to say, and nobody else's:
        # these build the links and redirects handed out and decide which cookies are Secure.
        peer, port = (request.client.host, request.client.port) if request.client else (None, None)
        trusted = vouched_for(port) or is_trusted_proxy(peer, settings.forwarded_allow_ips)
        said = request.headers if trusted else {}
        proto = said.get("x-forwarded-proto", request.url.scheme).split(",")[0].strip()
        host = said.get("x-forwarded-host", request.headers.get("host", request.url.netloc))
        prefix = said.get("x-forwarded-prefix", "").rstrip("/")
        t1 = public_base.set(f"{proto}://{host.split(',')[0].strip()}{prefix}")
        t2 = is_https.set(proto == "https")
        # No HSTS from the pinned home route: browsers remember it per host name, not per port, and the
        # same name's plain HTTP port would then be unreachable to them.
        hsts = proto == "https" and not request.scope.get(PINNED_SCOPE_KEY)
        # Whether the request itself came over https (the remote access check reports it); HSTS is narrower.
        request.state.https = proto == "https"
        request.state.hsts = hsts
        try:
            if request.url.path.startswith(STREAM_PREFIX):
                return secure(await _stream_cors(request, call_next), hsts)
            return secure(await call_next(request), hsts)
        finally:
            public_base.reset(t1)
            is_https.reset(t2)

    # Added last, so it runs first: a proxy trusted by name is settled before anything reads the peer.
    app.add_middleware(NamedProxyMiddleware, proxies=NamedProxies(settings.forwarded_allow_ips))

    @app.exception_handler(ServiceError)
    async def service_error(req: Request, exc: ServiceError) -> JSONResponse:
        headers = {"WWW-Authenticate": "Bearer"} if exc.status == 401 else None
        if exc.status == 401 or (exc.status in PLAYBACK_REFUSALS and _is_playback(req.url.path)):
            # The access log shows only the status: why (expired, stale, revoked; paused, busy, at
            # capacity, upstream down) is what tells a client that renews as it should from one that
            # is stuck, and what an incident is read from afterwards. Only the code is logged: a
            # message can name a title, and the path is cut before any token.
            log.info("refused %s %s on %s %s", exc.status, exc.code, req.method, _loggable_path(req.url.path))
        if exc.status == 429 and hasattr(exc, "retry_after"):
            headers = {"Retry-After": str(exc.retry_after)}
        if isinstance(exc, PermissionDenied):
            return JSONResponse(
                {"code": exc.code, "message": exc.message, "missing": exc.missing}, status_code=exc.status
            )
        return _err(exc.status, exc.code, exc.message, headers, exc.extra)

    @app.exception_handler(RequestValidationError)
    async def validation_error(_req: Request, exc: RequestValidationError) -> JSONResponse:
        first = exc.errors()[0] if exc.errors() else {}
        loc = ".".join(str(x) for x in first.get("loc", []) if x != "body")
        return _err(422, "validation_error", f"{loc}: {first.get('msg', 'invalid request')}".strip(": "))

    @app.exception_handler(StarletteHTTPException)
    async def http_error(_req: Request, exc: StarletteHTTPException) -> JSONResponse:
        return _err(exc.status_code, "http_error", str(exc.detail))

    @app.exception_handler(Exception)
    async def unhandled(request: Request, exc: Exception) -> Response:
        log.exception("unhandled error")
        # Answered outside the middleware above, so the headers are put on here.
        hsts = bool(getattr(request.state, "hsts", False))
        return secure(_err(500, "internal_error", "internal server error"), hsts)

    for r in (
        auth.router,
        setup.router,
        owner_pin.router,
        sources.router,
        catalog.router,
        discovery.router,
        cast.router,
        system.router,
        remote_access.router,
        diagnostics.router,
        requests.router,
        users.router,
        rooms.router,
        room_tools.router,
        recordings.router,
        viewing.router,
    ):
        app.include_router(r, prefix=API_PREFIX)
    # The resolver knows nothing of permissions: what a caller may play is settled before it runs.
    app.include_router(playback.router, prefix=API_PREFIX, dependencies=[Depends(playback_watch_gate)])

    # At the root, where Prometheus looks by default; before the web client's catch-all.
    app.include_router(metrics.router)

    _mount_web(app, settings.web_dist)
    return app


# Refusals of playback and of a stream's own requests that are logged with their reason.
PLAYBACK_REFUSALS = frozenset({403, 409, 410, 502, 503})


def _is_playback(path: str) -> bool:
    return path.startswith((f"{API_PREFIX}/playback/", f"{API_PREFIX}/stream/"))


def _loggable_path(path: str) -> str:
    """A request path without its secrets: a stream's token and what follows it are left out, except
    which of the stream's requests it was (the playlist, a segment, a proxied piece)."""
    head, stream, rest = path.partition("/stream/")
    if not stream:
        return path
    parts = rest.split("/")
    kind = parts[1] if len(parts) > 1 and parts[1] in ("index.m3u8", "hls", "seg") else ""
    return f"{head}/stream/-/{kind}".rstrip("/")


def _mount_web(app: FastAPI, dist: Path) -> None:
    """Serve the built web client at / with SPA fallback (only if the build exists)."""
    index = dist / "index.html"

    @app.get("/{full_path:path}", include_in_schema=False)
    async def spa(full_path: str) -> Any:
        if full_path.startswith("api/"):
            return _err(404, "not_found", "no such endpoint")
        if not index.is_file():
            if full_path == "":
                return JSONResponse({"name": "StreamHub", "version": APP_VERSION})
            return _err(404, "not_found", "web client not installed")
        root = dist.resolve()
        candidate = (dist / full_path).resolve()
        if full_path and candidate.is_file() and root in candidate.parents:
            cache = "public, max-age=31536000, immutable" if "/assets/" in f"/{full_path}" else "no-cache"
            return FileResponse(candidate, headers={"Cache-Control": cache})
        return FileResponse(index, headers={"Cache-Control": "no-cache", "Content-Security-Policy": WEB_APP_CSP})


_app: FastAPI | None = None


def __getattr__(name: str) -> Any:
    """``app.main:app`` is built on first access so importing this module has no side effects."""
    global _app
    if name == "app":
        if _app is None:
            _app = create_app()
        return _app
    raise AttributeError(name)
