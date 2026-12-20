"""The event-loop lag monitor, and big provider replies decoded off the loop."""

from __future__ import annotations

import asyncio
import json
import time
from typing import Any

import httpx

from app.infra import http as http_mod
from app.infra.loop_lag import LoopLagMonitor, where
from tests.conftest import Api


class Clock:
    def __init__(self) -> None:
        self.t = 100.0

    def __call__(self) -> float:
        return self.t


def test_stats_cover_the_recent_window_and_the_whole_run() -> None:
    m = LoopLagMonitor(window=3)
    for lag in (0.9, 0.01, 0.02, 0.03):
        m.record(lag)
    stats = m.stats()
    assert stats["recent_max_ms"] == 30.0
    assert stats["max_ms"] == 900.0
    assert stats["stalls"] == 0 and stats["last_stall"] is None


def test_a_stall_is_logged_once_with_where_the_loop_was(caplog: Any) -> None:
    clock = Clock()
    m = LoopLagMonitor(stall_s=1.0, clock=clock)
    m._loop_thread = 7
    m._beat = clock.t

    def busy_frame() -> Any:
        import sys

        return sys._getframe()

    frame = busy_frame()
    clock.t += 0.5
    m.check(lambda: {7: frame})
    assert m.stalls == 0
    clock.t += 1.0
    with caplog.at_level("WARNING", logger="app.infra.loop_lag"):
        m.check(lambda: {7: frame})
        m.check(lambda: {7: frame})
    assert m.stalls == 1
    assert m.last_stall is not None and "busy_frame" in m.last_stall["where"]
    assert sum("event loop blocked" in r.message for r in caplog.records) == 1
    m._beat = clock.t  # the loop ticks again
    m.check(lambda: {7: frame})
    clock.t += 2.0
    m.check(lambda: {7: frame})
    assert m.stalls == 2


def test_where_prefers_app_frames() -> None:
    def inner() -> Any:
        import sys

        return sys._getframe()

    text = where(inner())
    assert text.startswith("test_loop_lag.py:") and "inner" in text


async def test_a_real_blocking_call_is_caught() -> None:
    m = LoopLagMonitor(interval=0.02, stall_s=0.15)
    m.start()
    try:
        await asyncio.sleep(0.05)
        time.sleep(0.4)  # noqa: ASYNC251 - the kind of call this exists to find
        await asyncio.sleep(0.05)
        stats = m.stats()
    finally:
        await m.shutdown()
    assert stats["running"] is True
    assert stats["stalls"] == 1
    assert stats["max_ms"] >= 300
    assert "test_a_real_blocking_call_is_caught" in stats["last_stall"]["where"]
    assert m.stats()["running"] is False


async def test_large_json_is_decoded_in_a_thread(monkeypatch: Any) -> None:
    calls: list[Any] = []
    real = asyncio.to_thread

    async def spy(fn: Any, *a: Any) -> Any:
        calls.append(fn)
        return await real(fn, *a)

    monkeypatch.setattr(http_mod.asyncio, "to_thread", spy)
    small = httpx.Response(200, json={"a": 1})
    assert await http_mod.json_body(small) == {"a": 1}
    assert calls == []
    rows = [{"stream_id": i, "name": f"Channel {i}"} for i in range(20_000)]
    big = httpx.Response(200, content=json.dumps(rows).encode())
    assert len(big.content) > http_mod.JSON_IN_THREAD_BYTES
    assert await http_mod.json_body(big) == rows
    assert calls == [json.loads]


async def test_json_body_still_raises_value_error_on_garbage() -> None:
    for body in (b"<html>nope</html>", b"<" * (http_mod.JSON_IN_THREAD_BYTES + 1)):
        try:
            await http_mod.json_body(httpx.Response(200, content=body))
        except ValueError:
            continue
        raise AssertionError("expected ValueError")


async def test_admin_can_read_the_loop_figures(api: Api) -> None:
    r = await api.get("/system/loop")
    assert r.status_code == 200, r.text
    assert set(r.json()) >= {"running", "recent_max_ms", "recent_p99_ms", "max_ms", "stalls", "last_stall"}
