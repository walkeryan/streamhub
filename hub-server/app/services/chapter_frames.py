"""Chapter images for files that have no images of their own: one frame at the chapter's start.

A library server may keep a picture per chapter (Plex does); a file the hub opens itself only
names its chapters. For those the descriptor offers ``GET /chapter-frames/{token}``: ffmpeg seeks
to the chapter's start, takes one frame about 320 pixels wide and the JPEG is kept in the image
cache, so each chapter is extracted once.

The token is signed like an artwork grant (``image_grants``): the same for every viewer, with a
weekly expiry, naming the title and the position but never the file's URL. Whoever may play the
title has been checked when the descriptor carrying the URL was made. Extraction is bounded: a
few at once, each with a time limit, and opening the file is admitted like a media probe, so a
viewer's connection is never taken for a picture.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
from collections.abc import Callable
from contextlib import AbstractAsyncContextManager
from typing import Any

from app.services.errors import BadGateway, Conflict, NotFound
from app.services.image_grants import image_payload, validate_image_grant

log = logging.getLogger(__name__)

FRAME_WIDTH = 320
FRAME_TIMEOUT_S = 15.0
MAX_FRAME_BYTES = 1024 * 1024
CONCURRENT_FRAMES = 2
# A chapter whose frame could not be taken is not tried again on every request.
FAILURE_RETRY_S = 300.0
# ...unless only because every connection of the source was in use: that passes sooner.
BUSY_RETRY_S = 30.0
GRANT_KIND = "chapter-frame"

# Opens one title's file for reading: yields the URL and headers ffmpeg should use.
FileOpener = Callable[[str, str], AbstractAsyncContextManager[tuple[str, dict[str, str]]]]


def ffmpeg_frame_args(ffmpeg: str, url: str, headers: dict[str, str], position_ms: int) -> list[str]:
    """One JPEG frame at ``position_ms`` on stdout. Seeking before ``-i`` reads only near the position."""
    args = [ffmpeg, "-v", "error", "-hide_banner", "-nostdin"]
    ua = next((v for k, v in headers.items() if k.lower() == "user-agent"), None)
    if ua:
        args += ["-user_agent", ua]
    other = "".join(f"{k}: {v}\r\n" for k, v in headers.items() if k.lower() != "user-agent")
    if other:
        args += ["-headers", other]
    if url.startswith("http"):
        args += ["-rw_timeout", str(int(FRAME_TIMEOUT_S * 1_000_000))]
    args += ["-ss", f"{max(0, position_ms) / 1000:.3f}", "-i", url, "-map", "0:v:0", "-frames:v", "1"]
    return [*args, "-vf", f"scale={FRAME_WIDTH}:-2", "-q:v", "5", "-f", "image2", "-c:v", "mjpeg", "pipe:1"]


class ChapterFrames:
    """Signs chapter-frame URLs and serves their frames, extracting each once."""

    def __init__(self, crypto: Any, ffmpeg: str = "ffmpeg", cache: Any = None) -> None:
        self._crypto = crypto
        self._ffmpeg = ffmpeg
        self._cache = cache
        self._slots = asyncio.Semaphore(CONCURRENT_FRAMES)
        self._running: dict[tuple[str, str, int], asyncio.Task[bytes]] = {}
        self._failed: dict[tuple[str, str, int], float] = {}

    # Set by the container (``PlaybackService.open_for_frames``); without it no frame is offered.
    open_file: FileOpener | None = None

    @property
    def available(self) -> bool:
        return self.open_file is not None

    def url(self, source_id: str, ext_id: str, position_ms: int, absolute: Any) -> str:
        payload = {**image_payload(source_id, ""), "k": GRANT_KIND, "e": ext_id, "m": int(position_ms)}
        return str(absolute(f"/api/v1/chapter-frames/{self._crypto.sign_json(payload)}"))

    async def frame(self, token: str) -> tuple[bytes, dict[str, Any]]:
        """The JPEG ``token`` grants, and the grant (for its cache lifetime)."""
        payload = self._crypto.verify_json(token)
        if not isinstance(payload, dict) or payload.get("k") != GRANT_KIND:
            raise NotFound("chapter frame not found")
        await validate_image_grant(payload)
        source_id, ext_id, ms = str(payload.get("s") or ""), str(payload.get("e") or ""), payload.get("m")
        if not source_id or not ext_id or isinstance(ms, bool) or not isinstance(ms, int) or ms < 0:
            raise NotFound("chapter frame not found")
        cache_key = f"chapter-frame:{ext_id}:{ms}"
        if self._cache is not None:
            hit = await self._cache.get(source_id, cache_key)
            if hit is not None:
                return hit[0], payload
        key = (source_id, ext_id, ms)
        if self._failed.get(key, 0.0) > time.monotonic():
            raise NotFound("chapter frame unavailable")
        running = self._running.get(key)
        if running is None:
            running = asyncio.ensure_future(self._extract(key))
            self._running[key] = running
            running.add_done_callback(lambda _: self._running.pop(key, None))
        try:
            # Shielded: another viewer may be waiting on the same frame.
            body = await asyncio.shield(running)
        except NotFound:
            raise
        except Exception as exc:
            raise BadGateway("chapter frame unavailable") from exc
        if self._cache is not None:
            await self._cache.put(source_id, cache_key, body, "image/jpeg", fitted=True)
        return body, payload

    async def _extract(self, key: tuple[str, str, int]) -> bytes:
        source_id, ext_id, ms = key
        if self.open_file is None:
            raise NotFound("chapter frame unavailable")
        try:
            async with self._slots, self.open_file(source_id, ext_id) as (url, headers):
                body = await self._run(url, headers, ms)
        except Exception as exc:
            if len(self._failed) > 4096:
                self._failed.clear()
            wait = BUSY_RETRY_S if isinstance(exc, Conflict) else FAILURE_RETRY_S
            self._failed[key] = time.monotonic() + wait
            log.info("chapter frame failed", extra={"source": source_id, "err": type(exc).__name__})
            raise
        return body

    async def _run(self, url: str, headers: dict[str, str], ms: int) -> bytes:
        """ffmpeg's frame; the URL and ffmpeg's stderr are never logged."""
        proc = await asyncio.create_subprocess_exec(
            *ffmpeg_frame_args(self._ffmpeg, url, headers, ms),
            stdin=asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), FRAME_TIMEOUT_S)
        except BaseException:
            with contextlib.suppress(ProcessLookupError):
                proc.kill()
            with contextlib.suppress(Exception):
                await asyncio.wait_for(asyncio.shield(proc.wait()), 1)
            raise
        if proc.returncode != 0 or not out.startswith(b"\xff\xd8") or len(out) > MAX_FRAME_BYTES:
            raise NotFound("chapter frame unavailable")
        return out
