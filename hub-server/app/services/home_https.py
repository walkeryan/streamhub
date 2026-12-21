"""The pinned HTTPS home route: the same app, served over TLS on a second port with the hub's own certificate.

At home a client otherwise talks plain HTTP to the hub, or goes out through the reverse proxy or tunnel and
comes back. This listener lets it go straight to the hub, encrypted: the certificate is self-signed
(``infra/tls``), and a client trusts it because the hub, asked over the route it already trusts, gave it the
certificate's SHA-256 (``GET /connections``). Browsers cannot pin a certificate, so this route is for the
native apps; the web app keeps to the address it was opened at.

The listener runs in the same process and event loop as the main server, on the same app, so every request
is answered as on the HTTP port: the same sign-in, the same home-network rule (the peer is the client's own
address; no forwarding header is believed here, as no proxy stands in front of this port). It never stops
the hub from starting: a port already taken, or a certificate that cannot be written, is logged and the
route is simply not offered.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import socket
from collections.abc import Generator
from typing import Any

import uvicorn

from app.infra.settings import APP_VERSION, AppSettings
from app.infra.tls import HubCertificate, ensure_certificate
from app.services.home_discovery import Advertiser, HubAdvert, NoAdvertiser

log = logging.getLogger(__name__)

# Set in the ASGI scope of every request that arrived on this listener (see app.main).
PINNED_SCOPE_KEY = "streamhub.pinned_tls"
START_TIMEOUT_S = 10.0
# Open streams get this long to finish when the hub stops; the main port's own shutdown has run by then.
GRACEFUL_S = 5
STOP_TIMEOUT_S = 15.0

ASGIApp = Any


class _EmbeddedServer(uvicorn.Server):
    """A uvicorn server that leaves the process's signals to the main server, which owns the shutdown."""

    @contextlib.contextmanager
    def capture_signals(self) -> Generator[None, None, None]:
        yield


def _mark_pinned(app: ASGIApp) -> ASGIApp:
    async def pinned(scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope["type"] in ("http", "websocket"):
            scope = {**scope, PINNED_SCOPE_KEY: True}
        await app(scope, receive, send)

    return pinned


class HomeHttps:
    def __init__(self, settings: AppSettings, hub_id: str, advertiser: Advertiser | None = None) -> None:
        self._settings = settings
        self.hub_id = hub_id
        self.advertiser: Advertiser = advertiser or NoAdvertiser()
        self.certificate: HubCertificate | None = None
        # The port actually listened on, while the listener is up; None otherwise.
        self.port: int | None = None
        self._server: _EmbeddedServer | None = None
        self._task: asyncio.Task[None] | None = None

    @property
    def enabled(self) -> bool:
        return self._settings.https_enabled

    @property
    def serving(self) -> bool:
        return self.port is not None and self.certificate is not None

    def connection_fields(self) -> dict[str, Any]:
        """What ``GET /connections`` says of the route: its port and certificate, or nulls while it is not up."""
        if not self.serving:
            return {"https_port": None, "cert_sha256": None}
        assert self.certificate is not None
        return {"https_port": self.port, "cert_sha256": self.certificate.sha256}

    def _bind(self) -> socket.socket:
        host, port = self._settings.https_host, self._settings.https_port
        family = socket.AF_INET6 if ":" in host else socket.AF_INET
        sock = socket.socket(family, socket.SOCK_STREAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind((host, port))
        except OSError:
            sock.close()
            raise
        return sock

    async def start(self, app: ASGIApp) -> None:
        """Make or read the certificate and start listening; on any failure, log it and offer no route."""
        if not self.enabled or self._task is not None:
            return
        try:
            self.certificate = await asyncio.to_thread(ensure_certificate, self._settings.tls_dir, self.hub_id)
            sock = self._bind()
        except Exception as exc:
            log.warning(
                "The HTTPS home route is off: %s",
                exc,
                extra={"https_port": self._settings.https_port},
            )
            return
        config = uvicorn.Config(
            _mark_pinned(app),
            ssl_certfile=str(self.certificate.cert_path),
            ssl_keyfile=str(self.certificate.key_path),
            # The app is already started; this listener only adds a way in to it.
            lifespan="off",
            # Nothing stands in front of this port, so nobody's forwarding header is believed here.
            proxy_headers=False,
            # Logging is set up already (by the main server and the app); leave it as it is.
            log_config=None,
            timeout_graceful_shutdown=GRACEFUL_S,
        )
        server = _EmbeddedServer(config)
        task = asyncio.create_task(server.serve(sockets=[sock]), name="home-https")
        deadline = asyncio.get_running_loop().time() + START_TIMEOUT_S
        while not server.started and not task.done() and asyncio.get_running_loop().time() < deadline:
            await asyncio.sleep(0.02)
        if not server.started:
            server.should_exit = True
            with contextlib.suppress(Exception, asyncio.CancelledError):
                await asyncio.wait_for(task, STOP_TIMEOUT_S)
            sock.close()
            log.warning("The HTTPS home route is off: its listener did not start")
            return
        self._server, self._task = server, task
        self.port = int(sock.getsockname()[1])
        log.info("HTTPS home route listening", extra={"https_port": self.port, "sha256": self.certificate.sha256})
        try:
            await self.advertiser.advertise(HubAdvert(self.hub_id, self.port, self.certificate.sha256, APP_VERSION))
        except Exception:
            log.warning("Could not advertise the HTTPS home route over mDNS", exc_info=True)

    async def stop(self) -> None:
        if self._task is None or self._server is None:
            return
        try:
            await self.advertiser.withdraw()
        except Exception:
            log.warning("Could not withdraw the mDNS advert", exc_info=True)
        self.port = None
        self._server.should_exit = True
        try:
            await asyncio.wait_for(self._task, STOP_TIMEOUT_S)
        except TimeoutError:
            self._server.force_exit = True
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
        except Exception:
            log.warning("The HTTPS home route stopped with an error", exc_info=True)
        self._server, self._task = None, None
