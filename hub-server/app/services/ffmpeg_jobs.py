"""Running ffmpeg (and fpcalc) for background work: at the lowest CPU and disk priority, stoppable.

``Job`` holds the processes of one piece of work so that ``stop()`` (called by the stream proxy when
a viewer needs the source connection the work holds) ends them at once; whatever was waiting on them
then raises ``Stopped``. URLs and the tools' stderr are never logged.
"""

from __future__ import annotations

import asyncio
import contextlib
import os
import shutil
from typing import Any


class Stopped(Exception):
    """The work was stopped from outside (``Job.stop``): give way and try again later."""


class ToolFailed(Exception):
    """A tool exited unsuccessfully or ran past its time limit."""


def input_args(url: str, headers: dict[str, str], rw_timeout_s: float = 30.0) -> list[str]:
    """ffmpeg's options for reading ``url`` with the source's headers (before ``-i``)."""
    args: list[str] = []
    ua = next((v for k, v in headers.items() if k.lower() == "user-agent"), None)
    if ua:
        args += ["-user_agent", ua]
    other = "".join(f"{k}: {v}\r\n" for k, v in headers.items() if k.lower() != "user-agent")
    if other:
        args += ["-headers", other]
    if url.startswith("http"):
        args += ["-rw_timeout", str(int(rw_timeout_s * 1_000_000))]
    return args


def low_priority(argv: list[str]) -> list[str]:
    """``argv`` run under ``nice -n 19`` and the idle I/O class, where those tools exist."""
    prefix: list[str] = []
    if shutil.which("nice"):
        prefix += ["nice", "-n", "19"]
    if shutil.which("ionice"):
        # -t: run anyway where the I/O class cannot be set (some containers).
        prefix += ["ionice", "-c", "3", "-t"]
    return [*prefix, *argv]


class Job:
    """The processes of one piece of background work."""

    def __init__(self) -> None:
        self.stopped = False
        self._procs: list[asyncio.subprocess.Process] = []

    def stop(self) -> None:
        self.stopped = True
        for proc in self._procs:
            if proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()

    def check(self) -> None:
        if self.stopped:
            raise Stopped

    async def _spawn(self, argv: list[str], **kw: Any) -> asyncio.subprocess.Process:
        self.check()
        proc = await asyncio.create_subprocess_exec(*low_priority(argv), stderr=asyncio.subprocess.DEVNULL, **kw)
        self._procs.append(proc)
        return proc

    async def _finish(self, procs: list[asyncio.subprocess.Process], waiter: Any, timeout_s: float) -> Any:
        try:
            return await asyncio.wait_for(waiter, timeout_s)
        except BaseException:
            for proc in procs:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
            for proc in procs:
                with contextlib.suppress(Exception):
                    await asyncio.wait_for(asyncio.shield(proc.wait()), 2)
            if self.stopped:
                raise Stopped from None
            raise
        finally:
            for proc in procs:
                with contextlib.suppress(ValueError):
                    self._procs.remove(proc)

    async def run(self, argv: list[str], timeout_s: float) -> bytes:
        """``argv``'s stdout. ``ToolFailed`` on a non-zero exit or the time limit, ``Stopped`` if stopped."""
        proc = await self._spawn(argv, stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE)
        try:
            out, _ = await self._finish([proc], proc.communicate(), timeout_s)
        except TimeoutError as exc:
            raise ToolFailed("timed out") from exc
        self.check()
        if proc.returncode != 0:
            raise ToolFailed(f"exit {proc.returncode}")
        return bytes(out)

    async def pipe(self, first: list[str], second: list[str], timeout_s: float) -> bytes:
        """``first | second``: the second's stdout. Either failing is ``ToolFailed``."""
        read_end, write_end = os.pipe()
        try:
            producer = await self._spawn(first, stdin=asyncio.subprocess.DEVNULL, stdout=write_end)
            try:
                consumer = await self._spawn(second, stdin=read_end, stdout=asyncio.subprocess.PIPE)
            except BaseException:
                with contextlib.suppress(ProcessLookupError):
                    producer.kill()
                raise
        finally:
            os.close(read_end)
            os.close(write_end)

        async def both() -> bytes:
            out, _ = await consumer.communicate()
            await producer.wait()
            return bytes(out)

        try:
            out = await self._finish([producer, consumer], both(), timeout_s)
        except TimeoutError as exc:
            raise ToolFailed("timed out") from exc
        self.check()
        if consumer.returncode != 0:
            raise ToolFailed(f"exit {consumer.returncode}")
        return out
