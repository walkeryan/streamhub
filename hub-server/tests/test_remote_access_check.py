"""The remote-access check: the hub asks itself, through its public address, what a remote player depends on.

The reverse proxy is played by a respx route that sends the hub's own requests back into the app from
the proxy's address, with the headers a proxy adds, so each probe really arrives at the probe route and
the check's nonce makes the round trip.
"""

from __future__ import annotations

from typing import Any

import httpx
import pytest
import respx
from httpx import ASGITransport
from starlette.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from app.container import Container
from app.infra.settings import AppSettings
from app.main import create_app
from app.services.network import DEFAULT_HOME_NETWORKS
from app.services.remote_check import (
    PAYLOAD_BYTES,
    Arrival,
    _Throughput,
    clean_public_url,
    client_address_check,
    looks_public,
    overlay_check,
    throughput_check,
    trusted_list_check,
    ws_accept,
)
from tests.conftest import Api
from tests.people import member

PUBLIC = "https://media.example.com"
CHECK = "/settings/remote_access/check"


class Proxy:
    """A reverse proxy in front of the hub: sends each request on from ``peer`` with the headers it adds.

    ``websockets``: it passes upgrades on (answered here for the hub: ASGITransport speaks plain HTTP only).
    """

    def __init__(
        self, api: Api, peer: str = "127.0.0.1", headers: dict[str, str] | None = None, websockets: bool = True
    ) -> None:
        self.api = api
        app = api.client._transport.app  # type: ignore[attr-defined]
        self.transport = ASGITransport(app=app, client=(peer, 40000))
        self.headers = {"X-Forwarded-For": "203.0.113.9", "X-Forwarded-Proto": "https"} if headers is None else headers
        self.websockets = websockets
        self.nonces: list[str] = []

    async def __call__(self, request: httpx.Request) -> httpx.Response:
        parts = request.url.path.split("/")
        if "probe" in parts:
            self.nonces.append(parts[parts.index("probe") + 1])
        if request.url.path.endswith("/ws") and self.websockets:
            if not self.api.c.remote_check.socket_arrived(self.nonces[-1]):
                return httpx.Response(403)
            key = request.headers["sec-websocket-key"]
            return httpx.Response(101, headers={"Upgrade": "websocket", "Sec-WebSocket-Accept": ws_accept(key)})
        # On to the hub over plain http, as a proxy does; the Host header still names the public address.
        request.url = request.url.copy_with(scheme="http", host="streamhub", port=8787)
        for name, value in self.headers.items():
            request.headers[name] = value
        return await self.transport.handle_async_request(request)


def statuses(report: dict[str, Any]) -> dict[str, str]:
    return {item["id"]: item["status"] for item in report["checks"]}


def check(report: dict[str, Any], id_: str) -> dict[str, Any]:
    found: dict[str, Any] = next(item for item in report["checks"] if item["id"] == id_)
    return found


async def run(api: Api, router: respx.MockRouter, proxy: Any) -> dict[str, Any]:
    router.route(host="media.example.com").mock(side_effect=proxy)
    r = await api.post(CHECK)
    assert r.status_code == 200, r.text
    report: dict[str, Any] = r.json()
    return report


# ---------------------------------------------------------------- the setting
def test_clean_public_url() -> None:
    assert clean_public_url(None) is None and clean_public_url("  ") is None
    assert clean_public_url(" HTTPS://Media.Example.com/ ") == PUBLIC
    assert clean_public_url("https://example.com:8443/streamhub/") == "https://example.com:8443/streamhub"
    assert clean_public_url("http://203.0.113.9:8787") == "http://203.0.113.9:8787"
    for bad in (
        "media.example.com",
        "ftp://media.example.com",
        "https://user:pw@media.example.com",
        "https://media.example.com/?x=1",
        "https://media.example.com/#top",
        "https://localhost",
        "https://127.0.0.1",
        "https://169.254.169.254",
        "https://[::1]",
        "https://0.0.0.0",
        "https://",
        "https://" + "a" * 260 + ".com",
    ):
        with pytest.raises(ValueError):
            clean_public_url(bad)


def test_looks_public() -> None:
    assert looks_public(PUBLIC, DEFAULT_HOME_NETWORKS) == PUBLIC
    assert looks_public("http://media.example.com", DEFAULT_HOME_NETWORKS) is None
    assert looks_public("https://192.168.1.10:8787", DEFAULT_HOME_NETWORKS) is None
    assert looks_public("https://tower:8787", DEFAULT_HOME_NETWORKS) is None
    assert looks_public(None, DEFAULT_HOME_NETWORKS) is None


async def test_public_url_is_the_administrators_setting(api: Api) -> None:
    kid = await member(api, "kid", "Kid")
    assert (await api.get("/settings")).json()["public_url"] is None
    changed = await api.patch("/settings", json={"public_url": "https://Media.Example.com/"})
    assert changed.status_code == 200 and changed.json()["public_url"] == PUBLIC
    assert (await api.patch("/settings", json={"public_url": "https://localhost"})).status_code == 400
    assert (await kid.get("/settings")).json()["public_url"] is None
    assert (await kid.req("PATCH", "/settings", json={"public_url": "https://evil.example"})).status_code == 403
    assert (await api.patch("/settings", json={"public_url": ""})).json()["public_url"] is None


# ---------------------------------------------------------------- who may run it, and what answers whom
async def test_the_check_is_the_administrators(api: Api) -> None:
    kid = await member(api, "kid", "Kid")
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock(assert_all_called=False) as router:
        outside = router.route(host="media.example.com").mock(return_value=httpx.Response(200))
        assert (await kid.post(CHECK)).status_code == 403
        assert (await api.client.post("/api/v1" + CHECK)).status_code == 401
    # Nobody but the administrator makes the hub send a request anywhere.
    assert not outside.called


async def test_probes_answer_nothing_but_a_running_checks_nonce(api: Api) -> None:
    nonce = "A" * 32
    assert (await api.client.get(f"/api/v1/remote_access/probe/{nonce}")).status_code == 404
    assert (await api.client.get(f"/api/v1/remote_access/probe/{nonce}/payload")).status_code == 404
    assert (await api.client.get("/api/v1/remote_access/probe/short")).status_code == 422
    live = api.c.remote_check.begin()
    assert (await api.client.get(f"/api/v1/remote_access/probe/{'B' * 32}")).status_code == 404
    r = await api.client.get(f"/api/v1/remote_access/probe/{live}")
    assert r.status_code == 200 and r.json() == {"seen": True} and "no-store" in r.headers["cache-control"]
    # The test download is served once a check.
    payload = await api.client.get(f"/api/v1/remote_access/probe/{live}/payload")
    assert payload.status_code == 200 and len(payload.content) == PAYLOAD_BYTES
    assert payload.headers["content-type"] == "application/octet-stream"
    assert (await api.client.get(f"/api/v1/remote_access/probe/{live}/payload")).status_code == 404
    api.c.remote_check.end()
    assert (await api.client.get(f"/api/v1/remote_access/probe/{live}")).status_code == 404


def test_the_socket_probe_takes_only_the_checks_nonce(settings: AppSettings, container: Container) -> None:
    app = create_app(settings, container=container, start_background=False)
    with TestClient(app, base_url="http://hub.test", client=("127.0.0.1", 50000)) as client:
        with pytest.raises(WebSocketDisconnect), client.websocket_connect(f"/api/v1/remote_access/probe/{'C' * 32}/ws"):
            pass
        nonce = container.remote_check.begin()
        with client.websocket_connect(f"/api/v1/remote_access/probe/{nonce}/ws") as ws:
            with pytest.raises(WebSocketDisconnect) as closed:
                ws.receive_text()
            assert closed.value.code == 1000
        assert container.remote_check.socket_arrived(nonce)


# ---------------------------------------------------------------- the whole check
async def test_without_a_public_address_it_says_so_and_offers_the_one_in_use(api: Api) -> None:
    r = await api.post(CHECK, headers={"X-Forwarded-Proto": "https", "X-Forwarded-Host": "watch.example.org"})
    report = r.json()
    assert r.status_code == 200 and report["public_url"] is None
    assert report["detected_url"] == "https://watch.example.org"
    assert "https://watch.example.org" in check(report, "public_url")["fix"]
    assert statuses(report) == {
        "public_url": "problem",
        "reachable": "skipped",
        "client_address": "skipped",
        "https": "skipped",
        "trusted_proxies": "ok",
        "websocket": "skipped",
        "throughput": "skipped",
        "overlay": "ok",
    }
    # Opened at a home address, the page in use is no public address.
    assert (await api.post(CHECK)).json()["detected_url"] is None


async def test_a_proxy_set_up_right_passes_every_check(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    proxy = Proxy(api)
    with respx.mock() as router:
        report = await run(api, router, proxy)
    assert set(statuses(report).values()) == {"ok"}, report
    assert "203.0.113.9" in check(report, "client_address")["summary"]
    assert report["public_url"] == PUBLIC and report["mbps"] > 0
    assert "Mbps" in check(report, "throughput")["summary"]
    # One nonce went out on every probe and came back; once the check is over it answers nothing.
    nonce = proxy.nonces[0]
    assert len(nonce) == 32 and set(proxy.nonces) == {nonce} and len(proxy.nonces) == 3
    assert (await api.client.get(f"/api/v1/remote_access/probe/{nonce}")).status_code == 404


async def test_a_proxy_the_hub_does_not_trust(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        report = await run(api, router, Proxy(api, peer="172.18.0.5"))
    found = check(report, "client_address")
    assert found["status"] == "problem" and "172.18.0.5" in found["summary"] and "172.18.0.5" in found["fix"]
    # Not trusted, so its word on HTTPS is not taken either.
    assert check(report, "https")["status"] == "warning"


async def test_a_proxy_that_does_not_say_whom_it_forwards_for(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        report = await run(api, router, Proxy(api, peer="172.18.0.5", headers={}))
    found = check(report, "client_address")
    assert found["status"] == "problem" and "X-Forwarded-For" in found["fix"]


async def test_a_proxy_that_does_not_say_https(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        report = await run(api, router, Proxy(api, headers={"X-Forwarded-For": "203.0.113.9"}))
    assert check(report, "client_address")["status"] == "ok"
    found = check(report, "https")
    assert found["status"] == "warning" and "X-Forwarded-Proto" in found["fix"]


async def test_a_way_back_through_home_does_not_prove_the_outside(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        proxy = Proxy(api, headers={"X-Forwarded-For": "192.168.1.20", "X-Forwarded-Proto": "https"})
        report = await run(api, router, proxy)
    found = check(report, "reachable")
    assert found["status"] == "warning" and "Wi-Fi off" in found["summary"]


async def test_a_proxy_that_drops_websocket_upgrades(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        # The upgrade reaches the hub as a plain request, which no route serves.
        report = await run(api, router, Proxy(api, websockets=False))
    found = check(report, "websocket")
    assert found["status"] == "problem" and "404" in found["summary"] and "Upgrade" in found["fix"]
    assert check(report, "throughput")["status"] == "ok"


async def test_a_test_download_cut_short(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        router.get(url__regex=r"/payload$").mock(return_value=httpx.Response(200, content=b"x" * 100_000))
        report = await run(api, router, Proxy(api))
    found = check(report, "throughput")
    assert found["status"] == "problem" and "cut short" in found["summary"]


@pytest.mark.parametrize(
    ("answer", "says"),
    [
        (httpx.Response(502), "502"),
        (httpx.Response(403), "403"),
        (httpx.Response(301, headers={"Location": "https://other.example.net/"}), "other.example.net"),
        (httpx.Response(200, text="<html>router login</html>"), "Something other than StreamHub"),
        (httpx.ConnectError("refused"), "could not be connected to"),
        (httpx.ConnectTimeout("slow"), "did not answer"),
        (httpx.ReadTimeout("silent"), "did not answer"),
    ],
)
async def test_an_address_that_does_not_reach_the_hub(api: Api, answer: Any, says: str) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        router.get(f"{PUBLIC}/api/v1/health").mock(side_effect=[answer])
        report = (await api.post(CHECK)).json()
    found = check(report, "reachable")
    assert found["status"] == "problem" and says in found["summary"] and found["fix"]
    for later in ("client_address", "https", "websocket", "throughput"):
        assert check(report, later)["status"] == "skipped"


async def test_another_streamhub_at_the_address(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    with respx.mock() as router:
        router.get(f"{PUBLIC}/api/v1/health").mock(
            return_value=httpx.Response(200, json={"status": "ok", "version": "1.0.0", "db": True})
        )
        # It answers, but this hub's nonce never arrives.
        router.get(url__regex=r"/remote_access/probe/").mock(return_value=httpx.Response(404))
        report = (await api.post(CHECK)).json()
    found = check(report, "reachable")
    assert found["status"] == "problem" and "not this one" in found["summary"]


async def test_one_check_at_a_time(api: Api) -> None:
    await api.patch("/settings", json={"public_url": PUBLIC})
    proxy = Proxy(api)
    seen: list[int] = []

    async def health(request: httpx.Request) -> httpx.Response:
        seen.append((await api.post(CHECK)).status_code)
        return await proxy(request)

    with respx.mock() as router:
        router.get(f"{PUBLIC}/api/v1/health").mock(side_effect=health)
        report = await run(api, router, proxy)
    assert seen == [409] and check(report, "reachable")["status"] == "ok"


# ---------------------------------------------------------------- the judgements on their own
def test_trusted_proxies_must_not_be_everyone() -> None:
    assert trusted_list_check("127.0.0.1,172.18.0.0/16", None).status == "ok"
    found = trusted_list_check("*", "172.18.0.5")
    assert found.status == "problem" and found.fix is not None and "172.18.0.5" in found.fix


def test_client_address_judgements() -> None:
    def arrival(**kw: Any) -> Arrival:
        base: dict[str, Any] = {"peer": "127.0.0.1", "vouched": False, "trusted": True, "forwarded": {}, "client": None}
        return Arrival(**{**base, "https": True, **kw})

    # uvicorn has already put the client in the proxy's place.
    vouched = arrival(peer="203.0.113.9", vouched=True, client="203.0.113.9")
    assert client_address_check(vouched, DEFAULT_HOME_NETWORKS).status == "ok"
    named_elsewhere = arrival(forwarded={"cf-connecting-ip": "203.0.113.9"})
    assert client_address_check(named_elsewhere, DEFAULT_HOME_NETWORKS).status == "problem"
    # Straight from outside, nothing in between: that address is the client's own.
    direct = arrival(peer="203.0.113.9", trusted=False, client="203.0.113.9")
    assert client_address_check(direct, DEFAULT_HOME_NETWORKS).status == "ok"


def test_throughput_judgements() -> None:
    whole = PAYLOAD_BYTES
    assert throughput_check(_Throughput(200, whole, 2.0, 0.1, False)).status == "ok"
    slow = throughput_check(_Throughput(200, whole, 30.0, 0.1, False))
    assert slow.status == "warning" and "no cap" in slow.summary
    assert throughput_check(_Throughput(200, 1_000_000, 20.0, 0.1, True)).status == "warning"
    buffered = throughput_check(_Throughput(200, whole, 4.0, 3.9, False))
    assert buffered.status == "warning" and buffered.fix is not None and "proxy_buffering off" in buffered.fix
    assert throughput_check(_Throughput(200, 1_000, 0.5, 0.1, False)).status == "problem"
    assert throughput_check(_Throughput(404, 0, 0.1, 0.0, False)).status == "problem"
    assert throughput_check(_Throughput(0, 0, 0.1, 0.0, False, "could not be reached")).status == "problem"


async def test_overlay_networks(api: Api) -> None:
    assert "counts as home" in overlay_check(DEFAULT_HOME_NETWORKS).summary
    assert "count as remote" in overlay_check("192.168.0.0/16").summary
    assert "counts as home" in overlay_check("100.0.0.0/8").summary
    await api.patch("/settings", json={"home_networks": "192.168.0.0/16"})
    assert "count as remote" in check((await api.post(CHECK)).json(), "overlay")["summary"]
