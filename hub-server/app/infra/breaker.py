"""Skip an upstream host that keeps failing, so one dead source can't slow every page.

Each host (scheme, name and port) has a breaker. After ``failures`` connection failures,
timeouts or gateway errors in a row, the host is skipped for ``cooldown_s``: requests to it fail
at once with :class:`CircuitOpen` instead of each waiting out its own timeouts and retries. When
the cooldown ends, one request is let through to test the host. If it works, the host is back; if
it fails, the next cooldown is twice as long, up to ``max_cooldown_s``.

Only failures that say the host can't be reached count. A 404, a 401 or a refused login says the
host is up, so it resets the count like any other answer.
"""

from __future__ import annotations

import logging
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import httpx

log = logging.getLogger(__name__)

FAILURES = 3
COOLDOWN_S = 30.0
MAX_COOLDOWN_S = 300.0
# A gateway in front of the host that can't reach it answers these; 503 is left out because IPTV
# panels also send it when one account is over its connection limit, which says nothing of others.
GATEWAY_FAILURES = frozenset({502, 504})
COUNTED_ERRORS: tuple[type[Exception], ...] = (httpx.ConnectError, httpx.ConnectTimeout, httpx.ReadTimeout)

HostKey = tuple[str, str, int | None]


class CircuitOpen(httpx.ConnectError):
    """The host failed too often just now; this request was not sent."""


def host_key(url: httpx.URL) -> HostKey:
    return (url.scheme, url.host, url.port)


def _label(key: HostKey) -> str:
    scheme, host, port = key
    return f"{scheme}://{host}" + (f":{port}" if port else "")


@dataclass
class _Breaker:
    failures: int = 0
    open_until: float = 0.0  # 0 while closed
    cooldown: float = 0.0
    trial: bool = False  # one request is testing the host after a cooldown
    skipped: int = 0


@dataclass
class Breakers:
    failures: int = FAILURES
    cooldown_s: float = COOLDOWN_S
    max_cooldown_s: float = MAX_COOLDOWN_S
    clock: Callable[[], float] = time.monotonic

    def __post_init__(self) -> None:
        self._hosts: dict[HostKey, _Breaker] = {}
        self.opened = 0  # times any host was skipped since start

    def before(self, key: HostKey, request: httpx.Request | None = None) -> bool:
        """Raise :class:`CircuitOpen` if the host is being skipped; ``True`` when this request is the test."""
        b = self._hosts.get(key)
        if b is None or not b.open_until:
            return False
        now = self.clock()
        if now < b.open_until or b.trial:
            b.skipped += 1
            wait = max(0.0, b.open_until - now)
            raise CircuitOpen(f"{_label(key)} is failing; skipped for {wait:.0f}s more", request=request)
        b.trial = True
        return True

    def succeeded(self, key: HostKey) -> None:
        b = self._hosts.pop(key, None)
        if b is not None and b.open_until:
            log.info("upstream host is back", extra={"host": _label(key), "skipped": b.skipped})

    def failed(self, key: HostKey, reason: str) -> None:
        b = self._hosts.setdefault(key, _Breaker())
        b.failures += 1
        now = self.clock()
        if b.trial:
            b.trial = False
            b.cooldown = min(b.cooldown * 2, self.max_cooldown_s)
            b.open_until = now + b.cooldown
            log.warning("upstream host still failing", extra={"host": _label(key), "err": reason, "skip_s": b.cooldown})
        elif not b.open_until and b.failures >= self.failures:
            b.cooldown = self.cooldown_s
            b.open_until = now + b.cooldown
            self.opened += 1
            log.warning(
                "upstream host keeps failing; skipping it for a while",
                extra={"host": _label(key), "err": reason, "failures": b.failures, "skip_s": b.cooldown},
            )

    def abandoned(self, key: HostKey) -> None:
        """The test request ended without an answer either way (it was cancelled): let the next one test."""
        b = self._hosts.get(key)
        if b is not None:
            b.trial = False

    def stats(self) -> list[dict[str, object]]:
        now = self.clock()
        return [
            {
                "host": _label(key),
                "failures": b.failures,
                "open": bool(b.open_until),
                "retry_in_s": round(max(0.0, b.open_until - now), 1) if b.open_until else 0.0,
                "skipped": b.skipped,
            }
            for key, b in sorted(self._hosts.items())
        ]


class GuardedClient(httpx.AsyncClient):
    """An ``AsyncClient`` that checks the host's breaker before sending and reports how it went."""

    def __init__(self, *, breakers: Breakers, **kw: Any) -> None:
        super().__init__(**kw)
        self._breakers = breakers

    async def send(self, request: httpx.Request, **kw: Any) -> httpx.Response:
        key = host_key(request.url)
        trial = self._breakers.before(key, request)
        try:
            resp = await super().send(request, **kw)
        except COUNTED_ERRORS as exc:
            self._breakers.failed(key, type(exc).__name__)
            raise
        except httpx.TransportError:
            # A reset or a protocol error mid-answer, or this hub's own pool being full: not counted either way.
            if trial:
                self._breakers.abandoned(key)
            raise
        except httpx.HTTPError:
            # Too many redirects and the like: the host answered.
            self._breakers.succeeded(key)
            raise
        except BaseException:
            # Cancelled before any answer: that says nothing about the host.
            if trial:
                self._breakers.abandoned(key)
            raise
        if resp.status_code in GATEWAY_FAILURES:
            self._breakers.failed(key, f"HTTP {resp.status_code}")
        else:
            self._breakers.succeeded(key)
        return resp
