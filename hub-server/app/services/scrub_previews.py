"""Scrub previews the hub makes itself, for files whose library server has none (``media_analysis``).

One pass of ffmpeg over the file decodes only its key frames (a small fraction of the work of
decoding every frame), keeps one frame every ``INTERVAL_MS`` scaled to ``WIDTH`` pixels, and the
JPEGs are packed into a BIF file (the format Plex's previews come in), so ``ThumbnailService``
serves both the same way and the players see the usual ``thumbnails`` descriptor.

A frame stands for the key frame at or before its position, so with sparse key frames (some
encodes place one every 10 s or more) a preview can be a few seconds early. HDR (PQ/HLG) pictures
are tone mapped when ffmpeg has the ``zscale`` filter, otherwise they look washed out.

BIF files are kept in their own size-capped disk cache (``PREVIEW_CACHE``: least recently used
files go first) under the title's (source, item) key.
"""

from __future__ import annotations

import asyncio
import contextlib
import shutil
import struct
import tempfile
from pathlib import Path
from typing import Any

from app.services.ffmpeg_jobs import Job, ToolFailed, input_args
from app.services.thumbnails import BIF_MAGIC, HEADER_SIZE, LOCAL_PREFIX

INTERVAL_MS = 10_000
WIDTH = 320
# Six hours of frames; a longer file has previews for its first six hours.
MAX_FRAMES = 6 * 3600 * 1000 // INTERVAL_MS
MAX_FRAME_BYTES = 256 * 1024
# The whole file is read once: a remux of a long film over the network takes a while.
TIMEOUT_S = 90 * 60.0
HDR_TRANSFERS = ("smpte2084", "arib-std-b67")
TONEMAP = (
    "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,"
    "tonemap=tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
)


def preview_key(ext_id: str) -> str:
    return f"{LOCAL_PREFIX}{ext_id}"


def pack_bif(frames: list[bytes], interval_ms: int = INTERVAL_MS) -> bytes:
    """A BIF file of ``frames``, frame ``i`` at ``i * interval_ms`` (timestamps in ms, multiplier 1)."""
    count = len(frames)
    header = BIF_MAGIC + struct.pack("<III", 0, count, 1)
    header += b"\0" * (HEADER_SIZE - len(header))
    offset = HEADER_SIZE + 8 * (count + 1)
    index = bytearray()
    for i, frame in enumerate(frames):
        index += struct.pack("<II", i * interval_ms, offset)
        offset += len(frame)
    index += struct.pack("<II", 0xFFFFFFFF, offset)
    return header + bytes(index) + b"".join(frames)


def preview_args(ffmpeg: str, url: str, headers: dict[str, str], pattern: str, *, tonemap: bool = False) -> list[str]:
    """One frame every ``INTERVAL_MS`` from the key frames only, written as numbered JPEGs."""
    chain = f"fps=1000/{INTERVAL_MS}:round=down:eof_action=pass,scale={WIDTH}:-2"
    if tonemap:
        chain += f",{TONEMAP}"
    return [
        ffmpeg,
        "-v",
        "error",
        "-hide_banner",
        "-nostdin",
        *input_args(url, headers),
        "-skip_frame",
        "nokey",
        "-threads",
        "2",
        "-i",
        url,
        "-map",
        "0:v:0",
        "-an",
        "-sn",
        "-dn",
        "-vf",
        chain,
        "-frames:v",
        str(MAX_FRAMES),
        "-q:v",
        "6",
        "-f",
        "image2",
        "-start_number",
        "0",
        pattern,
    ]


def is_hdr(probe: dict[str, Any] | None) -> bool:
    video = (probe or {}).get("video")
    return isinstance(video, dict) and str(video.get("transfer") or "") in HDR_TRANSFERS


class PreviewMaker:
    """Makes a title's BIF file with ffmpeg; one at a time is the caller's business."""

    def __init__(self, ffmpeg: str, workdir: Path) -> None:
        self._ffmpeg = ffmpeg
        self._workdir = workdir
        self._zscale: bool | None = None

    async def _has_zscale(self) -> bool:
        if self._zscale is None:
            try:
                proc = await asyncio.create_subprocess_exec(
                    self._ffmpeg,
                    "-hide_banner",
                    "-filters",
                    stdin=asyncio.subprocess.DEVNULL,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                out, _ = await asyncio.wait_for(proc.communicate(), 15)
                self._zscale = b" zscale " in out
            except Exception:
                self._zscale = False
        return self._zscale

    async def clean(self) -> None:
        """Remove frames a previous run left behind (it was stopped mid-way)."""

        def remove() -> None:
            for work in self._workdir.glob("preview-*"):
                shutil.rmtree(work, ignore_errors=True)

        with contextlib.suppress(OSError):
            await asyncio.to_thread(remove)

    async def make(self, job: Job, url: str, headers: dict[str, str], *, hdr: bool = False) -> tuple[bytes, int]:
        """(BIF file, frame count). ``ToolFailed`` when ffmpeg fails or yields no frames."""
        tonemap = hdr and await self._has_zscale()
        await asyncio.to_thread(self._workdir.mkdir, parents=True, exist_ok=True)
        work = Path(await asyncio.to_thread(tempfile.mkdtemp, prefix="preview-", dir=self._workdir))
        try:
            args = preview_args(self._ffmpeg, url, headers, str(work / "%06d.jpg"), tonemap=tonemap)
            await job.run(args, TIMEOUT_S)
            frames = await asyncio.to_thread(_read_frames, work)
        finally:
            with contextlib.suppress(Exception):
                await asyncio.to_thread(shutil.rmtree, work, True)
        if not frames:
            raise ToolFailed("no frames")
        return pack_bif(frames), len(frames)


def _read_frames(work: Path) -> list[bytes]:
    frames: list[bytes] = []
    for path in sorted(work.glob("*.jpg")):
        body = path.read_bytes()
        if not body.startswith(b"\xff\xd8") or len(body) > MAX_FRAME_BYTES:
            break  # a damaged frame ends the index rather than shifting every later one
        frames.append(body)
    return frames
