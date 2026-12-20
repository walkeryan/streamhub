"""Watch the event loop for stalls, and say what was running when one happened.

StreamHub runs one uvicorn worker, so a slow piece of code that doesn't await stops every
request and every stream at once. A small task ticks the loop every ``interval`` seconds and
records how late each tick was (the lag). A helper thread notices when the loop has gone quiet
for ``stall_s`` and logs, once per stall, where the loop thread was stuck, so the slow code can
be found and moved to a thread.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import sys
import threading
import time
import traceback
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

log = logging.getLogger(__name__)

APP_FRAMES = ("/app/", "\\app\\")


def where(frame: Any, limit: int = 6) -> str:
    """The innermost frames of a stack, preferring StreamHub's own code over libraries."""
    stack = traceback.extract_stack(frame)
    ours = [f for f in stack if any(part in f.filename for part in APP_FRAMES)]
    picked = (ours or stack)[-limit:]
    return " <- ".join(f"{f.filename.rsplit('/', 1)[-1]}:{f.lineno} {f.name}" for f in reversed(picked))


@dataclass
class LoopLagMonitor:
    interval: float = 0.25
    stall_s: float = 1.0
    window: int = 240  # ticks kept for the recent figures (one minute at the default interval)
    clock: Callable[[], float] = time.monotonic
    _lags: deque[float] = field(default_factory=deque, init=False)
    _beat: float = field(default=0.0, init=False)
    _task: asyncio.Task[None] | None = field(default=None, init=False)
    _thread: threading.Thread | None = field(default=None, init=False)
    _stop: threading.Event = field(default_factory=threading.Event, init=False)
    _loop_thread: int | None = field(default=None, init=False)
    _in_stall: bool = field(default=False, init=False)
    max_lag_s: float = field(default=0.0, init=False)
    stalls: int = field(default=0, init=False)
    last_stall: dict[str, Any] | None = field(default=None, init=False)

    def record(self, lag: float) -> None:
        self._lags.append(max(lag, 0.0))
        while len(self._lags) > self.window:
            self._lags.popleft()
        self.max_lag_s = max(self.max_lag_s, lag)

    def stats(self) -> dict[str, Any]:
        recent = sorted(self._lags)
        p99 = recent[min(len(recent) - 1, int(len(recent) * 0.99))] if recent else 0.0
        return {
            "running": self._task is not None and not self._task.done(),
            "recent_max_ms": round((recent[-1] if recent else 0.0) * 1000, 1),
            "recent_p99_ms": round(p99 * 1000, 1),
            "max_ms": round(self.max_lag_s * 1000, 1),
            "stalls": self.stalls,
            "last_stall": self.last_stall,
        }

    async def _tick(self) -> None:
        while True:
            expected = self.clock() + self.interval
            self._beat = self.clock()
            await asyncio.sleep(self.interval)
            self.record(self.clock() - expected)

    def check(self, frames: Callable[[], dict[int, Any]] = sys._current_frames) -> None:
        """One look from the helper thread: log a stall the first time the loop is quiet too long."""
        quiet = self.clock() - self._beat
        if quiet < self.stall_s:
            self._in_stall = False
            return
        if self._in_stall:
            return
        self._in_stall = True
        self.stalls += 1
        frame = frames().get(self._loop_thread or -1)
        spot = where(frame) if frame is not None else "unknown"
        self.last_stall = {"at": time.time(), "quiet_ms": round(quiet * 1000), "where": spot}
        log.warning("event loop blocked for %.1fs so far, in %s", quiet, spot)

    def _watch(self) -> None:
        while not self._stop.wait(self.interval):
            try:
                self.check()
            except Exception:  # pragma: no cover - the watcher must never take the server down
                log.exception("loop lag watcher failed")

    def start(self) -> None:
        if self._task is not None:
            return
        self._loop_thread = threading.get_ident()
        self._beat = self.clock()
        self._stop.clear()
        self._task = asyncio.get_running_loop().create_task(self._tick(), name="loop-lag")
        self._thread = threading.Thread(target=self._watch, name="loop-lag-watch", daemon=True)
        self._thread.start()

    async def shutdown(self) -> None:
        self._stop.set()
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task
            self._task = None
        if self._thread is not None:
            await asyncio.to_thread(self._thread.join, 2.0)
            self._thread = None
