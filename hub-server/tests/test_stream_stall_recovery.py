"""A stream whose provider stops sending is noticed and restarted, not left frozen."""

from __future__ import annotations

import asyncio
import contextlib
import os
import time
from typing import Any

import httpx

from app.proxy import stream_proxy
from app.proxy.stream_proxy import HLS_STALL_S, UPSTREAM_READ_TIMEOUT_S, _upstream_args
from tests.test_hls_admission import harness, start  # noqa: F401 - the fixture is used by name


def age_playlist(sess: Any, seconds: float) -> None:
    playlist = sess.workdir / "index.m3u8"
    past = time.time() - seconds
    os.utime(playlist, (past, past))


async def test_a_frozen_playlist_stops_the_session_and_the_next_request_starts_a_new_one(harness: Any) -> None:  # noqa: F811
    proxy, clock, processes, _ = harness
    first = await start(proxy, "one")
    clock.now += HLS_STALL_S + 1
    first.last_access = clock.now  # someone is still watching
    age_playlist(first, HLS_STALL_S + 1)
    await proxy._sweep()
    assert first.proc.stopped and proxy.hls_running("one") is None
    assert proxy.stalls == 1
    second = await start(proxy, "one")
    assert second is not first and len(processes) == 2
    await proxy.shutdown()


async def test_a_moving_playlist_is_left_alone(harness: Any) -> None:  # noqa: F811
    proxy, clock, _, _ = harness
    sess = await start(proxy, "one")
    clock.now += HLS_STALL_S * 3
    sess.last_access = clock.now
    age_playlist(sess, 2)
    await proxy._sweep()
    assert not sess.proc.stopped and proxy.stalls == 0
    await proxy.shutdown()


async def test_a_new_session_gets_time_to_start(harness: Any) -> None:  # noqa: F811
    proxy, clock, _, _ = harness
    sess = await start(proxy, "one")
    clock.now += HLS_STALL_S / 2
    sess.last_access = clock.now
    age_playlist(sess, HLS_STALL_S * 2)
    await proxy._sweep()
    assert not sess.proc.stopped
    await proxy.shutdown()


def test_ffmpeg_reads_time_out_and_reconnect() -> None:
    args = _upstream_args("https://provider.invalid/live/1.ts", {}, live=True)
    assert args[args.index("-rw_timeout") + 1] == stream_proxy.FFMPEG_RW_TIMEOUT_US
    assert args[args.index("-reconnect_on_network_error") + 1] == "1"
    assert "-rw_timeout" not in _upstream_args("/media/film.mkv", {})


async def test_a_shared_live_upstream_reads_with_a_timeout() -> None:
    seen: list[Any] = []

    def factory(**kw: Any) -> httpx.AsyncClient:
        seen.append(kw["timeout"])
        return httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(404)), **kw)

    up = stream_proxy.SharedUpstream("k", "http://provider.invalid/live/1.ts", {}, factory, lambda _k: None)
    up.subscribe()
    await up.wait_ready(2)
    assert isinstance(seen[0], httpx.Timeout) and seen[0].read == UPSTREAM_READ_TIMEOUT_S
    assert up.failed == "upstream 404"


async def test_a_stalled_live_upstream_reconnects(monkeypatch: Any) -> None:
    monkeypatch.setattr(stream_proxy, "_backoff", lambda attempt: 0)
    calls = 0

    def answer(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        if calls == 1:
            raise httpx.ReadTimeout("no bytes", request=request)
        return httpx.Response(200, content=b"x" * 10)

    def factory(**kw: Any) -> httpx.AsyncClient:
        return httpx.AsyncClient(transport=httpx.MockTransport(answer), **kw)

    up = stream_proxy.SharedUpstream("k", "http://provider.invalid/live/1.ts", {}, factory, lambda _k: None)
    q = up.subscribe()
    first = await asyncio.wait_for(q.get(), 2)
    assert first == b"x" * 10 and calls >= 2
    assert up._task is not None
    up._task.cancel()
    with contextlib.suppress(asyncio.CancelledError):
        await up._task
