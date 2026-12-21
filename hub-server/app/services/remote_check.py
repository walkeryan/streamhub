"""The remote-access self-test: does the household's public address reach this hub the way a player needs?

StreamHub has no relay of its own: a player outside the home reaches the hub through the household's
reverse proxy or tunnel, at full quality and with nothing to subscribe to. This is the check that the
proxy is set up right. The hub asks itself, through the public address the administrator entered, the
questions a remote player depends on, and says for each what is wrong and how to fix it:

- the address is set and uses HTTPS;
- the hub answers there at all (``GET /api/v1/health``), and it is this hub that answers: a probe
  carries a one-time nonce the hub made, and the probe route records the request when it arrives;
- the proxy says whom it forwarded for, and is trusted to (``FORWARDED_ALLOW_IPS``), so the client
  address and with it ``remote.access`` are real; the list of trusted proxies is not ``*``;
- the proxy tells the hub the visitor used HTTPS;
- WebSocket upgrades get through, which watch rooms need;
- a few megabytes come back whole and unbuffered, timed, so the person sees the rate their line
  carries and that nothing caps it;
- whether overlay networks (Tailscale's ``100.64.0.0/10``) count as home.

Requests go only to the configured ``public_url`` and only to paths the hub builds itself; nothing a
response says is followed (no redirects) or passed back beyond its status. The probe routes answer
only while a check is running and only to its nonce. One check runs at a time.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import ipaddress
import os
import secrets
import time
from collections.abc import Callable
from dataclasses import asdict, dataclass, field
from typing import Any, Literal
from urllib.parse import urlsplit

import httpx

from app.services.errors import Conflict
from app.services.network import DEFAULT_HOME_NETWORKS, is_home, parse_address, parse_networks

Status = Literal["ok", "warning", "problem", "skipped"]

REQUEST_TIMEOUT_S = 5.0
PAYLOAD_BYTES = 8 * 1024 * 1024
PAYLOAD_DEADLINE_S = 20.0
PROBE_TTL_S = 60.0
# Rough floor for one 1080p stream at full quality; below it a remote player may have to step down.
FULL_QUALITY_MBPS = 8.0
OVERLAY = ipaddress.IPv4Network("100.64.0.0/10")
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

_block: bytes | None = None


def payload_block() -> bytes:
    """256 KiB of random bytes, made once: nothing between here and the player can compress it."""
    global _block
    if _block is None:
        _block = os.urandom(256 * 1024)
    return _block


def clean_public_url(value: Any) -> str | None:
    """The ``public_url`` setting in canonical form, None to clear it, or ``ValueError``.

    An http(s) address with a host, and at most a path prefix the proxy serves the hub under; no
    credentials, query or fragment. Never this machine itself or an address no outside device has.
    """
    url = str(value or "").strip().rstrip("/")
    if not url:
        return None
    try:
        parts = urlsplit(url)
        host = (parts.hostname or "").lower()
        valid = parts.scheme in ("http", "https") and bool(host) and parts.port != 0
    except ValueError:
        valid, host = False, ""
    if not valid or parts.username or parts.password or parts.query or parts.fragment or len(url) > 255:
        raise ValueError("invalid public_url")
    literal = parse_address(host)
    if host == "localhost" or host.endswith(".localhost"):
        raise ValueError("invalid public_url")
    if literal is not None and (
        literal.is_loopback or literal.is_link_local or literal.is_unspecified or literal.is_multicast
    ):
        raise ValueError("invalid public_url")
    path = parts.path.rstrip("/")
    return f"{parts.scheme}://{parts.netloc.lower()}{path}"


def looks_public(url: str | None, home_networks: str) -> str | None:
    """``url`` when it could be the household's public address (https, a name or an outside address), else None."""
    if not url:
        return None
    try:
        cleaned = clean_public_url(url)
    except ValueError:
        return None
    if cleaned is None or not cleaned.startswith("https://"):
        return None
    host = urlsplit(cleaned).hostname or ""
    if parse_address(host) is not None and is_home(host, home_networks):
        return None
    if "." not in host and parse_address(host) is None:
        return None  # a bare machine name only resolves at home
    return cleaned


@dataclass
class Check:
    id: str
    title: str
    status: Status
    summary: str
    fix: str | None = None


@dataclass
class Arrival:
    """What the hub saw of a probe request: where it came from and what the proxy said about it."""

    peer: str | None
    vouched: bool
    trusted: bool
    forwarded: dict[str, str]
    client: str | None
    https: bool


@dataclass
class _Probe:
    nonce: str
    expires: float
    arrival: Arrival | None = None
    ws: bool = False
    payload: bool = False


@dataclass
class _Throughput:
    status: int
    received: int
    elapsed: float
    first_byte: float
    timed_out: bool
    error: str | None = None


@dataclass
class Report:
    public_url: str | None
    detected_url: str | None
    mbps: float | None
    checks: list[Check] = field(default_factory=list)

    def as_dict(self) -> dict[str, Any]:
        return asdict(self)


# ---------------------------------------------------------------- the judgements, one per check
def address_check(url: str | None, detected: str | None, home_networks: str) -> Check:
    title = "Public address"
    if url is None:
        example = detected or "https://streamhub.example.com"
        return Check(
            "public_url",
            title,
            "problem",
            "No public address is set, so there is nothing to check.",
            f"Enter the address you open StreamHub at from outside your home, for example {example}.",
        )
    host = urlsplit(url).hostname or ""
    if parse_address(host) is not None and is_home(host, home_networks):
        return Check(
            "public_url",
            title,
            "warning",
            f"{host} is an address on your home network: devices outside cannot reach it.",
            "Enter the public name your reverse proxy or tunnel serves StreamHub at.",
        )
    if not url.startswith("https://"):
        return Check(
            "public_url",
            title,
            "problem",
            f"{url} is plain http: passwords and sign-in tokens would cross the internet unencrypted.",
            "Put HTTPS in front of the hub (Caddy, nginx with Let's Encrypt, Traefik and Cloudflare Tunnel all do it) "
            "and enter the https:// address.",
        )
    return Check("public_url", title, "ok", f"{url} is set and uses HTTPS.")


def trusted_list_check(trusted_proxies: str, peer: str | None) -> Check:
    title = "Trusted proxies (FORWARDED_ALLOW_IPS)"
    parts = [part.strip() for part in (trusted_proxies or "").split(",") if part.strip()]
    if "*" in parts:
        example = peer or "172.18.0.0/16"
        return Check(
            "trusted_proxies",
            title,
            "problem",
            "FORWARDED_ALLOW_IPS is '*': anyone who reaches the hub without the proxy can claim any address, "
            "a home one included, and get past the home-network rule.",
            f"Set FORWARDED_ALLOW_IPS to the proxy's address, network or container name (for example {example}) "
            "and restart the hub.",
        )
    return Check("trusted_proxies", title, "ok", f"FORWARDED_ALLOW_IPS names {', '.join(parts) or 'nobody'}.")


def client_address_check(arrival: Arrival, home_networks: str) -> Check:
    """Does the hub see the real client behind the proxy? Without it ``remote.access`` refuses nobody, or everybody."""
    title = "Real client addresses"
    names = sorted(arrival.forwarded)
    if arrival.vouched or (arrival.trusted and "x-forwarded-for" in arrival.forwarded):
        return Check(
            "client_address", title, "ok", f"The proxy is trusted and says the request came from {arrival.client}."
        )
    peer = arrival.peer or "an unknown address"
    if names and not arrival.trusted:
        return Check(
            "client_address",
            title,
            "problem",
            f"The request came through a proxy at {peer}, which FORWARDED_ALLOW_IPS does not list, so the hub "
            "cannot tell where anyone really is: remote users are refused even at home.",
            f"Add {peer} to FORWARDED_ALLOW_IPS (or the proxy's Docker network, for example 172.18.0.0/16, or its "
            "container name) and restart the hub.",
        )
    if names:
        return Check(
            "client_address",
            title,
            "problem",
            f"The proxy names the visitor only in {', '.join(names)}, and the hub reads X-Forwarded-For.",
            "Have the proxy append the client to X-Forwarded-For (nginx: "
            "proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;).",
        )
    if is_home(arrival.peer, home_networks):
        return Check(
            "client_address",
            title,
            "problem",
            f"The request reached the hub from {peer}, a home address, and the proxy did not say whom it forwarded "
            "for: every remote visitor looks like a device at home, and the home-network rule refuses nobody.",
            "Have the proxy send X-Forwarded-For (nginx: proxy_set_header X-Forwarded-For "
            "$proxy_add_x_forwarded_for;) and list it in FORWARDED_ALLOW_IPS.",
        )
    return Check(
        "client_address",
        title,
        "ok",
        f"The request reached the hub directly from {peer}, with no proxy in between, so that address is real.",
    )


def https_check(url: str, arrival: Arrival) -> Check:
    title = "HTTPS seen by the hub"
    if not url.startswith("https://"):
        return Check("https", title, "skipped", "Not checked: the public address is not https.")
    if arrival.https:
        return Check("https", title, "ok", "The proxy tells the hub that visitors use HTTPS.")
    return Check(
        "https",
        title,
        "warning",
        "The hub saw this request as plain http: the proxy did not send X-Forwarded-Proto: https, or is not "
        "trusted. Links the hub builds then start with http:// and its HTTPS-only protections stay off.",
        "Have the proxy set X-Forwarded-Proto (nginx: proxy_set_header X-Forwarded-Proto $scheme;) and list it "
        "in FORWARDED_ALLOW_IPS.",
    )


def outside_note(url: str, arrival: Arrival, home_networks: str) -> str | None:
    """Why reaching itself may not prove the address works from outside, when the way back was through home."""
    known = arrival.vouched or (arrival.trusted and "x-forwarded-for" in arrival.forwarded)
    if known and is_home(arrival.client, home_networks):
        return (
            f"It came back from {arrival.client}, an address on your home network: your router or DNS sends the "
            f"public name straight to the proxy, so this does not prove that {url} works from outside. Open it on "
            "a phone with Wi-Fi off to be sure."
        )
    return None


def websocket_check(status: int | None, accepted: bool, arrived: bool, error: str | None) -> Check:
    title = "Watch rooms (WebSockets)"
    fix = (
        "Pass WebSocket upgrades through the proxy. nginx: proxy_http_version 1.1; proxy_set_header Upgrade "
        '$http_upgrade; proxy_set_header Connection "upgrade"; Nginx Proxy Manager: turn on Websockets Support. '
        "Caddy, Traefik and Cloudflare Tunnel pass them by default."
    )
    if status == 101 and accepted and arrived:
        return Check("websocket", title, "ok", "WebSocket upgrades reach the hub, so watch rooms stay in sync.")
    said = error or (f"answered {status}" if status is not None else "did not answer")
    return Check(
        "websocket",
        title,
        "problem",
        f"A WebSocket upgrade through the public address {said} instead of switching protocols: watch rooms "
        "cannot keep everyone in sync.",
        fix,
    )


def mbps(received: int, elapsed: float) -> float | None:
    if received <= 0 or elapsed <= 0:
        return None
    return round(received * 8 / elapsed / 1_000_000, 1)


def throughput_check(t: _Throughput) -> Check:
    title = "Full-quality video"
    if t.error is not None or t.status != 200:
        said = t.error or f"answered {t.status}"
        return Check(
            "throughput",
            title,
            "problem",
            f"The test download through the public address {said}.",
            "Make sure the proxy forwards every path under /api/v1 to the hub.",
        )
    rate = mbps(t.received, t.elapsed)
    shown = f"about {rate:g} Mbps" if rate is not None else "almost nothing"
    if t.received < PAYLOAD_BYTES and not t.timed_out:
        return Check(
            "throughput",
            title,
            "problem",
            f"The {PAYLOAD_BYTES // (1024 * 1024)} MB test download was cut short after "
            f"{t.received / (1024 * 1024):.1f} MB.",
            "Look for a limit on response size or time in the proxy (nginx: proxy_max_temp_file_size, "
            "proxy_read_timeout) and turn its buffering off for StreamHub (proxy_buffering off;).",
        )
    if t.elapsed >= 1.0 and t.first_byte >= 0.9 * t.elapsed:
        return Check(
            "throughput",
            title,
            "warning",
            f"The proxy held the whole test download before passing it on ({shown} overall). Video still "
            "plays, but live TV can stall while the proxy waits to fill its buffer.",
            "Turn buffering off for StreamHub (nginx: proxy_buffering off; in Nginx Proxy Manager, under Advanced).",
        )
    if t.timed_out or rate is None or rate < FULL_QUALITY_MBPS:
        return Check(
            "throughput",
            title,
            "warning",
            f"The test download came back through the public address at {shown}. Remote players may have to step "
            "down to a lower quality. StreamHub puts no cap on it: this is usually your home connection's upload "
            "speed.",
            "Nothing to change in StreamHub. A faster upload, or a direct address (Settings, direct addresses) for "
            "devices that can use one, helps.",
        )
    return Check(
        "throughput",
        title,
        "ok",
        f"The test download came back through the public address at {shown}, with nothing capping it: remote "
        "players get full quality up to that rate (your home upload speed is the limit).",
    )


def overlay_check(home_networks: str) -> Check:
    title = "Tailscale and other overlay networks"
    try:
        networks = parse_networks(home_networks or DEFAULT_HOME_NETWORKS)
    except ValueError:
        networks = parse_networks(DEFAULT_HOME_NETWORKS)
    included = any(isinstance(n, ipaddress.IPv4Network) and OVERLAY.subnet_of(n) for n in networks)
    if included:
        return Check(
            "overlay",
            title,
            "ok",
            "100.64.0.0/10 counts as home: devices on your tailnet (Tailscale, Headscale, NetBird) use the hub as if "
            "they were at home, with no proxy needed.",
            "If tailnet devices should count as remote, remove 100.64.0.0/10 from home networks.",
        )
    return Check(
        "overlay",
        title,
        "ok",
        "100.64.0.0/10 is not in home networks: devices on a tailnet count as remote and need remote access.",
        "To let tailnet devices count as home, add 100.64.0.0/10 to home networks.",
    )


def _skipped(id_: str, title: str, why: str) -> Check:
    return Check(id_, title, "skipped", f"Not checked: {why}")


def _transport_error(exc: Exception) -> str:
    text = str(exc).lower()
    if isinstance(exc, httpx.TimeoutException):
        return f"did not answer within {REQUEST_TIMEOUT_S:g} s"
    if "certificate" in text or "ssl" in text or "tls" in text:
        return "has no valid HTTPS certificate for that name"
    if isinstance(exc, httpx.ConnectError):
        return "could not be connected to"
    return "could not be reached"


def ws_accept(key: str) -> str:
    return base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()


class RemoteAccessCheck:
    def __init__(
        self,
        client_factory: Callable[..., httpx.AsyncClient],
        *,
        trusted_proxies: str,
        setting: Callable[[str], Any],
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client_factory = client_factory
        self._trusted_proxies = trusted_proxies
        self._setting = setting
        self._clock = clock
        self._probe: _Probe | None = None
        self._running = False

    # ------------------------------------------------------------ the probe side
    def _live(self, nonce: str) -> _Probe | None:
        probe = self._probe
        if probe is None or self._clock() > probe.expires:
            return None
        return probe if hmac.compare_digest(probe.nonce.encode(), nonce.encode()) else None

    def arrived(self, nonce: str, arrival: Arrival) -> bool:
        """A probe request reached the hub. False: no check is waiting for this nonce."""
        probe = self._live(nonce)
        if probe is None:
            return False
        if probe.arrival is None:
            probe.arrival = arrival
        return True

    def socket_arrived(self, nonce: str) -> bool:
        probe = self._live(nonce)
        if probe is None:
            return False
        probe.ws = True
        return True

    def take_payload(self, nonce: str) -> bool:
        """The test download is served once per check."""
        probe = self._live(nonce)
        if probe is None or probe.payload:
            return False
        probe.payload = True
        return True

    def begin(self) -> str:
        """A new one-time nonce for this check's probes; any earlier one stops answering."""
        self._probe = _Probe(secrets.token_urlsafe(24), self._clock() + PROBE_TTL_S)
        return self._probe.nonce

    def end(self) -> None:
        self._probe = None

    # ------------------------------------------------------------ the asking side
    async def run(self, detected: str | None) -> dict[str, Any]:
        if self._running:
            raise Conflict("A remote access check is already running.", code="check_running")
        self._running = True
        try:
            return (await self._run(detected)).as_dict()
        finally:
            self._running = False
            self.end()

    async def _run(self, detected: str | None) -> Report:
        home_networks = str(self._setting("home_networks") or DEFAULT_HOME_NETWORKS)
        url = self._setting("public_url") or None
        detected = looks_public(detected, home_networks)
        report = Report(public_url=url, detected_url=detected, mbps=None)
        report.checks.append(address_check(url, detected, home_networks))
        if url is None:
            why = "no public address is set."
            report.checks += [
                _skipped("reachable", "Reachable through the public address", why),
                _skipped("client_address", "Real client addresses", why),
                _skipped("https", "HTTPS seen by the hub", why),
                trusted_list_check(self._trusted_proxies, None),
                _skipped("websocket", "Watch rooms (WebSockets)", why),
                _skipped("throughput", "Full-quality video", why),
                overlay_check(home_networks),
            ]
            return report
        nonce = self.begin()
        async with self._client_factory(timeout=REQUEST_TIMEOUT_S) as client:
            reachable = await self._reachable(client, url, nonce, home_networks)
            report.checks.append(reachable)
            arrival = self._probe.arrival if self._probe is not None else None
            if reachable.status == "problem" or arrival is None:
                why = "the hub could not reach itself through the public address."
                report.checks += [
                    _skipped("client_address", "Real client addresses", why),
                    _skipped("https", "HTTPS seen by the hub", why),
                    trusted_list_check(self._trusted_proxies, None),
                    _skipped("websocket", "Watch rooms (WebSockets)", why),
                    _skipped("throughput", "Full-quality video", why),
                    overlay_check(home_networks),
                ]
                return report
            report.checks.append(client_address_check(arrival, home_networks))
            report.checks.append(https_check(url, arrival))
            report.checks.append(trusted_list_check(self._trusted_proxies, arrival.peer))
            report.checks.append(await self._websocket(client, url, nonce))
            throughput = await self._throughput(client, url, nonce)
            report.mbps = mbps(throughput.received, throughput.elapsed) if throughput.error is None else None
            report.checks.append(throughput_check(throughput))
        report.checks.append(overlay_check(home_networks))
        return report

    async def _reachable(self, client: httpx.AsyncClient, url: str, nonce: str, home_networks: str) -> Check:
        title = "Reachable through the public address"
        started = self._clock()
        try:
            health = await client.get(f"{url}/api/v1/health", follow_redirects=False, timeout=REQUEST_TIMEOUT_S)
        except httpx.HTTPError as exc:
            return Check(
                "reachable",
                title,
                "problem",
                f"{url} {_transport_error(exc)}.",
                "Check that the proxy or tunnel is running and that its public name points at it. If the hub can't "
                "resolve its own public name, open the address on a phone with Wi-Fi off instead.",
            )
        elapsed_ms = round((self._clock() - started) * 1000)
        if health.is_redirect:
            where = urlsplit(health.headers.get("location", "")).netloc or "another address"
            return Check(
                "reachable",
                title,
                "problem",
                f"{url} answers with a redirect to {where} instead of the hub.",
                "Enter the address it redirects to (often the https:// one), or forward this one to the hub.",
            )
        body: Any = None
        if health.status_code == 200:
            try:
                body = health.json()
            except ValueError:
                body = None
        if health.status_code != 200 or not (isinstance(body, dict) and "version" in body and "status" in body):
            fixes = {
                502: "The proxy is up but cannot reach the hub: check the address and port it forwards to (8787).",
                504: "The proxy is up but the hub did not answer it in time: check the address and port it forwards "
                "to (8787).",
                404: "The proxy does not send this address to StreamHub: check its host name and path rules.",
                401: "Something in front of the hub asks for a sign-in (for example Cloudflare Access): let "
                "/api/v1 through, StreamHub signs people in itself.",
                403: "Something in front of the hub refuses it (an access rule, or bot protection): let /api/v1 "
                "through to the hub.",
            }
            return Check(
                "reachable",
                title,
                "problem",
                f"{url} answered {health.status_code}, not with StreamHub's health check."
                if health.status_code != 200
                else f"Something other than StreamHub answers at {url}.",
                fixes.get(health.status_code, "Make sure the proxy forwards this address to the hub's port 8787."),
            )
        try:
            await client.get(
                f"{url}/api/v1/remote_access/probe/{nonce}", follow_redirects=False, timeout=REQUEST_TIMEOUT_S
            )
        except httpx.HTTPError:
            pass  # what matters is whether it arrived
        if self._probe is None or self._probe.arrival is None:
            return Check(
                "reachable",
                title,
                "problem",
                f"A StreamHub answers at {url}, but not this one.",
                "Point the proxy or tunnel at this hub.",
            )
        note = outside_note(url, self._probe.arrival, home_networks)
        if note is not None:
            return Check("reachable", title, "warning", f"The hub reached itself at {url} ({elapsed_ms} ms). {note}")
        return Check("reachable", title, "ok", f"The hub reached itself at {url} ({elapsed_ms} ms round trip).")

    async def _websocket(self, client: httpx.AsyncClient, url: str, nonce: str) -> Check:
        key = base64.b64encode(secrets.token_bytes(16)).decode()
        headers = {
            "Connection": "Upgrade",
            "Upgrade": "websocket",
            "Sec-WebSocket-Version": "13",
            "Sec-WebSocket-Key": key,
        }
        status: int | None = None
        accepted = False
        error: str | None = None
        try:
            async with client.stream(
                "GET",
                f"{url}/api/v1/remote_access/probe/{nonce}/ws",
                headers=headers,
                follow_redirects=False,
                timeout=REQUEST_TIMEOUT_S,
            ) as resp:
                status = resp.status_code
                accepted = resp.headers.get("sec-websocket-accept") == ws_accept(key)
        except httpx.HTTPError as exc:
            error = _transport_error(exc)
        arrived = self._probe is not None and self._probe.ws
        return websocket_check(status, accepted, arrived, error)

    async def _throughput(self, client: httpx.AsyncClient, url: str, nonce: str) -> _Throughput:
        started = self._clock()
        received = 0
        first_byte = 0.0
        status = 0
        timed_out = False
        try:
            async with asyncio.timeout(PAYLOAD_DEADLINE_S):
                async with client.stream(
                    "GET",
                    f"{url}/api/v1/remote_access/probe/{nonce}/payload",
                    follow_redirects=False,
                    timeout=httpx.Timeout(10.0, connect=REQUEST_TIMEOUT_S),
                ) as resp:
                    status = resp.status_code
                    if status == 200:
                        async for chunk in resp.aiter_bytes():
                            if not received and chunk:
                                first_byte = self._clock() - started
                            received += len(chunk)
        except TimeoutError:
            timed_out = True
        except httpx.HTTPError as exc:
            if not received:
                return _Throughput(status, 0, self._clock() - started, 0.0, False, _transport_error(exc))
        return _Throughput(status, received, self._clock() - started, first_byte, timed_out)
