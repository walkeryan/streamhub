"""A reverse proxy can be trusted by name in FORWARDED_ALLOW_IPS: its address is looked up, and
looked up again when it moves, so a container that comes back at a new address is still believed."""

from __future__ import annotations

import asyncio
import ipaddress
from typing import Any

import jwt
import pytest
import respx

from app.infra.models import AuthSession
from app.infra.settings import AppSettings
from app.services import named_proxies
from app.services.named_proxies import (
    ASK_EVERY_S,
    KNOWN_FOR_S,
    NamedProxies,
    NamedProxyMiddleware,
    proxy_names,
)
from tests.conftest import Api
from tests.people import member
from tests.plex_identity import mock_plex
from tests.test_forwarded_host import SPOOF, forward_url
from tests.test_remote_access import denied, from_address, get

HOME, AWAY = "192.168.1.20", "203.0.113.9"
TUNNEL, MOVED = "172.29.0.2", "172.29.0.7"  # private addresses, so "home" unless the proxy is known for one


class Dns:
    """What a resolver would say: a list of addresses for a name, an error, or nothing for a long time."""

    def __init__(self, **names: Any) -> None:
        self.names: dict[str, Any] = names
        self.asked: list[str] = []

    async def __call__(self, name: str) -> list[str]:
        self.asked.append(name)
        answer = self.names.get(name, OSError("no such name"))
        if answer == "silent":
            await asyncio.sleep(3600)
        if isinstance(answer, Exception):
            raise answer
        return list(answer)


class Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


def address(value: str) -> Any:
    return ipaddress.ip_address(value)


def test_which_entries_are_names() -> None:
    assert proxy_names("127.0.0.1, arya-tunnel ,172.18.0.0/16,::1") == ("arya-tunnel",)
    assert proxy_names("cloudflared, proxy.internal,my_proxy, cloudflared, 3proxy") == (
        "cloudflared",
        "proxy.internal",
        "my_proxy",
        "3proxy",
    )
    # Not names: nothing, numbers a resolver would read as an address, paths, and whatever is not a host name.
    for spec in ("", " , ", "127.0.0.1", "1234", "10.0.0.300", "172.18.0.0/40", "/run/hub.sock", "-x", "a b", "a/b"):
        assert proxy_names(spec) == (), spec
    # "*" already believes everyone: there is nothing left to look up.
    assert proxy_names("*, tunnel") == ()


async def test_a_name_is_looked_up_and_the_answer_kept() -> None:
    dns, clock = Dns(tunnel=[TUNNEL, f"{TUNNEL}", "fd00::2%eth0", "nonsense"]), Clock()
    proxies = NamedProxies("127.0.0.1,tunnel,172.18.0.0/16", lookup=dns, clock=clock)
    assert proxies.names == ("tunnel",) and [str(n) for n in proxies.networks] == ["127.0.0.1/32", "172.18.0.0/16"]
    assert await proxies.addresses(address(TUNNEL)) == {address(TUNNEL), address("fd00::2")}
    # From the proxy itself, the answer stands for a while; then the name is asked about again.
    clock.now += KNOWN_FOR_S - 1
    await proxies.addresses(address(TUNNEL))
    assert dns.asked == ["tunnel"]
    clock.now += 1
    await proxies.addresses(address(TUNNEL))
    assert dns.asked == ["tunnel", "tunnel"]


async def test_a_proxy_that_moved_is_found_at_its_new_address() -> None:
    dns, clock = Dns(tunnel=[TUNNEL]), Clock()
    proxies = NamedProxies("tunnel", lookup=dns, clock=clock)
    assert await proxies.addresses(address(TUNNEL)) == {address(TUNNEL)}
    dns.names["tunnel"] = [MOVED]
    # A peer that is no known proxy may be one that moved: the name is asked about again, but not for every request.
    assert await proxies.addresses(address(MOVED)) == {address(TUNNEL)}
    clock.now += ASK_EVERY_S
    assert await proxies.addresses(address(MOVED)) == {address(MOVED)}
    assert len(dns.asked) == 2
    # The address it left is nobody's.
    assert address(TUNNEL) not in await proxies.addresses(address(TUNNEL))


async def test_a_name_without_an_answer_trusts_nobody(caplog: pytest.LogCaptureFixture) -> None:
    dns, clock = Dns(tunnel=[TUNNEL]), Clock()
    proxies = NamedProxies("tunnel, gone, bad..name", lookup=dns, clock=clock)
    with caplog.at_level("INFO"):
        assert await proxies.addresses(address(TUNNEL)) == {address(TUNNEL)}
    said = [r.getMessage() for r in caplog.records]
    assert sum("tunnel is at 172.29.0.2" in line for line in said) == 1
    assert sum("has no address" in line for line in said) == 2
    # The container is gone: so is the trust in its address, as soon as the name is asked about again.
    del dns.names["tunnel"]
    dns.names["bad..name"] = UnicodeError("label empty or too long")
    clock.now += KNOWN_FOR_S
    caplog.clear()
    with caplog.at_level("INFO"):
        assert await proxies.addresses(address(TUNNEL)) == frozenset()
        clock.now += ASK_EVERY_S
        assert await proxies.addresses(address(TUNNEL)) == frozenset()
    # Said once, when it changed, not every time it is asked.
    assert [r.getMessage() for r in caplog.records if "tunnel" in r.getMessage()] == [
        "Trusted proxy tunnel (FORWARDED_ALLOW_IPS) has no address: nothing is believed from it"
    ]


async def test_a_resolver_that_does_not_answer_is_left_alone_for_a_while(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(named_proxies, "LOOKUP_TIMEOUT_S", 0.01)
    dns, clock = Dns(tunnel="silent"), Clock()
    proxies = NamedProxies("tunnel", lookup=dns, clock=clock)
    assert await proxies.addresses(address(AWAY)) == frozenset()
    clock.now += ASK_EVERY_S
    assert await proxies.addresses(address(AWAY)) == frozenset() and len(dns.asked) == 1
    dns.names["tunnel"] = [TUNNEL]
    clock.now += KNOWN_FOR_S
    assert await proxies.addresses(address(TUNNEL)) == {address(TUNNEL)}
    # Silence is not "it moved": the proxy is still believed at the address it was last known to have.
    dns.names["tunnel"] = "silent"
    clock.now += KNOWN_FOR_S
    assert await proxies.addresses(address(TUNNEL)) == {address(TUNNEL)} and len(dns.asked) == 3
    # An answer that there is no such name ends that.
    del dns.names["tunnel"]
    clock.now += KNOWN_FOR_S
    assert await proxies.addresses(address(TUNNEL)) == frozenset()


async def test_many_requests_at_once_ask_once() -> None:
    dns = Dns(tunnel=[TUNNEL])
    proxies = NamedProxies("tunnel", lookup=dns, clock=Clock())
    answers = await asyncio.gather(*(proxies.addresses(address(TUNNEL)) for _ in range(20)))
    assert all(answer == {address(TUNNEL)} for answer in answers) and dns.asked == ["tunnel"]


# ---------------------------------------------------------------- the middleware
async def seen(
    proxies: NamedProxies, peer: tuple[str, int] | None, kind: str = "http", **headers: str
) -> dict[str, Any]:
    """The scope the app behind the middleware is called with."""
    got: dict[str, Any] = {}

    async def app(scope: Any, receive: Any, send: Any) -> None:
        got.update(scope)

    scope = {
        "type": kind,
        "scheme": "ws" if kind == "websocket" else "http",
        "client": peer,
        "headers": [(k.replace("_", "-").encode(), v.encode()) for k, v in headers.items()],
    }
    await NamedProxyMiddleware(app, proxies)(scope, None, None)  # type: ignore[arg-type]
    return got


async def test_the_client_a_named_proxy_forwarded_for_takes_its_place() -> None:
    proxies = NamedProxies("127.0.0.1,172.18.0.0/16,tunnel", lookup=Dns(tunnel=[TUNNEL]), clock=Clock())
    got = await seen(proxies, (TUNNEL, 51234), x_forwarded_for=AWAY, x_forwarded_proto="https")
    assert got["client"] == (AWAY, 0) and got["scheme"] == "https"
    # The proxy appended the last hop; what the client wrote before it is not read. Listed proxies are stepped over.
    got = await seen(proxies, (TUNNEL, 51234), x_forwarded_for=f"{HOME}, {AWAY}")
    assert got["client"] == (AWAY, 0) and got["scheme"] == "http"
    got = await seen(proxies, (TUNNEL, 51234), x_forwarded_for=f"{HOME}, {AWAY}, 172.18.0.3, {TUNNEL}")
    assert got["client"] == (AWAY, 0)
    # A socket says wss, whichever way the proxy spelled it.
    for proto in ("https", "wss"):
        got = await seen(proxies, (TUNNEL, 51234), "websocket", x_forwarded_for=HOME, x_forwarded_proto=proto)
        assert got["client"] == (HOME, 0) and got["scheme"] == "wss"
    got = await seen(proxies, (TUNNEL, 51234), x_forwarded_for=AWAY, x_forwarded_proto="gopher")
    assert got["client"] == (AWAY, 0) and got["scheme"] == "http"
    # A listed address in front of the named proxy: uvicorn stopped at the proxy's address, and the walk goes on.
    got = await seen(proxies, (TUNNEL, 0), x_forwarded_for=f"{AWAY}, {TUNNEL}", x_forwarded_proto="https")
    assert got["client"] == (AWAY, 0)


async def test_nobody_else_is_believed_and_nothing_is_guessed() -> None:
    dns = Dns(tunnel=[TUNNEL])
    proxies = NamedProxies("tunnel", lookup=dns, clock=Clock())
    # Another container on the same network, a device at home, a stranger: their headers change nothing.
    for peer in ("172.29.0.9", HOME, AWAY):
        got = await seen(proxies, (peer, 40000), x_forwarded_for=HOME, x_forwarded_proto="https")
        assert got["client"] == (peer, 40000) and got["scheme"] == "http", peer
    # From the proxy, without a client that can be named, the request is left as it came.
    for headers in (
        {},
        {"x_forwarded_for": " , "},
        {"x_forwarded_for": f"{HOME}, garbage"},
        {"cf_connecting_ip": HOME},
    ):
        got = await seen(proxies, (TUNNEL, 40000), x_forwarded_proto="https", **headers)
        assert got["client"] == (TUNNEL, 40000) and got["scheme"] == "http", headers
    # A peer without an address (a test client, a unix socket) and a server's own lifespan are passed through.
    assert (await seen(proxies, ("testclient", 50000), x_forwarded_for=HOME))["client"] == ("testclient", 50000)
    assert (await seen(proxies, None, x_forwarded_for=HOME))["client"] is None
    assert (await seen(proxies, (TUNNEL, 40000), "lifespan", x_forwarded_for=HOME))["client"] == (TUNNEL, 40000)
    # A request that forwards for nobody asks about no name, and with no names in the list nothing ever does.
    quiet = Dns(tunnel=[TUNNEL])
    for headers in ({}, {"cf_connecting_ip": HOME}, {"x_forwarded_proto": "https"}):
        await seen(NamedProxies("tunnel", lookup=quiet, clock=Clock()), (HOME, 40000), **headers)
    plain = NamedProxies("127.0.0.1,172.18.0.0/16", lookup=quiet, clock=Clock())
    assert (await seen(plain, (TUNNEL, 40000), x_forwarded_for=HOME))["client"] == (TUNNEL, 40000)
    assert quiet.asked == []


# ---------------------------------------------------------------- over HTTP
@pytest.fixture
def dns(monkeypatch: pytest.MonkeyPatch) -> Dns:
    answers = Dns(tunnel=[TUNNEL])
    monkeypatch.setattr(named_proxies, "dns_lookup", answers)
    return answers


@pytest.fixture
def settings(settings: AppSettings, dns: Dns) -> AppSettings:  # dns first: the app never asks a real resolver
    return settings.model_copy(update={"forwarded_allow_ips": "127.0.0.1, tunnel"})


def named(api: Api) -> NamedProxies:
    app = api.client._transport.app  # type: ignore[attr-defined]
    proxies: NamedProxies = next(m.kwargs["proxies"] for m in app.user_middleware if m.cls is NamedProxyMiddleware)
    return proxies


async def test_behind_a_proxy_trusted_by_name_home_and_away_are_told_apart(api: Api, dns: Dns) -> None:
    clock = named(api)._clock = Clock()
    kid = await member(api, "kid", "Kid")
    assert (await get(api, kid, TUNNEL, forwarded=HOME)).status_code == 200
    assert denied(await get(api, kid, TUNNEL, forwarded=AWAY))
    assert denied(await get(api, kid, TUNNEL, forwarded=f"{HOME}, {AWAY}"))
    # Another container on that network is not the proxy, whatever it writes.
    assert denied(await get(api, kid, "172.29.0.9", forwarded=HOME))
    # Docker restarts and hands the proxy a new address. Its old one means nothing from then on.
    dns.names["tunnel"] = [MOVED]
    clock.now += ASK_EVERY_S
    assert (await get(api, kid, MOVED, forwarded=HOME)).status_code == 200
    assert denied(await get(api, kid, MOVED, forwarded=AWAY))
    assert denied(await get(api, kid, TUNNEL, forwarded=HOME))
    # A session records where the client is, not where the proxy is.
    made = await api.put("/auth/password", json={"username": "boss", "new_password": "a long enough phrase"})
    assert made.status_code == 204, made.text
    async with from_address(api, MOVED) as client:
        r = await client.post(
            "/api/v1/auth/password",
            json={"username": "boss", "password": "a long enough phrase"},
            headers={"X-Forwarded-For": f"{HOME}, {AWAY}"},
        )
    assert r.status_code == 200, r.text
    sid = jwt.decode(r.json()["access_token"], options={"verify_signature": False})["sid"]
    async with api.c.db.session() as s:
        row = await s.get(AuthSession, sid)
    assert row is not None and row.ip == AWAY


@respx.mock
async def test_a_proxy_trusted_by_name_says_what_the_server_is_called(api: Api, dns: Dns) -> None:
    mock_plex()
    url, cookie = await forward_url(api, TUNNEL, {**SPOOF, "X-Forwarded-For": AWAY})
    assert url.startswith("https://evil.example.test/x/?plex=")
    assert cookie.startswith("__Host-sh-plex-state=") and "Secure" in cookie
    # Not from its neighbour, and not once the name stops answering.
    url, cookie = await forward_url(api, "172.29.0.9", {**SPOOF, "X-Forwarded-For": AWAY})
    assert url.startswith("http://hub.test/?plex=") and "Secure" not in cookie
    del dns.names["tunnel"]
    named(api)._asked = None
    url, _ = await forward_url(api, TUNNEL, {**SPOOF, "X-Forwarded-For": AWAY})
    assert url.startswith("http://hub.test/?plex=")
