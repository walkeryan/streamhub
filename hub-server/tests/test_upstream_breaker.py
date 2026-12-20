"""A host that keeps failing is skipped for a while, so one dead source can't slow every page."""

from __future__ import annotations

import asyncio
import logging
from typing import Any

import httpx
import pytest

from app.infra.breaker import Breakers, CircuitOpen, host_key
from app.infra.http import Outbound, _Borrowed, make_client, request_with_retry

DEAD = "http://10.0.0.9:32400/library/sections"
UP = "http://10.0.0.5:8096/Items"


class Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


class Upstream:
    """A fake network: each host answers with the next thing in its script (an exception is raised)."""

    def __init__(self, **answers: Any) -> None:
        self.answers = answers
        self.calls: list[str] = []

    def handler(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request.url.host)
        answer = self.answers.get(request.url.host.replace(".", "_"), httpx.Response(200, json={}))
        if callable(answer) and not isinstance(answer, httpx.Response):
            answer = answer()
        if isinstance(answer, Exception):
            raise answer
        return answer


def client(net: Upstream, breakers: Breakers) -> httpx.AsyncClient:
    return make_client(5.0, breakers=breakers, transport=httpx.MockTransport(net.handler))


def refused() -> Exception:
    return httpx.ConnectError("connection refused")


async def test_a_host_is_skipped_after_three_failures_in_a_row(caplog: pytest.LogCaptureFixture) -> None:
    clock = Clock()
    breakers = Breakers(clock=clock)
    net = Upstream(**{"10_0_0_9": refused})
    caplog.set_level(logging.WARNING)
    async with client(net, breakers) as http:
        for _ in range(3):
            with pytest.raises(httpx.ConnectError) as err:
                await http.get(DEAD)
            assert not isinstance(err.value, CircuitOpen)
        # Now it fails at once, without touching the network.
        with pytest.raises(CircuitOpen):
            await http.get(DEAD)
        assert len(net.calls) == 3
        # Other hosts are unaffected.
        assert (await http.get(UP)).status_code == 200
    assert "skipping it for a while" in caplog.text
    stats = {s["host"]: s for s in breakers.stats()}
    assert stats["http://10.0.0.9:32400"]["open"] is True
    assert stats["http://10.0.0.9:32400"]["skipped"] == 1


async def test_an_answer_resets_the_count() -> None:
    clock = Clock()
    breakers = Breakers(clock=clock)
    script = iter([refused(), refused(), httpx.Response(404), refused(), refused()])
    net = Upstream(**{"10_0_0_9": lambda: next(script)})
    async with client(net, breakers) as http:
        for _ in range(2):
            with pytest.raises(httpx.ConnectError):
                await http.get(DEAD)
        # A 404 says the host is up, so the count starts again.
        assert (await http.get(DEAD)).status_code == 404
        for _ in range(2):
            with pytest.raises(httpx.ConnectError) as err:
                await http.get(DEAD)
            assert not isinstance(err.value, CircuitOpen)
    assert len(net.calls) == 5


async def test_gateway_errors_count_but_503_does_not() -> None:
    breakers = Breakers(clock=Clock())
    net = Upstream(**{"10_0_0_9": httpx.Response(504), "10_0_0_5": httpx.Response(503)})
    async with client(net, breakers) as http:
        for _ in range(3):
            assert (await http.get(DEAD)).status_code == 504
        with pytest.raises(CircuitOpen):
            await http.get(DEAD)
        # An IPTV panel says 503 when one account is over its limit: that host stays in use.
        for _ in range(5):
            assert (await http.get(UP)).status_code == 503


async def test_after_the_cooldown_one_request_tests_the_host() -> None:
    clock = Clock()
    breakers = Breakers(clock=clock)
    state = {"up": False}
    net = Upstream(**{"10_0_0_9": lambda: httpx.Response(200) if state["up"] else refused()})
    async with client(net, breakers) as http:
        for _ in range(3):
            with pytest.raises(httpx.ConnectError):
                await http.get(DEAD)
        # The test request still fails: the next wait is twice as long.
        clock.now += 30
        with pytest.raises(httpx.ConnectError) as err:
            await http.get(DEAD)
        assert not isinstance(err.value, CircuitOpen)
        clock.now += 59
        with pytest.raises(CircuitOpen):
            await http.get(DEAD)
        # Back up: the test request goes through and the host is in use again.
        state["up"] = True
        clock.now += 2
        assert (await http.get(DEAD)).status_code == 200
        assert (await http.get(DEAD)).status_code == 200
    assert breakers.stats() == []


async def test_the_cooldown_stops_growing_at_five_minutes() -> None:
    clock = Clock()
    breakers = Breakers(clock=clock)
    key = host_key(httpx.URL(DEAD))
    for _ in range(3):
        breakers.failed(key, "ConnectError")
    for _ in range(10):
        clock.now += 1000
        assert breakers.before(key) is True
        breakers.failed(key, "ConnectError")
    assert breakers.stats()[0]["retry_in_s"] == 300.0


async def test_a_cancelled_test_request_lets_the_next_one_test() -> None:
    clock = Clock()
    breakers = Breakers(clock=clock)
    key = host_key(httpx.URL(DEAD))
    for _ in range(3):
        breakers.failed(key, "ConnectError")
    clock.now += 31
    hang = asyncio.Event()

    async def slow(request: httpx.Request) -> httpx.Response:
        await hang.wait()
        return httpx.Response(200)

    async with make_client(5.0, breakers=breakers, transport=httpx.MockTransport(slow)) as http:
        task = asyncio.create_task(http.get(DEAD))
        await asyncio.sleep(0.01)
        # While the test request is out, everyone else is still skipped.
        with pytest.raises(CircuitOpen):
            await http.get(DEAD)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        hang.set()
        assert (await http.get(DEAD)).status_code == 200


async def test_retries_stop_once_the_host_is_skipped() -> None:
    breakers = Breakers(clock=Clock())
    net = Upstream(**{"10_0_0_9": refused})
    async with client(net, breakers) as http:
        with pytest.raises(CircuitOpen):
            await request_with_retry(http, "GET", DEAD, retries=5, backoff=0.0)
        # Three real tries open the breaker; the rest end at once instead of each backing off.
        assert len(net.calls) == 3
        with pytest.raises(CircuitOpen):
            await request_with_retry(http, "GET", DEAD, retries=5, backoff=10.0)
        assert len(net.calls) == 3


async def test_clients_share_one_pool_that_outlives_them(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        monkeypatch.delenv(name, raising=False)
    outbound = Outbound()
    first = outbound.client(timeout=5.0)
    second = outbound.client(headers={"Accept": "application/json"})
    pools = {id(c._transport._pool) for c in (first, second) if isinstance(c._transport, _Borrowed)}  # type: ignore[attr-defined]
    assert len(pools) == 1
    await first.aclose()
    assert not second.is_closed
    # A client that changes how connections are made gets its own.
    own = outbound.client(verify=False)
    assert not isinstance(own._transport, _Borrowed)
    await own.aclose()
    await second.aclose()
    await outbound.aclose()


async def test_a_proxy_in_the_environment_keeps_per_client_pools(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("HTTPS_PROXY", "http://proxy.lan:3128")
    outbound = Outbound()
    http = outbound.client()
    assert not isinstance(http._transport, _Borrowed)
    await http.aclose()
    await outbound.aclose()
