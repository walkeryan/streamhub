"""Reverse proxies trusted by name: ``FORWARDED_ALLOW_IPS=127.0.0.1,my-tunnel``.

A container's address is whatever Docker hands it that day, and a restart of the Docker service
hands out new ones; its name stays. ``uvicorn --proxy-headers`` compares addresses only, so a
name in the list means nothing to it. For a connection from the address such a name has right
now, the middleware here does what uvicorn does for a listed address: it puts the client the
proxy forwarded for in the peer's place (port 0, see ``vouched_for``) and takes the scheme from
``X-Forwarded-Proto``. Everything after it then knows one kind of trusted proxy.

A name is believed as far as whoever answers for it: meant for a container on the server's own
Docker network, where Docker itself answers.
"""

from __future__ import annotations

import asyncio
import ipaddress
import logging
import re
import socket
import time
from collections.abc import Awaitable, Callable

from starlette.datastructures import Headers
from starlette.types import ASGIApp, Receive, Scope, Send

from app.services.network import Address, Network, _trusted, _vouched, parse_address

log = logging.getLogger(__name__)

# A host name as DNS and Docker write one. Whatever else is in the list stays ignored, as it always was.
_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,252}")

KNOWN_FOR_S = 30.0  # a proxy still at its address: how long before its name is asked about again
ASK_EVERY_S = 2.0  # a peer that is no known proxy: how often the names are asked, in case one moved
LOOKUP_TIMEOUT_S = 2.0

Lookup = Callable[[str], Awaitable[list[str]]]


def proxy_names(spec: str) -> tuple[str, ...]:
    """The host names in ``FORWARDED_ALLOW_IPS``: entries that are neither ``*`` nor an address or CIDR block."""
    parts = dict.fromkeys(part.strip() for part in spec.split(",") if part.strip())
    if "*" in parts:
        return ()  # everyone is believed already
    names = []
    for part in parts:
        try:
            ipaddress.ip_network(part, strict=False)
        except ValueError:
            # A letter somewhere: a bare number is an address to a resolver, in a spelling nobody means.
            if _NAME.fullmatch(part) and any(ch.isalpha() for ch in part):
                names.append(part)
    return tuple(names)


async def dns_lookup(name: str) -> list[str]:
    infos = await asyncio.get_running_loop().getaddrinfo(name, None, type=socket.SOCK_STREAM)
    return [str(info[4][0]) for info in infos]


class NamedProxies:
    """The addresses the named proxies have right now, asked for again as the answer goes stale."""

    def __init__(self, spec: str, *, lookup: Lookup | None = None, clock: Callable[[], float] = time.monotonic) -> None:
        self.names = proxy_names(spec)
        self.networks: tuple[Network, ...] = _trusted(spec)[1]
        self._lookup = lookup
        self._clock = clock
        self._found: dict[str, tuple[Address, ...]] = {}
        self._addresses: frozenset[Address] = frozenset()
        self._asked: float | None = None
        self._retry_s = ASK_EVERY_S
        self._lock = asyncio.Lock()

    async def addresses(self, peer: Address) -> frozenset[Address]:
        """Every address a named proxy has. ``peer`` decides how old an answer may be: one from a
        known proxy keeps it a while; anyone else might be a proxy that moved, so it is asked soon."""
        if not self._fresh(peer):
            async with self._lock:
                if not self._fresh(peer):
                    await self._ask()
        return self._addresses

    def _fresh(self, peer: Address) -> bool:
        if self._asked is None:
            return False
        return self._clock() - self._asked < (KNOWN_FOR_S if peer in self._addresses else self._retry_s)

    async def _ask(self) -> None:
        answers = await asyncio.gather(*(self._resolve(name) for name in self.names))
        # No answer in time is not "no such name": nobody said the proxy moved, so what was known stands.
        found = {
            name: self._found.get(name, ()) if answer is None else answer
            for name, answer in zip(self.names, answers, strict=True)
        }
        for name, addresses in found.items():
            if self._asked is None or addresses != self._found.get(name):
                if addresses:
                    log.info("Trusted proxy %s is at %s", name, ", ".join(map(str, addresses)))
                else:
                    log.warning(
                        "Trusted proxy %s (FORWARDED_ALLOW_IPS) has no address: nothing is believed from it", name
                    )
        self._found = found
        self._addresses = frozenset(address for addresses in found.values() for address in addresses)
        # A resolver that does not answer holds up the request that asked: leave it be for a while.
        self._retry_s = KNOWN_FOR_S if any(answer is None for answer in answers) else ASK_EVERY_S
        self._asked = self._clock()

    async def _resolve(self, name: str) -> tuple[Address, ...] | None:
        """Where the name is now, in a fixed order. Empty: there is no such name. None: nobody answered in time."""
        try:
            raw = await asyncio.wait_for((self._lookup or dns_lookup)(name), LOOKUP_TIMEOUT_S)
        except TimeoutError:
            return None
        except (OSError, ValueError):  # no such name, or one no resolver would take
            return ()
        return tuple(sorted({a for a in map(parse_address, raw) if a is not None}, key=lambda a: (a.version, int(a))))


class NamedProxyMiddleware:
    """Puts the client a named proxy forwarded for in the proxy's place, as uvicorn does for a listed address.

    Outermost in the app, so that everything reading the peer, uvicorn's access log included, reads
    the client. Without an ``X-Forwarded-For`` that can be walked there is nobody to vouch for and
    the request is left as it came: from a peer nothing is believed from.
    """

    def __init__(self, app: ASGIApp, proxies: NamedProxies) -> None:
        self.app = app
        self.proxies = proxies

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if self.proxies.names and scope["type"] in ("http", "websocket"):
            await self._vouch(scope)
        await self.app(scope, receive, send)

    async def _vouch(self, scope: Scope) -> None:
        client = scope.get("client")
        peer = parse_address(client[0]) if client else None
        headers = Headers(scope=scope)
        hops = [hop.strip() for hop in ",".join(headers.getlist("x-forwarded-for")).split(",") if hop.strip()]
        if peer is None or not hops:
            return  # nothing forwarded: no name needs asking about, so a device at home never waits for one
        named = await self.proxies.addresses(peer)
        if peer not in named:
            # Anyone else, or a client uvicorn already vouched for. (When that "client" is a named proxy,
            # a listed address stood in front of it, and the walk below goes on from where uvicorn stopped.)
            return
        proxies = self.proxies.networks + tuple(ipaddress.ip_network(address) for address in named)
        vouched = _vouched(hops, proxies)
        if vouched is None:
            return
        scope["client"] = (vouched, 0)
        proto = headers.get("x-forwarded-proto", "").strip()
        if proto in ("http", "https", "ws", "wss"):
            scope["scheme"] = proto.replace("http", "ws") if scope["type"] == "websocket" else proto
