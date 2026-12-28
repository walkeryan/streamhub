"""StreamProxy.

- **Passthrough** (``/stream/{token}``): async httpx streaming with upstream headers and
  reconnect-with-backoff for live streams. Live channels share one upstream connection
  fanned out to N clients (``SharedUpstream``), closed 10 s after the last client leaves.
  HLS upstreams have their playlists rewritten so segments also flow through the proxy.
- **HLS remux / transcode** (``/stream/{token}/index.m3u8``): ffmpeg ``-c copy -f hls``
  (or libx264 / VAAPI when enabled) into ``<transcode>/<id>/``; idle sessions are reaped.
- **Web VOD** (``VodPlan``): a file a browser cannot decode becomes an HLS session of its own,
  with the video copied or transcoded and one audio track encoded to AAC stereo. A viewer's quality
  cap (``max_height``) makes a taller file a transcode scaled down to it, at a lower rate ceiling.
- Every session carries the ``Viewer`` its grant named, so a profile turned away by a source's
  connection limit can be told who holds the connections (``active_viewers``).
- **Pinned upstream sessions** (``pin``): panels that hand out a per-viewer session on redirect see
  one viewer for a probe, a play and every seek of one file, because all of them use the redirect
  target that the first request was given (see ``pin_upstream_session``). Live streams are not pinned.
- **Watch rooms** read one HLS session that is kept (``keep``) while the room has members, so it is
  neither reaped as idle nor evicted for another viewer; a seek stops it and starts it again under
  the same key with a new session id (``hls_session(sid=…)``).
- **Recordings** either subscribe to a channel's shared upstream (``Tap``) or hold a connection of
  their own (``capture_slot``); both count against the source's limit and are named to a profile
  it turns away. The capture itself lives in ``app.proxy.capture``.
- **Feed switches** (``release_replaced``): a player that leaves a stalled channel for another feed
  of the same game gives the old channel's upstream back at once, instead of after its linger or
  idle reap, when nobody else (another viewer or device, a recording, a room, a pair, a buffer)
  uses it.
- **A paused film lets go** (``lets_go``): a film nobody has taken anything of for ``PAUSED_RELEASE_S``
  gives its source connection back, so a paused player does not keep others out of a source that
  limits connections. A passthrough transfer is opened again at the byte it stopped at when the
  client reads on (``_reopen_http``). A web VOD session is parked (``_park_hls``): ffmpeg stops and
  the playlist is closed, so the player plays what was produced and then asks for a new session
  from there, exactly as when a source drops mid-film. Once the parked files are cleared away
  (``VOD_DONE_IDLE_S``) the next segment the player asks for is not found, which the web player
  takes as its cue to ask for a new session from where the viewer is. Only what the route marks:
  episodes keep their connection, because some panels refuse to open an episode while any other
  stream is open.

Seeking in a web VOD session is restart-at-offset. A session starts at ``start_s`` (``-ss`` before
``-i``) and its playlist only ever lists what ffmpeg has produced since, as an ``EVENT`` playlist
whose time zero is that offset; the full length comes from the playback descriptor. A seek outside
the produced range starts a new session at the new offset and stops the viewer's old one. Limits:
- every such seek pays a session start (an upstream reconnect and, when transcoding, encoder startup);
- with copied video the session really starts at the keyframe before ``start_s``, so the position
  shown can be ahead of the picture by up to one keyframe interval;
- input is read at ``VOD_READRATE`` times playback speed after a short burst, so the produced range
  grows only that fast and the session holds its upstream connection until the film is read;
- segments are kept until the session is reaped, so a watched film occupies its transcoded size.
"""

from __future__ import annotations

import asyncio
import contextlib
import hashlib
import logging
import re
import secrets
import shutil
import time
from collections.abc import AsyncIterator, Awaitable, Callable
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from urllib.parse import urljoin, urlsplit

import httpx

from app.infra.http import pin_upstream_session
from app.infra.logging import redact_url
from app.proxy.dvr import MAX_SEGMENTS, WATCHED_SEGMENTS, DvrManager
from app.services.errors import Conflict, Forbidden, ServiceError
from app.services.media_info import QUALITY_KBPS, UNCAPPED_KBPS, output_size

log = logging.getLogger(__name__)

CHUNK = 64 * 1024
CLIENT_QUEUE = 256  # ~16 MB of backlog per client before it's dropped
LINGER_S = 10.0
MAX_BACKOFF = 15.0
HLS_IDLE_S = 60.0
# A running ffmpeg whose playlist hasn't changed for this long is stuck (a provider that stopped
# sending without closing the connection): it is stopped, and the player's next request starts it again.
HLS_STALL_S = 45.0
# How long an upstream read may wait for a byte before the connection counts as stalled and is retried.
UPSTREAM_READ_TIMEOUT_S = 30.0
# The same for ffmpeg's own reads (-rw_timeout, in microseconds).
FFMPEG_RW_TIMEOUT_US = "15000000"
TRANSFER_TIMEOUT = httpx.Timeout(30.0, connect=10.0, read=UPSTREAM_READ_TIMEOUT_S)
HLS_READY_TIMEOUT = 20.0
HLS_SWITCH_GRACE_S = 5.0
HLS_ADMISSION_WAIT_S = 5.0
HLS_STOP_TIMEOUT_S = 0.5
PAIR_TTL_S = 60.0
# A live channel whose source answers 5xx before the first segment is asked for again after these
# waits. A proxy in front of the provider (Dispatcharr) answers 503 while it tears a channel down,
# which is what the hub sees when it lets a channel go and opens the same one again at once (a
# second channel added beside the one being watched, a switch between two feeds of one stream).
HLS_REOPEN_DELAYS_S = (0.5, 1.0, 2.0)
# Segments a live playlist lists (2 s each); older ones are deleted. Half a minute: a TV plays 16 s
# behind the live moment and wants that much at once (``LIVE_BURST_S``), with room left over.
LIVE_SEGMENTS = 15
# A pane of a pair is listed for longer. A source that opens with a burst of backlog rolls a short
# list past its first segments before a player has fetched them, and a pane that falls out of the
# list has no second connection to rejoin on: half a minute keeps it inside.
PAIR_SEGMENTS = 15
MAX_PAIR_LEASES = 16
VOD_SEGMENT_S = 4
VOD_READRATE = "2"
VOD_BURST_S = "30"
# Sound for every client but a TV that says it plays more (``_audio_args``).
STEREO_AAC = ("-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "160k")
# A TV's surround, by encoder: the rate each is held to at up to 5.1.
SURROUND_ENCODERS = {"eac3": "640k", "ac3": "640k", "aac": "384k"}
# How far before a converted stream's start its subtitles are read, so a line already on screen
# when the film resumes is still shown: an input seek drops every subtitle that began before it.
SUBTITLE_LOOKBACK_S = 10
# Live canvas input is read at playback speed after this much: three segments to start on at once,
# well inside the six the live playlist keeps.
CANVAS_LIVE_BURST_S = "6"
# A channel that is remuxed or converted is read at playback speed after this much. It has to cover
# what a TV plays behind live (16 s) with some in hand: with 6 s the TV never had enough, took every
# feed for a stalled one and went round the game's feeds. It stays well inside the half minute the
# playlist lists, so a backlog of any length still cannot roll the list past a viewer.
LIVE_BURST_S = "20"
# A finished VOD session holds no upstream connection, only files: keep it through a pause.
VOD_DONE_IDLE_S = 600.0
# A film whose client has taken nothing for this long is paused: its source connection is given back.
# Players that are playing ask again within seconds (a segment each few seconds, a full buffer topped up).
# Longer than ``HLS_IDLE_S`` on purpose: a session whose player has gone is cleared away, not parked.
PAUSED_RELEASE_S = 120.0
# A pinned upstream URL is kept this long after its last use, and while a session is using it.
PIN_TTL_S = 2 * 3600.0
# An upstream that gave no session (it answers directly, or was busy or down) is asked again after this.
PIN_MISS_TTL_S = 60.0
PIN_TIMEOUT_S = 8.0
MAX_PINS = 512
# How a panel answers a session it no longer knows; ffmpeg names 410 only by its class.
PIN_EXPIRED = {"403", "404", "410", "4XX"}
# Codecs NVDEC decodes; anything else is decoded in software and only encoded on the GPU.
CUDA_DECODE = {"h264", "hevc", "vp8", "vp9", "av1", "mpeg2video", "mpeg4", "vc1"}
# ffmpeg's last line when the upstream refuses the request, e.g. "Server returned 403 Forbidden".
UPSTREAM_STATUS = re.compile(rb"Server returned (\d[\dX]{2})")


class HlsSourceBusy(Exception):
    """Another recently polled HLS channel occupies this source’s connection budget."""


class UpstreamRefused(ConnectionError):
    """The source answered a stream open with an HTTP error, or hung up before answering.

    ``status`` is the code as text ("403"; ffmpeg names some only by class, "4XX" or "5XX"),
    or ``None`` when the connection closed without a response.
    """

    def __init__(self, status: str | None) -> None:
        super().__init__(f"upstream {status or 'closed'}")
        self.status = status


@dataclass(frozen=True, slots=True)
class Viewer:
    """Who a stream is for, as its playback grant said; named in a ``source_busy`` answer."""

    profile_id: str
    title: str | None = None
    kind: str | None = None
    ref: str | None = None  # content id, so the answer can hide what the refused profile may not see
    since: datetime = field(default_factory=lambda: datetime.now(UTC))
    # The user behind the profile, the signed-in device and the kind of client, when a grant named them.
    user_id: str | None = None
    session_id: str | None = None
    client: str | None = None


HOP_HEADERS = {"content-type", "content-length", "accept-ranges", "content-range", "last-modified", "etag"}
CONTENT_RANGE = re.compile(r"bytes\s+(\d+)-(\d+)/(\d+|\*)")


def body_span(status: int, headers: Any) -> tuple[int, int | None, int | None] | None:
    """Where a response's body sits in its file: its first byte, its last byte and the file's length,
    as far as the answer says. ``None`` when it does not say where the body starts."""
    if status == 206:
        found = CONTENT_RANGE.fullmatch(str(headers.get("content-range") or "").strip())
        if found is None:
            return None
        return int(found[1]), int(found[2]), None if found[3] == "*" else int(found[3])
    if status != 200:
        return None
    length = str(headers.get("content-length") or "")
    return (0, int(length) - 1, int(length)) if length.isdigit() and int(length) > 0 else (0, None, None)


def _backoff(attempt: int) -> float:
    return float(min(MAX_BACKOFF, 0.5 * (2**attempt)))


class OwnedStream(AsyncIterator[bytes]):
    """An acquired upstream has a lifetime even before its body is iterated."""

    def __init__(self, stream: AsyncIterator[bytes], close: Callable[[], Awaitable[None]]) -> None:
        self._stream = stream
        self._close = close
        self._closed = False
        self._close_lock = asyncio.Lock()

    def __aiter__(self) -> OwnedStream:
        return self

    async def __anext__(self) -> bytes:
        if self._closed:
            raise StopAsyncIteration
        try:
            return await anext(self._stream)
        except BaseException:
            # A second caller cancellation cannot abandon the owned cleanup.
            await asyncio.shield(self.aclose())
            raise

    async def aclose(self) -> None:
        async with self._close_lock:
            if self._closed:
                return
            try:
                close_body = getattr(self._stream, "aclose", None)
                if close_body is not None:
                    await close_body()
            finally:
                await self._close()
            self._closed = True


class Tap:
    """A recording's seat on a shared upstream.

    It is handed the bytes viewers are, and can never slow them: its queue is bounded like a
    viewer's, and a recording that falls that far behind is dropped (``dropped``), not waited for.
    While it is subscribed the upstream stays open, with viewers or without.
    """

    def __init__(self, upstream: SharedUpstream, queue: asyncio.Queue[bytes | None]) -> None:
        self.upstream = upstream
        self.queue = queue
        self.dropped = False
        self.closed = False

    @property
    def alone(self) -> bool:
        """Nobody is watching: the upstream's connection is held for the recording only."""
        return not self.closed and self.upstream.subscribers == len(self.upstream.taps)

    def close(self) -> None:
        if not self.closed:
            self.closed = True
            self.upstream.unsubscribe(self.queue)


class SharedUpstream:
    """One upstream HTTP connection broadcast to many subscribers."""

    def __init__(
        self,
        key: str,
        url: str,
        headers: dict[str, str],
        client_factory: Callable[..., Any],
        on_close: Callable[[str], None],
    ) -> None:
        self.key = key
        self.url = url
        self.headers = headers
        self._client_factory = client_factory
        self._on_close = on_close
        self._subs: set[asyncio.Queue[bytes | None]] = set()
        self._task: asyncio.Task[None] | None = None
        self._linger: asyncio.TimerHandle | None = None
        self.content_type = "video/mp2t"
        self._ready = asyncio.Event()
        self.failed: str | None = None
        self.closed = False
        self.source_id: str | None = None
        self.viewers: dict[asyncio.Queue[bytes | None], Viewer] = {}
        self.taps: dict[asyncio.Queue[bytes | None], Tap] = {}
        # Who left last when the subscribers ran out: while it lingers, the upstream is that viewer's to give back.
        self.last_viewer: Viewer | None = None

    @property
    def subscribers(self) -> int:
        return len(self._subs)

    def tap(self, viewer: Viewer | None = None) -> Tap:
        """Subscribe a recording (see ``Tap``). ``viewer`` is how a ``source_busy`` answer names it."""
        q = self.subscribe()
        tap = self.taps[q] = Tap(self, q)
        if viewer is not None:
            self.viewers[q] = viewer
        return tap

    def subscribe(self) -> asyncio.Queue[bytes | None]:
        q: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=CLIENT_QUEUE)
        self._subs.add(q)
        self.last_viewer = None
        if self._linger is not None:
            self._linger.cancel()
            self._linger = None
        if self._task is None or self._task.done():
            self._ready.clear()
            self.failed = None
            self._task = asyncio.create_task(self._pump())
        return q

    def unsubscribe(self, q: asyncio.Queue[bytes | None]) -> None:
        was_subscribed = q in self._subs
        self._subs.discard(q)
        viewer = self.viewers.pop(q, None)
        tap = self.taps.pop(q, None)
        if was_subscribed and not self._subs:
            # A recording's seat is nobody's to give back early, nor is an unnamed subscriber's.
            self.last_viewer = viewer if tap is None else None
        if not self.closed and not self._subs and self._linger is None:
            loop = asyncio.get_running_loop()
            self._linger = loop.call_later(LINGER_S, self._close_if_idle)

    def _close_if_idle(self) -> None:
        self._linger = None
        if self._subs:
            return
        self.closed = True
        if self._task is not None:
            self._task.cancel()
        if self._task is None or self._task.done():
            self._on_close(self.key)
        else:
            self._task.add_done_callback(lambda _: self._on_close(self.key))

    async def wait_ready(self, timeout: float = 15.0) -> None:
        with contextlib.suppress(TimeoutError):
            await asyncio.wait_for(self._ready.wait(), timeout)

    def _broadcast(self, item: bytes | None) -> None:
        for q in list(self._subs):
            try:
                q.put_nowait(item)
            except asyncio.QueueFull:
                # slow client: drop it rather than stall everyone
                self._subs.discard(q)
                self.viewers.pop(q, None)
                tap = self.taps.pop(q, None)
                if tap is not None:
                    tap.dropped = True
                with contextlib.suppress(asyncio.QueueFull):
                    q.get_nowait()
                    q.put_nowait(None)

    async def _pump(self) -> None:
        attempt = 0
        try:
            # No overall limit on a live stream, but a read that waits too long is a stall: reconnect.
            timeout = httpx.Timeout(None, connect=10.0, read=UPSTREAM_READ_TIMEOUT_S)
            async with self._client_factory(timeout=timeout, headers=self.headers) as client:
                while self._subs:
                    try:
                        async with client.stream("GET", self.url) as resp:
                            if resp.status_code >= 400:
                                raise httpx.HTTPStatusError(
                                    f"upstream {resp.status_code}", request=resp.request, response=resp
                                )
                            self.content_type = resp.headers.get("content-type", self.content_type)
                            self._ready.set()
                            attempt = 0
                            async for chunk in resp.aiter_bytes(CHUNK):
                                if not self._subs:
                                    return
                                self._broadcast(chunk)
                        # upstream closed cleanly: live streams reconnect
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        if isinstance(exc, httpx.HTTPStatusError) and exc.response.status_code in (401, 403, 404):
                            self.failed = f"upstream {exc.response.status_code}"
                            self._ready.set()
                            break
                        log.info(
                            "upstream reconnect",
                            extra={"url": redact_url(self.url), "err": type(exc).__name__, "attempt": attempt},
                        )
                    if attempt >= 8:
                        self.failed = "upstream unavailable"
                        self._ready.set()
                        break
                    await asyncio.sleep(_backoff(attempt))
                    attempt += 1
        finally:
            self._ready.set()
            self._broadcast(None)


@dataclass
class HlsSession:
    sid: str
    workdir: Path
    proc: asyncio.subprocess.Process
    last_access: float = field(default_factory=time.monotonic)
    source_id: str | None = None
    stderr_bytes: int = 0
    stderr_task: asyncio.Task[None] | None = None
    # Web VOD sessions: the viewer+file they belong to, the attempt running and those left to try.
    family: str | None = None
    label: str = ""
    fallbacks: list[tuple[str, list[str]]] = field(default_factory=list)
    upstream_status: str | None = None
    missing_audio: bool = False
    pin_key: str | None = None  # the pinned upstream session this one uses, if any (``StreamProxy.pin``)
    # profile id -> (viewer, when it last asked for the playlist); a live channel can have several.
    viewers: dict[str, tuple[Viewer, float]] = field(default_factory=dict)
    # (profile id, auth session id) -> (content ref, when it last asked for the playlist). ``viewers`` keeps
    # one entry per profile, so two devices of one profile on the same channel are only told apart here.
    watchers: dict[tuple[str, str | None], tuple[str | None, float]] = field(default_factory=dict)
    # A paused film gives its connection back (``StreamProxy._park_hls``): whether this session may,
    # when a segment of it was last asked for, and whether ffmpeg was stopped for that reason.
    lets_go: bool = False
    last_segment: float = field(default_factory=time.monotonic)
    parked: bool = False
    started: float = field(default_factory=time.monotonic)
    # The proxy's generation the request that started it was let in under ("Stop all streams" moves it on).
    generation: int = 0

    @property
    def complete(self) -> bool:
        """ffmpeg is done with a VOD file, read to its end or parked while its viewer paused: the
        segments remain, the upstream connection is gone."""
        if self.family is None or self.proc.returncode is None:
            return False
        return self.proc.returncode == 0 or self.parked


@dataclass(frozen=True, slots=True)
class VodPlan:
    """One web VOD session: what to do with the video, which audio track, where to start."""

    video: str  # "copy" | "transcode"
    hw: str = "none"  # transcode_hw setting: none | vaapi | nvenc | qsv
    codec: str | None = None  # input video codec, when the probe knew it
    width: int | None = None
    height: int | None = None
    # The viewer's quality cap (480, 720 or 1080), set only when the source is taller: the picture is
    # scaled down to it and the bit rate held to ``QUALITY_KBPS``.
    max_height: int | None = None
    # A TV's converted form (``tv_quality``): the video rate the viewer chose, and the HEVC profile
    # ("main" or "main10") when the stream is HEVC with the source's own colours, not H.264.
    max_kbps: int | None = None
    hevc: str | None = None
    audio_track: int | None = None
    start_s: int = 0
    color_convert: bool = False
    family: str = ""  # sessions of one viewer for one file replace each other
    # Every audio track as (language, name), each its own alternative audio playlist under a master
    # playlist (``MASTER_PLAYLIST``); ``audio_track`` is the default. Empty: one track, as before.
    audio_renditions: tuple[tuple[str, str], ...] = ()
    # With them, text subtitles as (number among the file's subtitles, language, name, forced): each is
    # written whole as WebVTT beside the stream (``subtitle_file``) and served in its segments' slices.
    subtitle_tracks: tuple[tuple[int, str, str, bool], ...] = ()
    # A TV's converted form: how each of the file's audio tracks goes in, in the file's order
    # (``device_fit.converted_sound``): ``copy``, ``<codec>/<channels>`` or ``""`` for stereo AAC.
    # Empty: every track is stereo AAC, as a browser gets.
    audio_out: tuple[str, ...] = ()
    # A picture subtitle (PGS, VobSub) drawn into a transcoded picture: its number among the file's
    # subtitles. ``burn_hdr``: the picture stays HDR, so the subtitle is dimmed to paper white.
    burn_subtitle: int | None = None
    burn_hdr: bool = False


@dataclass
class PairLease:
    profile_id: str
    session_id: str | None
    generation: int
    members: dict[str, str]  # producer key -> source id
    expires: float
    closing: bool = False


@dataclass(eq=False)
class HttpSession:
    client: Any
    task: asyncio.Task[Any] | None
    response: Any = None
    source_id: str | None = None
    counted: bool = False
    close_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    viewer: Viewer | None = None
    pin_key: str | None = None
    # A paused film gives its connection back (``StreamProxy._park_http``): whether this transfer may,
    # since when its client has not taken the chunk it was handed, and whether the upstream was closed
    # for that reason (the transfer itself is still owed to the client).
    lets_go: bool = False
    waiting_since: float | None = None
    parked: bool = False


@dataclass(eq=False)
class CaptureSlot:
    """One source connection held by a recording that reads its stream itself."""

    source_id: str
    viewer: Viewer | None = None
    # Ends the recording and gives the slot back; called when an administrator stops all streams.
    stop: Callable[[], Awaitable[None]] | None = None


def _upstream_args(url: str, headers: dict[str, str], *, live: bool = False) -> list[str]:
    """Input options that make ffmpeg's request look like the proxy's own."""
    args: list[str] = []
    if headers:
        ua = next((v for k, v in headers.items() if k.lower() == "user-agent"), None)
        if ua:
            args += ["-user_agent", ua]
        other = "".join(f"{k}: {v}\r\n" for k, v in headers.items() if k.lower() != "user-agent")
        if other:
            args += ["-headers", other]
    if url.startswith("http"):
        # A read that waits longer than -rw_timeout is a network error, and network errors reconnect.
        args += ["-rw_timeout", FFMPEG_RW_TIMEOUT_US, "-reconnect_on_network_error", "1"]
        args += ["-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "10"]
        # A manifest and each of its segments must end normally for the demuxer to advance.
        # Retry a clean EOF only on a known continuous transport stream.
        if live and urlsplit(url).path.lower().endswith((".ts", ".m2ts", ".mts", ".mpegts")):
            args += ["-reconnect_at_eof", "1"]
    return args


# Explicit device creation also permits Mesa's software Vulkan driver on CPU-only hubs.
COLOR_DEVICE = ["-init_hw_device", "vulkan=colors", "-filter_hw_device", "colors"]


def sdr_filter(*, jpeg: bool = False) -> str:
    # Browser JPEG decoders expect full-range BT.601 coefficients and sRGB samples.
    output = (
        "colorspace=smpte170m:range=full:color_trc=iec61966-2-1"
        if jpeg
        else "colorspace=bt709:range=tv:color_trc=bt709"
    )
    return f"libplacebo=format=yuv420p:color_primaries=bt709:{output}:apply_dolbyvision=1"


def canvas_args(
    ffmpeg: str,
    url: str,
    headers: dict[str, str],
    outdir: Path,
    *,
    live: bool,
    vod: VodPlan | None,
    retained_segments: int | None = None,
    silent: bool = False,
) -> list[str]:
    from app.proxy.canvas import JPEG_QUALITY, fps_filter

    args = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", *_upstream_args(url, headers, live=live)]
    if vod and vod.start_s:
        args += ["-ss", str(vod.start_s)]
    if live:
        # A channel can arrive faster than it plays: a start-up backlog, or a provider's filler clip
        # sent on a loop. Unpaced, that rolled the six-segment window away within a second and every
        # segment a viewer asked for was already deleted.
        args += ["-readrate", "1", "-readrate_initial_burst", CANVAS_LIVE_BURST_S]
    else:
        args += ["-readrate", VOD_READRATE, "-readrate_initial_burst", VOD_BURST_S]
    # Apply the input display aspect ratio: the browser draws square-pixel JPEGs.
    height = vod.max_height if vod and vod.max_height in (720, 1080) else 480
    width = {480: 854, 720: 1280, 1080: 1920}[height]
    scale = (
        f"scale=w='max(2,trunc(min({width},min(ih,{height})*dar)/2)*2)'"
        f":h='max(2,trunc(min(min(ih,{height}),{width}/dar)/2)*2)'"
    )
    if vod and vod.color_convert:
        args[1:1] = COLOR_DEVICE
        scale += ":flags=fast_bilinear," + sdr_filter(jpeg=True)
    # A second, unbounded audio input can block the HLS muxer while the real audio
    # is playing. Generate silence only on the retry for a missing audio stream.
    audio = f"0:a:{vod.audio_track or 0}" if vod else "0:a:0"
    return [
        *args,
        "-fflags",
        "+genpts",
        "-i",
        url,
        *(["-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo"] if silent else []),
        "-map",
        "0:V:0",
        "-map",
        "1:a:0" if silent else audio,
        "-vf",
        # Every frame is its own JPEG at the source's rate (see app.proxy.canvas).
        f"{fps_filter()},{scale},setsar=1",
        "-c:v",
        "mjpeg",
        "-pix_fmt",
        "yuvj420p",
        "-q:v",
        str(JPEG_QUALITY),
        "-threads:v",
        "2",
        "-c:a",
        "aac",
        "-ar",
        "48000",
        "-ac",
        "2",
        "-b:a",
        "128k",
        # Stop with the audio. Every frame is its own keyframe, so a picture that outlasts the sound by one
        # frame made a last segment without audio, which cannot be packed and failed the end of a film.
        "-shortest",
        "-f",
        "hls",
        "-hls_segment_options",
        "mpegts_start_pid=256",
        "-hls_time",
        "2",
        "-hls_list_size",
        str(retained_segments or 6) if live else "0",
        *([] if live else ["-hls_playlist_type", "event"]),
        "-hls_flags",
        "temp_file+program_date_time" + ("+delete_segments" if live else ""),
        "-hls_segment_filename",
        str(outdir / "seg_%05d.ts"),
        str(outdir / "index.m3u8"),
    ]


def ffmpeg_args(
    ffmpeg: str,
    url: str,
    headers: dict[str, str],
    outdir: Path,
    *,
    live: bool,
    transcode: str,
    vaapi_device: str,
    buffered: bool = False,
    segment_limit: int = MAX_SEGMENTS,
    window: int = LIVE_SEGMENTS,
) -> list[str]:
    args = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin"]
    if transcode == "vaapi":
        args += ["-hwaccel", "vaapi", "-hwaccel_output_format", "vaapi", "-vaapi_device", vaapi_device]
    elif transcode == "qsv":
        args += ["-hwaccel", "qsv"]
    elif transcode == "nvenc":
        args += ["-hwaccel", "cuda"]
    args += _upstream_args(url, headers, live=live)
    if buffered:
        # Bound DVR startup bursts to media time before the finite HLS writer
        # can roll away retained history.
        args += ["-re"]
    elif live:
        # A channel can arrive faster than it plays (see ``canvas_args``): a start-up backlog of
        # seconds or of half an hour, or a filler clip on a loop. Unpaced, the six-segment window
        # rolled past the segment a TV was about to ask for, which was then deleted: the TV got
        # 404, reconnected, and went on to the game's next feed. Read at playback speed after the
        # first segments instead. A film keeps its own input policy.
        args += ["-readrate", "1", "-readrate_initial_burst", LIVE_BURST_S]
    args += ["-fflags", "+genpts", "-i", url, "-map", "0:v:0?", "-map", "0:a?"]
    if transcode == "none" or not transcode:
        args += ["-c", "copy"]
    elif transcode == "vaapi":
        args += ["-vf", "format=nv12|vaapi,hwupload", "-c:v", "h264_vaapi", "-c:a", "aac", "-b:a", "160k"]
    elif transcode == "qsv":
        args += ["-c:v", "h264_qsv", "-c:a", "aac", "-b:a", "160k"]
    elif transcode == "nvenc":
        args += ["-c:v", "h264_nvenc", "-c:a", "aac", "-b:a", "160k"]
    else:  # software
        args += ["-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency", "-c:a", "aac", "-b:a", "160k"]
    flags = "delete_segments+independent_segments" if live else "independent_segments"
    if live:
        flags += "+program_date_time"
    if buffered:
        flags += "+temp_file"
    args += [
        "-f",
        "hls",
        "-hls_time",
        "2",
        "-hls_list_size",
        str(segment_limit) if buffered else str(window) if live else "0",
        "-hls_flags",
        flags,
        "-hls_segment_filename",
        str(outdir / "seg_%05d.ts"),
        str(outdir / "index.m3u8"),
    ]
    return args


MASTER_PLAYLIST = "master.m3u8"
AUDIO_GROUP = "audio"
SUBTITLE_GROUP = "subs"


def subtitle_file(n: int) -> str:
    """The WebVTT file ffmpeg writes for a plan's ``n``-th subtitle track, the whole programme in one."""
    return f"sub_{n}.vtt"


def _quoted(value: str) -> str:
    """A value for a quoted playlist attribute: no quotes or line breaks, which would end it early."""
    return "".join(ch for ch in value if ch not in '"\r\n') or "Track"


def rendition_map(plan: VodPlan) -> str:
    """ffmpeg's ``-var_stream_map`` for a plan's audio renditions: the video ``index`` (its playlist
    stays ``index.m3u8``, which the rest of the session reads) and one ``audio_N`` per track."""
    default = plan.audio_track if plan.audio_track is not None and plan.audio_track < len(plan.audio_renditions) else 0
    parts = [f"v:0,agroup:{AUDIO_GROUP},name:index"]
    for i, (language, _name) in enumerate(plan.audio_renditions):
        lang = "".join(ch for ch in language if ch.isalnum())[:8] or "und"
        flag = ",default:yes" if i == default else ""
        parts.append(f"a:{i},agroup:{AUDIO_GROUP},language:{lang},name:audio_{i}{flag}")
    return " ".join(parts)


def _unique(plan_names: list[str]) -> list[str]:
    # A group's names must differ: two tracks both called "English" become "English" and "English 2".
    names: list[str] = []
    for name in plan_names:
        unique, n = _quoted(name), 1
        while unique in names:
            n += 1
            unique = f"{_quoted(name)} {n}"
        names.append(unique)
    return names


def named_master(text: str, plan_names: list[str], subtitles: tuple[tuple[int, str, str, bool], ...] = ()) -> str:
    """ffmpeg's master playlist with each audio rendition given its track's name (ffmpeg writes ``audio_N``),
    and the plan's subtitles added as a subtitle group (``sub_N.m3u8``, which the hub writes itself)."""

    names = _unique(plan_names)

    def rename(line: str) -> str:
        if not line.startswith("#EXT-X-MEDIA:") or "TYPE=AUDIO" not in line:
            return line
        uri = re.search(r'URI="audio_(\d+)\.m3u8"', line)
        if uri is None or int(uri.group(1)) >= len(names):
            return line
        return re.sub(r'NAME="[^"]*"', f'NAME="{names[int(uri.group(1))]}"', line)

    lines = [rename(line) for line in text.splitlines()]
    if not subtitles:
        return "\n".join(lines)
    media = []
    for n, ((_index, language, _name, forced), name) in enumerate(
        zip(subtitles, _unique([t[2] for t in subtitles]), strict=True)
    ):
        lang = "".join(ch for ch in language if ch.isalnum())[:8] or "und"
        media.append(
            f'#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="{SUBTITLE_GROUP}",NAME="{name}",LANGUAGE="{lang}",'
            f'DEFAULT=NO,AUTOSELECT={"YES" if forced else "NO"},FORCED={"YES" if forced else "NO"},URI="sub_{n}.m3u8"'
        )
    out: list[str] = []
    for line in lines:
        if line.startswith("#EXT-X-STREAM-INF:"):
            out.extend(media)
            media = []
            line += f',SUBTITLES="{SUBTITLE_GROUP}"'
        out.append(line)
    return "\n".join(out)


def _trimmed(video: list[str], start_s: int | float) -> list[str]:
    """Video options whose filters first drop the frames before ``start_s`` (in the file's own times)."""
    out = list(video)
    if "-vf" in out:
        i = out.index("-vf") + 1
        out[i] = f"trim=start={start_s},{out[i]}"
    else:
        at = out.index("-c:v") if "-c:v" in out else 0
        out[at:at] = ["-vf", f"trim=start={start_s}"]
    return out


def _audio_args(sound: list[str], trim: int | None) -> list[str]:
    """Encoder options for each output audio stream (``VodPlan.audio_out``), trimmed back to ``trim``
    (seconds, in the file's own times) when the input was read from earlier."""
    if not any(sound):
        # Stereo AAC throughout, as every client got before the TV said what it plays.
        return [*(["-af", f"atrim=start={trim}"] if trim is not None else []), *STEREO_AAC]
    args: list[str] = []
    for n, how in enumerate(sound):
        if how == "copy":
            args += [f"-c:a:{n}", "copy"]
            continue
        codec, _, channels = how.partition("/")
        if codec in SURROUND_ENCODERS and channels.isdigit():
            args += [f"-c:a:{n}", codec, f"-ac:a:{n}", channels, f"-ar:a:{n}", "48000"]
            args += [f"-b:a:{n}", SURROUND_ENCODERS[codec]]
        else:
            args += [f"-c:a:{n}", "aac", f"-ac:a:{n}", "2", f"-ar:a:{n}", "48000", f"-b:a:{n}", "160k"]
        if trim is not None:
            args += [f"-filter:a:{n}", f"atrim=start={trim}"]
    return args


# A PQ code value near 203 nits, where HDR puts the white of paper and of subtitles (BT.2408).
HDR_SUBTITLE_WHITE = 0.58


def _burned(video: list[str], subtitle: int, *, hdr: bool, after: bool = False) -> list[str]:
    """Video options that draw subtitle ``subtitle`` (pictures) into the picture, before its own filters,
    or ``after`` them for a picture tone-mapped to SDR, so the subtitle keeps its own colours.

    The subtitle's canvas is scaled to the picture's size first: a DVD's is 720x480 whatever the film.
    ffmpeg feeds a picture subtitle to the overlay with empty frames between events, so the picture
    never waits for the next line, and an ended subtitle stream lets it run on (``eof_action=pass``).
    """
    out = list(video)
    filters = ""
    if "-vf" in out:
        i = out.index("-vf")
        filters = out[i + 1]
        del out[i : i + 2]
    sub = f"[0:s:{subtitle}]"
    if hdr:
        w = HDR_SUBTITLE_WHITE
        sub += f"format=rgba,colorchannelmixer=rr={w}:gg={w}:bb={w}[dim];[dim]"
    if after and filters:
        graph = f"[0:V:0]{filters}[mapped];{sub}[mapped]scale2ref[sub][pic];[pic][sub]overlay=eof_action=pass"
        return ["-filter_complex", graph + ":format=auto[v]", *out]
    graph = f"{sub}[0:V:0]scale2ref[sub][pic];[pic][sub]overlay=eof_action=pass:format=auto"
    graph += f",{filters}[v]" if filters else "[v]"
    return ["-filter_complex", graph, *out]


def vod_ffmpeg_attempts(
    ffmpeg: str, url: str, headers: dict[str, str], outdir: Path, plan: VodPlan, *, vaapi_device: str
) -> list[tuple[str, list[str]]]:
    """See ``_vod_attempts``. A burned subtitle is drawn on frames in memory, so an attempt whose frames
    stay on the GPU (CUDA or VAAPI surfaces) is left out; the next one in the chain takes its place."""
    attempts = _vod_attempts(ffmpeg, url, headers, outdir, plan, vaapi_device=vaapi_device)
    if plan.burn_subtitle is None or plan.video == "copy":
        return attempts
    return [(name, args) for name, args in attempts if "-hwaccel_output_format" not in args]


def _vod_attempts(
    ffmpeg: str, url: str, headers: dict[str, str], outdir: Path, plan: VodPlan, *, vaapi_device: str
) -> list[tuple[str, list[str]]]:
    """ffmpeg command lines for one web VOD session, in the order to try them.

    Copied video has one. A transcode starts with the configured hardware and ends with libx264,
    so a missing or busy GPU costs a restart instead of the film (``hls_session`` logs each step).
    """

    def command(decode: list[str], video: list[str]) -> list[str]:
        args = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", *decode, *_upstream_args(url, headers)]
        seek = plan.start_s
        trim: int | None = None
        tracks = list(range(len(plan.audio_renditions))) if plan.audio_renditions else [plan.audio_track or 0]
        sound = [plan.audio_out[t] if t < len(plan.audio_out) else "" for t in tracks]
        if plan.subtitle_tracks:
            # The file's own times throughout, so subtitles stay in step with picture and sound:
            # ``hls_subtitles`` stamps them with X-TIMESTAMP-MAP. A transcode also reads from a little
            # earlier and trims picture and sound back to the start, so the subtitles of those seconds
            # are kept; a copied picture or sound cannot be trimmed, so it seeks as usual.
            args += ["-copyts"]
            if plan.start_s > 0 and "copy" not in video and "copy" not in sound:
                seek = max(0, plan.start_s - SUBTITLE_LOOKBACK_S)
                video = _trimmed(video, plan.start_s)
                trim = plan.start_s
        if seek > 0:
            args += ["-ss", str(seek)]
        # Faster than playback so seeking a little ahead is free, yet bounded: unthrottled, a remux
        # would pull the whole film from the source and onto disk within minutes.
        args += ["-readrate", VOD_READRATE, "-readrate_initial_burst", VOD_BURST_S]
        # "V" skips cover art. A browser gets one audio track, since it is given no way to switch; a
        # TV's converted form gets them all, as alternative audio (``rendition_map``).
        burn = plan.burn_subtitle is not None and "copy" not in video
        if burn:
            video = _burned(video, plan.burn_subtitle or 0, hdr=plan.burn_hdr, after=plan.color_convert)
        args += ["-fflags", "+genpts", "-i", url, "-map", "[v]" if burn else "0:V:0?"]
        if plan.audio_renditions:
            for i in range(len(plan.audio_renditions)):
                args += ["-map", f"0:a:{i}"]
        else:
            args += ["-map", f"0:a:{plan.audio_track or 0}?"]
        args += video
        args += _audio_args(sound, trim)
        hls = ["-f", "hls", "-hls_time", str(VOD_SEGMENT_S), "-hls_list_size", "0", "-hls_playlist_type", "event"]
        hls += ["-hls_flags", "independent_segments"]
        if plan.subtitle_tracks:
            hls += ["-muxdelay", "0", "-muxpreload", "0"]  # segment times are the file's times, exactly
        if plan.audio_renditions:
            hls += ["-master_pl_name", MASTER_PLAYLIST, "-var_stream_map", rendition_map(plan)]
            hls += ["-hls_segment_filename", str(outdir / "%v_%05d.ts"), str(outdir / "%v.m3u8")]
        else:
            hls += ["-hls_segment_filename", str(outdir / "seg_%05d.ts"), str(outdir / "index.m3u8")]
        subs: list[str] = []
        for n, (index, _language, _name, _forced) in enumerate(plan.subtitle_tracks):
            subs += ["-map", f"0:s:{index}", "-c:s", "webvtt", "-flush_packets", "1", "-f", "webvtt"]
            subs.append(str(outdir / subtitle_file(n)))
        return [*args, *hls, *subs]

    if plan.video == "copy":
        return [("copy", command([], ["-c:v", "copy"]))]
    if plan.hevc and plan.hw == "nvenc":
        # A TV's 4K or HDR quality: HEVC on the GPU with the source's own bit depth and colours, so
        # nothing is tone-mapped (but see "hevc-sdr"). Decoded on the GPU too when it can be; the frames
        # then never leave it.
        kbps = plan.max_kbps or QUALITY_KBPS.get(plan.max_height or 0) or UNCAPPED_KBPS
        encode = ["-c:v", "hevc_nvenc", "-preset", "p4", "-rc", "vbr", "-cq", "24", "-b:v", "0"]
        encode += ["-maxrate", f"{kbps}k", "-bufsize", f"{kbps * 2}k"]
        encode += ["-force_key_frames", f"expr:gte(t,n_forced*{VOD_SEGMENT_S})", "-forced-idr", "1"]
        fits = output_size(plan.width, plan.height, plan.max_height)
        to = fits if fits and fits != (plan.width, plan.height) else None
        pixels = "p010le" if plan.hevc == "main10" else "yuv420p"
        chain: list[tuple[str, list[str]]] = []
        if plan.hevc == "main" and plan.color_convert:
            # 4K of an HDR or Dolby Vision film for a TV that cannot show it: tone-mapped here, as the
            # 1080p H.264 form is (software decode keeps the Dolby Vision metadata for the filter).
            resize = f"scale={to[0]}:{to[1]}:flags=fast_bilinear," if to else ""
            tags = ["-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"]
            chain.append(("hevc-sdr", command(COLOR_DEVICE, ["-vf", resize + sdr_filter(), *tags, *encode])))
        elif plan.codec in CUDA_DECODE:
            gpu = ["-vf", f"scale_cuda={to[0]}:{to[1]}"] if to else []
            chain.append(
                ("hevc+cuda", command(["-hwaccel", "cuda", "-hwaccel_output_format", "cuda"], [*gpu, *encode]))
            )
        if not (plan.hevc == "main" and plan.color_convert):
            resize = f"scale={to[0]}:{to[1]}," if to else ""
            chain.append(("hevc", command([], ["-vf", f"{resize}format={pixels}", *encode])))
        # Should the GPU refuse HEVC, the film still plays: H.264 as any other TV gets it, 1080p at most.
        h264 = replace(plan, hevc=None, max_height=min(plan.max_height or 1080, 1080))
        return [*chain, *_vod_attempts(ffmpeg, url, headers, outdir, h264, vaapi_device=vaapi_device)]
    # H.264 for a browser: 8-bit 4:2:0, at most 1080p wide, a keyframe wherever a segment starts.
    # A quality cap scales to the exact size (the shape kept, never up) and lowers the rate ceiling.
    capped = output_size(plan.width, plan.height, plan.max_height) if plan.max_height else None
    if capped and capped == (plan.width, plan.height):
        size: tuple[str, str] | None = None  # a TV's ceiling on the rate alone: the picture keeps its size
    elif capped:
        size = (str(capped[0]), str(capped[1]))
    elif plan.max_height:
        size = ("-2", str(plan.max_height))  # a source whose width nobody knows
    else:
        size = ("1920", "-2") if (plan.width or 0) > 1920 else None
    scale = f"scale={size[0]}:{size[1]}," if size else ""
    rate = plan.max_kbps or QUALITY_KBPS.get(plan.max_height or 0) or UNCAPPED_KBPS
    ceiling = (
        ["-maxrate", f"{rate}k", "-bufsize", f"{rate * 2}k"]
        if rate != UNCAPPED_KBPS
        else ["-maxrate", "8M", "-bufsize", "16M"]
    )
    pace = [*ceiling, "-force_key_frames", f"expr:gte(t,n_forced*{VOD_SEGMENT_S})"]
    software = ["-vf", f"{scale}format=yuv420p", "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", *pace]
    attempts: list[tuple[str, list[str]]] = []
    if plan.color_convert:
        # Decode in software to retain Dolby Vision frame metadata through the color filter.
        # Resize at source precision before color conversion to keep UHD playback affordable.
        resize = f"scale={size[0]}:{size[1]}:flags=fast_bilinear," if size else ""
        filters = resize + sdr_filter()
        tags = ["-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"]
        if plan.hw == "nvenc":
            attempts.append(
                (
                    "nvenc-sdr",
                    command(COLOR_DEVICE, ["-vf", filters, *tags, "-c:v", "h264_nvenc", *pace, "-forced-idr", "1"]),
                )
            )
        return [*attempts, ("libx264-sdr", command(COLOR_DEVICE, ["-vf", filters, *tags, *software[2:]]))]
    if plan.hw == "nvenc":
        nvenc = ["-vf", f"{scale}format=yuv420p", "-c:v", "h264_nvenc", "-preset", "p4", "-rc", "vbr", "-cq", "23"]
        nvenc += ["-b:v", "0", *pace, "-forced-idr", "1"]
        if plan.codec in CUDA_DECODE:
            attempts.append(("nvenc+cuda", command(["-hwaccel", "cuda"], nvenc)))
        attempts.append(("nvenc", command([], nvenc)))
    elif plan.hw == "vaapi":
        decode = ["-hwaccel", "vaapi", "-hwaccel_output_format", "vaapi", "-vaapi_device", vaapi_device]
        gpu_size = f"w={size[0]}:h={size[1]}:" if size else ""
        filters = f"format=nv12|vaapi,hwupload,scale_vaapi={gpu_size}format=nv12"
        attempts.append(("vaapi", command(decode, ["-vf", filters, "-c:v", "h264_vaapi", *pace])))
    elif plan.hw == "qsv":
        # Decoded frames come back to system memory here, so a cap is an ordinary scale before the encoder.
        shrink = ["-vf", f"scale={size[0]}:{size[1]}"] if size and plan.max_height else []
        attempts.append(("qsv", command(["-hwaccel", "qsv"], [*shrink, "-c:v", "h264_qsv", *pace])))
    return [*attempts, ("libx264", command([], software))]


class StreamProxy:
    def __init__(
        self,
        client_factory: Callable[..., Any],
        transcode_dir: Path,
        *,
        ffmpeg: str = "ffmpeg",
        vaapi_device: str = "/dev/dri/renderD128",
        on_start: Callable[[str], None] | None = None,
        on_stop: Callable[[str], None] | None = None,
        clock: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
        dvr: DvrManager | None = None,
    ) -> None:
        self._client_factory = client_factory
        self.dvr = dvr or DvrManager()
        self._channel_buffers: dict[str, DvrManager] = {}
        self._buffer_channels: dict[str, str] = {}
        self._clock = clock
        self._sleep = sleep
        self._shared: dict[str, SharedUpstream] = {}
        self._hls: dict[str, HlsSession] = {}
        self._hls_lock = asyncio.Lock()
        self._pairs: dict[str, PairLease] = {}
        self.transcode_dir = transcode_dir
        self.ffmpeg = ffmpeg
        self.vaapi_device = vaapi_device
        self._on_start = on_start or (lambda _s: None)
        self._on_stop = on_stop or (lambda _s: None)
        self._reaper: asyncio.Task[None] | None = None
        # Counts "Stop all streams": what was let in before the last one may not start or go on.
        self.generation = 0
        self.recovery_epoch = secrets.token_hex(16)
        self.recovery_lock = asyncio.Lock()
        self._http: set[HttpSession] = set()
        self._viewers: dict[asyncio.Queue[bytes | None], tuple[SharedUpstream, str]] = {}
        self._cleanup_pending: set[Path] = set()
        self._probes: dict[object, str] = {}  # media probes in flight -> source id
        # Background analysis reading a file (``media_analysis``) -> (source id, stop it). Gives way
        # to anyone else the source's connection limit would turn away.
        self._background: dict[object, tuple[str, Callable[[], None]]] = {}
        self._pins: dict[str, tuple[str, float]] = {}  # playback -> (upstream URL to keep using, expiry)
        self._pinning: dict[str, asyncio.Future[str]] = {}
        # HLS sessions someone answers for while nobody polls them (a watch room's): never reaped as idle.
        self._kept: set[str] = set()
        self._captures: set[CaptureSlot] = set()
        # Live sessions being asked for again after the source refused them at start: key -> who was
        # watching each refused session. A device that leaves meanwhile is taken out (``release_replaced``).
        self._reopening: dict[str, list[dict[tuple[str, str | None], tuple[str | None, float]]]] = {}
        # What "Stop all streams" ends: the sessions and connections held when it began (``interrupt``).
        self._ending: list[object] | None = None
        self.stalls = 0  # stuck sessions stopped by the sweep since start

    def ensure_running(self, generation: int | None = None) -> None:
        """Refuse what was let in before the last "Stop all streams" (``generation`` is when it was let in).

        Nothing stays refused: a request made after the stop carries the new generation and passes.
        The code is the one players already know for a stopped stream; they ask for playback again.
        """
        if generation is not None and generation != self.generation:
            raise Forbidden("Playback was stopped by an administrator. Start it again.", code="playback_paused")

    def recovery_status(self) -> dict[str, Any]:
        return {
            # Always false: "Stop all streams" no longer pauses. Kept for clients that read it.
            "paused": False,
            "active_sessions": len(self._owned()),
            "shared_upstreams": len(self._shared),
            "hls_sessions": len(self._hls),
            "http_sessions": len(self._http),
            "external_sessions_tracked": False,
            "pair_reservations": len(self._pairs),
        }

    def _owned(self) -> list[object]:
        """Every media session or connection this proxy holds, as ``recovery_status`` counts them."""
        return [*self._shared.values(), *self._hls.values(), *self._http, *self._captures]

    def interrupt(self) -> None:
        """The start of "Stop all streams": end the generation every running or starting stream belongs to.

        A start that is still on its way when the stop runs is refused when it gets to its next check
        (``ensure_running``), so it cannot slip past the stop. Playback asked for from now on is let in.
        """
        self.generation += 1
        self.recovery_epoch = secrets.token_hex(16)
        # Taken now, before anything of the new generation can exist: ``stop_owned`` ends only these.
        self._ending = self._owned()

    def _finish_viewer(self, q: asyncio.Queue[bytes | None]) -> None:
        viewer = self._viewers.pop(q, None)
        if viewer is not None:
            self._on_stop(viewer[1])

    async def _close_http(self, sess: HttpSession) -> None:
        async with sess.close_lock:
            if sess not in self._http:
                return
            try:
                if sess.response is not None:
                    await sess.response.aclose()
            finally:
                await sess.client.aclose()
            self._http.discard(sess)
            if sess.counted and sess.source_id is not None:
                sess.counted = False
                self._on_stop(sess.source_id)

    async def stop_owned(self) -> dict[str, Any]:
        """Caller serializes recovery and calls ``interrupt`` first. Never inspect unrelated processes.

        Only what was held when the stop began (``interrupt``) is ended, and whatever a request let in
        before it started since: playback is let in again while this runs, and a stream or a pair
        started meanwhile is neither stopped nor a stop that failed.
        """
        before, self._ending = (self._owned() if self._ending is None else self._ending), None
        began = {id(owned) for owned in before}  # ``before`` keeps them alive, so no id is reused
        for key, up in list(self._shared.items()):
            if id(up) not in began:
                continue
            up.closed = True
            if up._linger is not None:
                up._linger.cancel()
                up._linger = None
            if up._task is not None:
                up._task.cancel()
                try:
                    await asyncio.wait_for(asyncio.shield(up._task), 1)
                except asyncio.CancelledError:
                    pass
                except (Exception, TimeoutError):
                    continue
            up._broadcast(None)
            for q, (owner, _) in list(self._viewers.items()):
                if owner is up:
                    self._finish_viewer(q)
            up._subs.clear()
            if self._shared.get(key) is up:
                self._shared.pop(key, None)
        for sess in list(self._http):
            if id(sess) not in began:
                continue
            if sess.task is not None and sess.task is not asyncio.current_task():
                sess.task.cancel()
            try:
                await asyncio.wait_for(self._close_http(sess), 1)
            except Exception:
                pass  # Retain ownership for a later stop attempt; never claim success.
        async with self._hls_lock:
            for key, hls in list(self._hls.items()):
                # One a request of the ended generation was still starting when the stop began is ended too.
                if id(hls) not in began and hls.generation == self.generation:
                    continue
                try:
                    await self._stop_hls(key, expected=hls)
                except Exception:
                    continue
        for slot in list(self._captures):
            if id(slot) not in began:
                continue
            if slot.stop is not None:
                try:
                    await slot.stop()
                except Exception:
                    continue  # Still counted, so the stop is not reported as complete.
        for path in list(self._cleanup_pending):
            try:
                shutil.rmtree(path)
            except FileNotFoundError:
                self._cleanup_pending.discard(path)
            except OSError:
                continue
            else:
                self._cleanup_pending.discard(path)
        async with self._hls_lock:
            for lease_id, lease in list(self._pairs.items()):
                if lease.generation == self.generation:
                    continue  # reserved after the stop began
                with contextlib.suppress(Exception):
                    await self._release_pair_locked(lease_id, "stop_all")
        # A session started since the stop began keeps the upstream session it plays from.
        kept_pins = {hls.pin_key for hls in self._hls.values() if hls.pin_key}
        self._pins = {key: pin for key, pin in self._pins.items() if key in kept_pins}
        left = {id(owned) for owned in self._owned()}
        failed = sum(id(owned) in left for owned in before)
        if failed or self._cleanup_pending:
            log.warning(
                "stop all streams left sessions behind",
                extra={"failed": failed, "cleanup_failed": len(self._cleanup_pending)},
            )
        return {
            **self.recovery_status(),
            "stopped": len(before) - failed,
            "failed": failed,
            "cleanup_failed": len(self._cleanup_pending),
        }

    # ------------------------------------------------------------------ lifecycle
    def start(self) -> None:
        self.transcode_dir.mkdir(parents=True, exist_ok=True)
        for child in self.transcode_dir.iterdir():  # leftovers from a previous run
            if child.is_dir():
                shutil.rmtree(child, ignore_errors=True)
        self._reaper = asyncio.create_task(self._reap_loop())

    async def shutdown(self) -> None:
        if self._reaper:
            self._reaper.cancel()
        async with self._hls_lock:
            for key in list(self._hls):
                await self._stop_hls(key)
        for up in list(self._shared.values()):
            if up._task:
                up._task.cancel()
        self._shared.clear()
        self._pins.clear()

    async def _reap_loop(self) -> None:
        while True:
            await asyncio.sleep(10)
            await self._sweep()

    async def _sweep(self) -> None:
        """One pass of the reaper: expired pair leases, sessions nobody uses, films left paused."""
        async with self._hls_lock:
            now = self._clock()
            for lease_id, lease in list(self._pairs.items()):
                # A pane whose ffmpeg died is cleared below like any dead session and keeps its place
                # in the pair: the pane's player asks again and starts it. The other pane plays on.
                if lease.closing or lease.expires <= now:
                    with contextlib.suppress(Exception):
                        await self._release_pair_locked(lease_id, "expired")
            for key, sess in list(self._hls.items()):
                buffered = self.buffer_state(key).key == key
                held = self.buffer_state(key).held(key) if buffered else False
                if buffered:
                    try:
                        self.buffer_state(key).refresh(key)
                    except (ServiceError, OSError, ValueError) as exc:
                        self._buffer_failed("sweep", exc)
                        await self._stop_hls(key, expected=sess)
                        continue
                abandoned = buffered and self.buffer_state(key).ever_leased and not held
                held = held or key in self._kept
                running = sess.proc.returncode is None
                if sess.lets_go and running and not held and now - sess.last_segment >= PAUSED_RELEASE_S:
                    await self._park_hls(key, sess)
                    if self._hls.get(key) is not sess:
                        continue
                if running and not sess.parked and self._stalled(sess, now):
                    log.warning(
                        "stream stalled; stopping it so the next request starts it again",
                        extra={"session": sess.sid, "label": sess.label, "source": sess.source_id},
                    )
                    self.stalls += 1
                    await self._stop_hls(key, expected=sess)
                    self._forget_pin(sess)
                    continue
                idle = VOD_DONE_IDLE_S if sess.complete else HLS_IDLE_S
                if (
                    abandoned
                    or (not held and now - sess.last_access > idle)
                    or (sess.proc.returncode is not None and not sess.complete)
                ):
                    await self._stop_hls(key, expected=sess)
                    self._forget_pin(sess)
            for transfer in list(self._http):
                waiting = transfer.waiting_since
                if transfer.lets_go and waiting is not None and now - waiting >= PAUSED_RELEASE_S:
                    await self._park_http(transfer)

    @staticmethod
    def _playlist_age(sess: HlsSession) -> float | None:
        try:
            return time.time() - (sess.workdir / "index.m3u8").stat().st_mtime
        except OSError:
            return None

    def _stalled(self, sess: HlsSession, now: float) -> bool:
        """ffmpeg is running but its playlist hasn't moved for ``HLS_STALL_S``. A playlist that never
        appeared is the start-up wait's to judge (``HLS_READY_TIMEOUT``), not this one's."""
        if now - sess.started < HLS_STALL_S:
            return False
        age = self._playlist_age(sess)
        return age is not None and age >= HLS_STALL_S

    @property
    def stats(self) -> dict[str, Any]:
        return {
            "shared_upstreams": {k: v.subscribers for k, v in self._shared.items()},
            "hls_sessions": len(self._hls),
        }

    def _source_use(self, source_id: str | None) -> int:
        if source_id is None:
            return 0
        return (
            sum(s.source_id == source_id and not s.complete for s in self._hls.values())
            + sum(s == source_id for s in self._probes.values())
            + sum(s == source_id for s, _ in self._background.values())
            + sum(s.source_id == source_id for s in self._http)
            + sum(s.source_id == source_id for s in self._shared.values())
            + sum(s.source_id == source_id for s in self._captures)
            + sum(
                source == source_id and key not in self._hls
                for lease in self._pairs.values()
                for key, source in lease.members.items()
            )
        )

    async def reserve_pair(
        self,
        profile_id: str,
        session_id: str | None,
        members: dict[str, tuple[str, int | None]],
        *,
        generation: int,
    ) -> str:
        """Atomically reserve both new HLS producers, without opening either upstream."""
        async with self._hls_lock:
            self.ensure_running(generation)
            for lease_id, lease in list(self._pairs.items()):
                if lease.closing or lease.expires <= self._clock():
                    await self._release_pair_locked(lease_id, "expired")
            if len(members) != 2:
                raise Conflict("Choose two different channels.", code="multiview_same_channel")
            if len(self._pairs) >= MAX_PAIR_LEASES:
                raise Conflict("Multiview reservation limit reached.", code="source_busy")
            demands: dict[str, int] = {}
            limits: dict[str, int] = {}
            now = self._clock()
            # A pane's channel that someone left open and nobody polls any more (another device's,
            # until it is reaped) gives way, as it would to a single channel that takes it over.
            stale: dict[str, HlsSession] = {}
            for key, (source, limit) in members.items():
                if not limit or limit < 1:
                    raise Conflict("Multiview requires a known provider capacity.", code="multiview_capacity")
                if any(key in lease.members for lease in self._pairs.values()):
                    raise Conflict("Stop existing playback before creating a pair.", code="source_busy")
                running = self._hls.get(key)
                if running is not None:
                    if not self._abandoned(key, running, now):
                        raise Conflict("Stop existing playback before creating a pair.", code="source_busy")
                    stale[key] = running
                demands[source] = demands.get(source, 0) + 1
                limits[source] = min(limits.get(source, limit), limit)
            # Nothing is stopped until it is known that stopping admits the pair: sessions nobody
            # polls any more and background analysis give their connections back, as they do for a
            # single channel (``hls_session``), but never for a pair that is refused anyway.
            for source, demand in demands.items():
                in_use = self._source_use(source)
                idle = sum(
                    sess.source_id == source and not sess.complete and self._abandoned(key, sess, now)
                    for key, sess in self._hls.items()
                )
                background = sum(sid == source for sid, _ in self._background.values())
                if in_use - idle - background + demand > limits[source]:
                    log.info(
                        "multiview pair refused",
                        extra={"reason": "capacity", "in_use": in_use, "limit": limits[source]},
                    )
                    raise Conflict("Provider capacity cannot admit both panes.", code="multiview_capacity")
            for key, running in stale.items():
                await self._stop_hls(key, expected=running)
                self._forget_pin(running)
                if key in self._hls:
                    raise Conflict("Stop existing playback before creating a pair.", code="source_busy")
            for source, demand in demands.items():
                if self._source_use(source) + demand > limits[source]:
                    await self._evict_idle_hls(source, limits[source] - demand + 1, now)
                if self._source_use(source) + demand > limits[source]:  # one of them would not stop
                    log.info(
                        "multiview pair refused",
                        extra={"reason": "capacity", "in_use": self._source_use(source), "limit": limits[source]},
                    )
                    raise Conflict("Provider capacity cannot admit both panes.", code="multiview_capacity")
            lease_id = secrets.token_urlsafe(24)
            self._pairs[lease_id] = PairLease(
                profile_id,
                session_id,
                generation,
                {key: source for key, (source, _) in members.items()},
                self._clock() + PAIR_TTL_S,
            )
            return lease_id

    def _check_pair(
        self, lease_id: str, key: str, profile_id: str | None = None, session_id: str | None = None
    ) -> PairLease:
        lease = self._pairs.get(lease_id)
        if (
            lease is None
            or lease.closing
            or lease.expires <= self._clock()
            or lease.generation != self.generation
            or key not in lease.members
            or (profile_id is not None and (lease.profile_id != profile_id or lease.session_id != session_id))
        ):
            raise Forbidden("Multiview lease expired or belongs to another session.", code="multiview_expired")
        return lease

    async def validate_pair(self, lease_id: str, key: str, profile_id: str, session_id: str | None) -> None:
        async with self._hls_lock:
            lease = self._check_pair(lease_id, key, profile_id, session_id)
            lease.expires = self._clock() + PAIR_TTL_S

    async def _release_pair_locked(self, lease_id: str, reason: str) -> None:
        """Caller holds _hls_lock. End a pair and both its sessions; ``reason`` is for the log."""
        lease = self._pairs.get(lease_id)
        if lease is None:
            return
        # Both panes answer ``multiview_expired`` from here on: the log says what ended the pair.
        log.info("multiview pair released", extra={"reason": reason})
        lease.closing = True
        for key in lease.members:
            await self._stop_hls(key)
        self._pairs.pop(lease_id, None)

    async def release_pair(
        self, lease_id: str, profile_id: str, session_id: str | None, *, reason: str = "client"
    ) -> None:
        async with self._hls_lock:
            lease = self._pairs.get(lease_id)
            if lease is None:
                return
            if lease.profile_id != profile_id or lease.session_id != session_id:
                raise Forbidden("Multiview lease belongs to another session.")
            await self._release_pair_locked(lease_id, reason)

    def active_viewers(self, source_id: str) -> list[Viewer]:
        """Whose streams hold this source's connections right now, longest-running first."""
        now = self._clock()
        found: list[Viewer] = []
        for key, hls in self._hls.items():
            if hls.source_id == source_id and not hls.complete:
                # A kept session holds its connection whether or not anyone polled it lately.
                kept = key in self._kept
                found += [viewer for viewer, seen in hls.viewers.values() if kept or now - seen <= HLS_IDLE_S]
        found += [s.viewer for s in self._http if s.source_id == source_id and s.viewer is not None]
        for up in self._shared.values():
            if up.source_id == source_id:
                found += up.viewers.values()
        found += [s.viewer for s in self._captures if s.source_id == source_id and s.viewer is not None]
        # A player opens several connections for one title (ranges, segments): name it once. A watch
        # room or a recording of the same content is named apart, by the title it was given.
        unique: dict[tuple[str, str | None, str | None], Viewer] = {}
        for viewer in sorted(found, key=lambda v: v.since):
            unique.setdefault((viewer.profile_id, viewer.ref or viewer.title, viewer.title), viewer)
        return list(unique.values())

    def user_viewers(self, user_id: str) -> list[Viewer]:
        """The sessions this proxy is running for one user, on any source."""
        found: list[Viewer] = []
        for hls in self._hls.values():
            found += [viewer for viewer, _ in hls.viewers.values()]
        found += [s.viewer for s in self._http if s.viewer is not None]
        for up in self._shared.values():
            found += up.viewers.values()
        return [viewer for viewer in found if viewer.user_id == user_id]

    async def release_replaced(
        self, profile_id: str, session_id: str | None, ref: str | None, *, include_vod: bool = False
    ) -> int:
        """Stop, at once, the streams of ``ref`` that one signed-in device is leaving; how many stopped.

        ``ref`` None is every stream the device has: it is about to show two channels instead
        (``reserve_pair``), and a channel it zapped away from a moment ago would otherwise still
        hold a connection the pair needs.

        A player whose channel stalled switches to another feed of the same game. The channel it left
        would otherwise keep its source connection: a shared upstream through its linger, an HLS
        session until it is reaped or evicted. On a source that allows one connection (one login, one
        stream) that is long enough to turn the new feed away as ``source_busy``. Only what this
        device alone uses goes: a stream another viewer or another device of the same profile is on,
        a recording's tap, a watch room's kept session, a multiview pair and a buffered session stay.
        """
        if not session_id:
            return 0  # a grant that names no device cannot be told apart from another device's
        me = (profile_id, session_id)

        def mine(viewer: Viewer | None) -> bool:
            if viewer is None or (viewer.profile_id, viewer.session_id) != me:
                return False
            return ref is None or viewer.ref == ref

        released = 0
        async with self._hls_lock:
            for key, up in list(self._shared.items()):
                if up.closed or up.taps:
                    continue
                if up.subscribers:
                    # Every subscriber must be this device's own (a player can hold a second read briefly).
                    if len(up.viewers) != up.subscribers or not all(mine(v) for v in up.viewers.values()):
                        continue
                elif not mine(up.last_viewer):
                    continue
                if await self._close_shared(key, up):
                    released += 1
            now = self._clock()
            reserved = {key for lease in self._pairs.values() for key in lease.members}
            for key, sess in list(self._hls.items()):
                if (
                    (sess.family is not None and not include_vod)
                    or key in self._kept
                    or key in reserved
                    or self.buffer_state(key).key == key
                ):
                    continue
                entry = sess.watchers.get(me)
                if entry is None or (ref is not None and entry[0] != ref):
                    continue
                # Anyone else who asked for the playlist within the idle window is still watching.
                if any(who != me and now - seen <= HLS_IDLE_S for who, (_, seen) in sess.watchers.items()):
                    continue
                try:
                    await self._stop_hls(key, expected=sess)
                except Exception:
                    continue  # not confirmed stopped: it keeps its slot, as any failed stop does
                self._forget_pin(sess)
                released += 1
            # A live session the source refused at start, waiting to be asked for again: it is not
            # in ``_hls`` meanwhile. This device no longer waits for it, so it is not opened for it.
            for key, waiting in self._reopening.items():
                if key in self._kept or key in reserved:
                    continue
                for watchers in waiting:
                    entry = watchers.get(me)
                    if entry is not None and (ref is None or entry[0] == ref):
                        del watchers[me]
        if released:
            log.info("released replaced stream", extra={"count": released})
        return released

    async def stop_viewer(self, profile_id: str, session_id: str | None, ref: str) -> int:
        """End what one signed-in device plays of ``ref`` (the owner stopped it); how many things stopped.

        Only this viewer is cut. A channel another viewer, a recording, a watch room, a multiview pair
        or a live buffer still uses keeps its source connection (``release_replaced``); this device's
        requests for it are turned away by its grant check. A film passed through as it is, a paused
        one too, is closed here. Nobody else's stream ends and playback is not paused for anyone.

        A channel with a rewind buffer that only this device watches is ended too. Its player holds
        a buffer lease, and it cannot give the lease back: its token is refused from now on. Left
        alone, the lease would keep the source connection for another 90 seconds.
        """
        if not session_id:
            return 0
        stopped = await self._stop_own_buffer(profile_id, session_id, ref)
        stopped += await self.release_replaced(profile_id, session_id, ref, include_vod=True)
        for sess in list(self._http):
            viewer = sess.viewer
            if viewer is None or (viewer.profile_id, viewer.session_id, viewer.ref) != (profile_id, session_id, ref):
                continue
            if sess.task is not None and sess.task is not asyncio.current_task():
                sess.task.cancel()
            try:
                await asyncio.wait_for(self._close_http(sess), 1)
            except Exception:
                continue  # not confirmed closed: the grant check still cuts it within a second
            stopped += 1
        return stopped

    async def _stop_own_buffer(self, profile_id: str, session_id: str, ref: str) -> int:
        """Take this device's buffer leases on ``ref`` away; end the sessions nobody else uses; how many ended."""
        me = (profile_id, session_id)
        stopped = 0
        async with self._hls_lock:
            now = self._clock()
            reserved = {key for lease in self._pairs.values() for key in lease.members}
            for key, sess in list(self._hls.items()):
                state = self.buffer_state(key)
                if state.key != key or key in self._kept or key in reserved:
                    continue
                entry = sess.watchers.get(me)
                if entry is None or entry[0] != ref:
                    continue
                # Anyone else who asked for the playlist within the idle window is still watching.
                others = [who for who, (_, seen) in sess.watchers.items() if who != me and now - seen <= HLS_IDLE_S]
                if not any(who[0] == profile_id for who in others):
                    # A lease names a profile, not a device. No other device of this profile watches,
                    # so this profile's leases are this device's.
                    for lease, held in list(state.leases.items()):
                        if held.profile == profile_id:
                            del state.leases[lease]
                            state.tuned_at.pop(lease, None)
                if others or state.held(key):
                    continue  # someone else still watches or holds a lease: the buffer is theirs
                try:
                    await self._stop_hls(key, expected=sess)
                except Exception:
                    continue  # not confirmed stopped: it keeps its slot, as any failed stop does
                self._forget_pin(sess)
                stopped += 1
        return stopped

    async def _close_shared(self, key: str, up: SharedUpstream) -> bool:
        """Caller holds _hls_lock. Close one shared upstream now, as its linger would; False if it would not stop."""
        up.closed = True
        if up._linger is not None:
            up._linger.cancel()
            up._linger = None
        task = up._task
        if task is not None and not task.done():
            task.cancel()
            # However this call ends, the upstream leaves the table once its pump has really stopped.
            task.add_done_callback(lambda _: self._forget_shared(key, up))
            try:
                await asyncio.wait_for(asyncio.shield(task), 1)
            except asyncio.CancelledError:
                if not task.done():
                    raise  # this call was cancelled, not the pump
            except (Exception, TimeoutError):
                # Still running: keep counting it, so the source is never told a connection is free that is not.
                return False
        up._broadcast(None)
        for q, (owner, _) in list(self._viewers.items()):
            if owner is up:
                self._finish_viewer(q)
        up._subs.clear()
        up.viewers.clear()
        self._forget_shared(key, up)
        return True

    def _forget_shared(self, key: str, up: SharedUpstream) -> None:
        if self._shared.get(key) is up:
            self._shared.pop(key, None)

    def refused_at_limit(self, source_id: str, maximum: int | None) -> bool:
        """Was a stream the source just refused its last free connection, with other streams on the rest?

        Then the limit is the likely cause: something this server does not track holds a connection.
        Without another stream of ours the refusal says nothing about the limit (a source that
        allows one connection refuses for every other reason too) and stays an upstream error.
        """
        others = self._source_use(source_id)
        return bool(maximum) and others >= 1 and others + 1 >= (maximum or 0)

    def _admit_source(self, source_id: str | None, maximum: int | None) -> None:
        if maximum and maximum > 0:
            self._stop_background(source_id, maximum)
        if maximum and maximum > 0 and self._source_use(source_id) >= maximum:
            raise Conflict("Source connection limit is occupied.", code="source_busy")

    def _stop_background(self, source_id: str | None, capacity: int) -> None:
        """Background analysis never keeps a viewer (or a probe or a recording) out: it is stopped first."""
        for slot, (sid, stop) in list(self._background.items()):
            if sid == source_id and self._source_use(source_id) >= capacity:
                del self._background[slot]
                stop()

    def _abandoned(self, key: str, sess: HlsSession, now: float) -> bool:
        """Nobody polls this HLS session any more and nothing else holds it: it may give its connection up."""
        grace = HLS_SWITCH_GRACE_S
        playlist = sess.workdir / "index.m3u8"
        if playlist.exists():
            for line in playlist.read_text(errors="ignore").splitlines():
                if line.startswith("#EXT-X-TARGETDURATION:"):
                    with contextlib.suppress(ValueError):
                        grace = max(grace, float(line.split(":", 1)[1]) + 2)
                    break
        reserved = key in self._kept or any(key in lease.members for lease in self._pairs.values())
        return not reserved and not self.buffer_state(key).held(key) and now - sess.last_access >= grace

    async def _evict_idle_hls(self, source_id: str | None, capacity: int, now: float) -> bool:
        """Caller holds _hls_lock. Stop this source's HLS sessions nobody polls any more; True if still full."""
        self._stop_background(source_id, capacity)
        peers = [(k, s) for k, s in self._hls.items() if source_id and s.source_id == source_id and not s.complete]
        full = self._source_use(source_id) >= capacity
        # A long target duration can mean legitimately slow playlist polling.
        # Protect it rather than assuming every five-second gap is abandonment.
        for peer_key, peer in sorted(peers, key=lambda pair: pair[1].last_access):
            if not full:
                break
            if self._abandoned(peer_key, peer, now):
                await self._stop_hls(peer_key, expected=peer)
                self._forget_pin(peer)
                full = self._source_use(source_id) >= capacity
        return full

    @contextlib.asynccontextmanager
    async def probe_slot(self, source_id: str, max_connections: int | None) -> AsyncIterator[None]:
        """Hold one of the source's connections for a media probe, admitted as a stream would be."""
        slot = object()
        async with self._hls_lock:
            capacity = max_connections or 0
            if capacity > 0 and self._source_use(source_id) >= capacity:
                await self._evict_idle_hls(source_id, capacity, self._clock())
            self._admit_source(source_id, max_connections)
            self._probes[slot] = source_id
        try:
            yield
        finally:
            self._probes.pop(slot, None)

    @contextlib.asynccontextmanager
    async def background_slot(
        self, source_id: str, max_connections: int | None, stop: Callable[[], None]
    ) -> AsyncIterator[None]:
        """Hold one of the source's connections for background work, only while nobody else needs it.

        Admitted only into a free connection (idle sessions are not evicted for it, unlike a probe),
        and ``stop`` is called, and the connection counted free at once, as soon as any stream, probe
        or recording of the source would otherwise be refused. ``Conflict`` when none is free now.
        """
        slot = object()
        async with self._hls_lock:
            capacity = max_connections or 0
            if capacity > 0 and self._source_use(source_id) >= capacity:
                raise Conflict("Source connection limit is occupied.", code="source_busy")
            self._background[slot] = (source_id, stop)
        try:
            yield
        finally:
            self._background.pop(slot, None)

    # ------------------------------------------------------------------ recordings
    def can_tap_shared(self, key: str) -> bool:
        """A recording can join this live transport without taking another source slot."""
        upstream = self._shared.get(key)
        return bool(upstream and not upstream.closed and not upstream.failed and upstream.subscribers)

    def tap_shared(self, key: str, viewer: Viewer | None = None) -> Tap | None:
        """A recording's seat on the channel's shared upstream, when viewers have one open right now."""
        up = self._shared.get(key)
        if up is None or up.closed or up.failed or not up.subscribers:
            return None
        return up.tap(viewer)

    async def capture_slot(self, source_id: str, max_connections: int | None, viewer: Viewer | None) -> CaptureSlot:
        """Hold one of the source's connections for a recording, admitted as a stream would be."""
        async with self._hls_lock:
            capacity = max_connections or 0
            if capacity > 0 and self._source_use(source_id) >= capacity:
                await self._evict_idle_hls(source_id, capacity, self._clock())
            self._admit_source(source_id, max_connections)
            slot = CaptureSlot(source_id, viewer)
            self._captures.add(slot)
        return slot

    def release_capture(self, slot: CaptureSlot) -> None:
        self._captures.discard(slot)

    # ------------------------------------------------------------------ pinned upstream sessions
    def _pin_held(self, key: str, now: float) -> str | None:
        held = self._pins.get(key)
        if held is None:
            return None
        # A film outlasts the TTL: a session that is still running keeps its pin, so the seek that
        # replaces it reaches the upstream session it already holds.
        in_use = any(s.pin_key == key for s in self._hls.values())
        return held[0] if held[1] > now or in_use else None

    async def pin(self, key: str, url: str, headers: dict[str, str], *, stale: str | None = None) -> str:
        """The URL one playback (``key``) keeps using for ``url``, resolved upstream once.

        ``stale`` is a pinned URL the upstream stopped honouring; it is resolved again, unless
        another request of the same playback already did that.
        """
        now = self._clock()
        held = self._pin_held(key, now)
        if held is not None and held != stale:
            if held != url:
                self._pins[key] = (held, now + PIN_TTL_S)
            return held
        running = self._pinning.get(key)
        if running is None:
            running = asyncio.ensure_future(self._resolve_pin(key, url, headers))
            self._pinning[key] = running
            running.add_done_callback(lambda _: self._pinning.pop(key, None))
        # Shielded: another request of the same playback may be waiting on this answer.
        return await asyncio.shield(running)

    async def _resolve_pin(self, key: str, url: str, headers: dict[str, str]) -> str:
        async with self._client_factory(timeout=PIN_TIMEOUT_S) as client:
            pinned = await pin_upstream_session(client, url, headers)
        now = self._clock()
        self._pins.pop(key, None)
        for other in [k for k in self._pins if self._pin_held(k, now) is None]:
            del self._pins[other]
        while len(self._pins) >= MAX_PINS:
            del self._pins[min(self._pins, key=lambda k: self._pins[k][1])]
        self._pins[key] = (pinned, now + (PIN_TTL_S if pinned != url else PIN_MISS_TTL_S))
        return pinned

    def _forget_pin(self, sess: HlsSession) -> None:
        """A reaped session takes its pin with it, unless the viewer's next session already uses it."""
        if sess.pin_key and not any(s.pin_key == sess.pin_key for s in self._hls.values()):
            self._pins.pop(sess.pin_key, None)

    # ------------------------------------------------------------------ passthrough
    def _drop_shared(self, key: str) -> None:
        self._shared.pop(key, None)

    async def live_shared(
        self,
        key: str,
        url: str,
        headers: dict[str, str],
        source_id: str,
        *,
        generation: int | None = None,
        max_connections: int | None = None,
        viewer: Viewer | None = None,
    ) -> tuple[str, AsyncIterator[bytes]]:
        self.ensure_running(generation)
        generation = self.generation
        async with self._hls_lock:
            self.ensure_running(generation)
            up = self._shared.get(key)
            if up is None:
                self._admit_source(source_id, max_connections)
                up = SharedUpstream(key, url, headers, self._client_factory, self._drop_shared)
                up.source_id = source_id
                self._shared[key] = up
            if up.closed:
                raise Conflict("Previous source connection is still closing.", code="source_busy")
            q = up.subscribe()
            if viewer is not None:
                up.viewers[q] = viewer
        try:
            await up.wait_ready()
            self.ensure_running(generation)
        except BaseException:
            up.unsubscribe(q)
            raise
        if up.failed:
            up.unsubscribe(q)
            status = up.failed.removeprefix("upstream ")
            raise UpstreamRefused(status) if status.isdigit() else ConnectionError(up.failed)

        async def gen() -> AsyncIterator[bytes]:
            self.ensure_running(generation)
            self._on_start(source_id)
            self._viewers[q] = (up, source_id)
            try:
                while True:
                    item = await q.get()
                    if item is None:
                        break
                    yield item
            finally:
                up.unsubscribe(q)
                self._finish_viewer(q)

        async def close_viewer() -> None:
            up.unsubscribe(q)
            self._finish_viewer(q)

        return up.content_type, OwnedStream(gen(), close_viewer)

    async def _open_http(self, sess: HttpSession, url: str, headers: dict[str, str], pin_key: str | None) -> Any:
        """Ask the source for ``url`` on ``sess``'s client, by the upstream session ``pin_key`` holds."""
        client = sess.client
        target = await self.pin(pin_key, url, headers) if pin_key else url
        resp = await client.send(client.build_request("GET", target), stream=True)
        sess.response = resp
        if pin_key and target != url and str(resp.status_code) in PIN_EXPIRED:
            # The panel no longer knows the pinned session: ask for a new one, once.
            await resp.aclose()
            target = await self.pin(pin_key, url, headers, stale=target)
            resp = await client.send(client.build_request("GET", target), stream=True)
            sess.response = resp
        return resp

    async def _reopen_http(
        self,
        sess: HttpSession,
        url: str,
        headers: dict[str, str],
        rest: tuple[int, int | None, int | None],
        *,
        pin_key: str | None,
        max_connections: int | None,
        generation: int,
    ) -> Any | None:
        """The rest of a parked transfer (``_park_http``): bytes ``rest[0]`` to ``rest[1]`` of a file
        ``rest[2]`` long. ``None`` when there is nothing left to send, or it cannot be had now."""
        first, last, total = rest
        if last is not None and first > last:
            return None
        try:
            async with self._hls_lock:
                self.ensure_running(generation)
                if pin_key and any(s.pin_key == pin_key for s in self._http):
                    return None  # the same player has asked for another part of the file since
                self._admit_source(sess.source_id, max_connections)
                asked = {**headers, "Range": f"bytes={first}-{'' if last is None else last}"}
                sess.client = self._client_factory(timeout=TRANSFER_TIMEOUT, headers=asked)
                sess.response, sess.parked, sess.waiting_since = None, False, None
                self._http.add(sess)
            resp = await self._open_http(sess, url, headers, pin_key)
            self.ensure_running(generation)
            found = body_span(resp.status_code, resp.headers) if resp.status_code == 206 else None
            if found is None or found[0] != first or (total is not None and found[2] not in (None, total)):
                # Refused, or not the part that was asked for: nothing of it may follow what was sent.
                log.info("paused film could not be taken up again", extra={"status": resp.status_code})
                await self._close_http(sess)
                return None
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.info("paused film could not be taken up again", extra={"err": type(exc).__name__})
            await self._close_http(sess)
            return None
        if sess.source_id is not None:
            self._on_start(sess.source_id)
            sess.counted = True
        return resp

    async def passthrough(
        self,
        url: str,
        headers: dict[str, str],
        source_id: str,
        range_header: str | None = None,
        *,
        live: bool = False,
        generation: int | None = None,
        max_connections: int | None = None,
        viewer: Viewer | None = None,
        pin_key: str | None = None,
        lets_go: bool = False,
    ) -> tuple[int, dict[str, str], AsyncIterator[bytes]]:
        """Single-client passthrough (VOD with Range support; live with reconnect).

        ``pin_key`` names one viewer's playback of a file: its Range requests share one pinned
        upstream session (``pin``) and replace each other instead of overlapping.

        ``lets_go``: when the client stops reading for ``PAUSED_RELEASE_S`` (a paused player with a
        full buffer), the upstream is closed and its slot given back, while the response to the
        client stays open. Once the client reads on, the file is asked for again from the next byte
        owed. If that cannot be had (the source is full by then, or answers something else), the
        response ends there, as it does when a source drops a transfer: the player asks again and
        gets the reason.
        """
        self.ensure_running(generation)
        generation = self.generation
        req_headers = dict(headers)
        if range_header:
            req_headers["Range"] = range_header
        async with self._hls_lock:
            self.ensure_running(generation)
            if pin_key:
                # A seek is a new Range request, and it can arrive before the player's previous one
                # is seen to disconnect. Upstream that would be two transfers for one viewer, and
                # here a refusal at the source's limit: the previous response is closed first.
                for previous in [s for s in self._http if s.pin_key == pin_key]:
                    await self._close_http(previous)
            self._admit_source(source_id, max_connections)
            client = self._client_factory(timeout=TRANSFER_TIMEOUT, headers=req_headers)
            sess = HttpSession(client, asyncio.current_task(), source_id=source_id, viewer=viewer, pin_key=pin_key)
            self._http.add(sess)
        try:
            resp = await self._open_http(sess, url, headers, pin_key)
            self.ensure_running(generation)
        except (httpx.RemoteProtocolError, httpx.ReadError) as exc:
            # Accepted, then closed without an answer: how some panels turn a connection away.
            await self._close_http(sess)
            raise UpstreamRefused(None) from exc
        except BaseException:
            await self._close_http(sess)
            raise
        if resp.status_code >= 400:
            await self._close_http(sess)
            raise UpstreamRefused(str(resp.status_code))
        out_headers = {k: v for k, v in resp.headers.items() if k.lower() in HOP_HEADERS}
        status = resp.status_code
        # Where this body sits in the file, to ask for the rest of it after a pause.
        span = body_span(status, resp.headers) if lets_go and not live else None
        sess.lets_go = span is not None

        async def gen() -> AsyncIterator[bytes]:
            self.ensure_running(generation)
            sess.task = asyncio.current_task()
            self._on_start(source_id)
            sess.counted = True
            nonlocal resp
            attempt = 0
            sent = 0
            try:
                while True:
                    self.ensure_running(generation)
                    try:
                        async for chunk in resp.aiter_bytes(CHUNK):
                            attempt = 0
                            sess.waiting_since = self._clock()
                            yield chunk
                            sess.waiting_since = None
                            sent += len(chunk)
                            if sess.parked:
                                break
                        if not live and not sess.parked:
                            return
                    except (httpx.TransportError, httpx.StreamError):
                        if not live and not sess.parked:
                            return
                    if sess.parked and span is not None:
                        # The client reads on after a pause that cost this transfer its upstream.
                        async with sess.close_lock:
                            pass  # the close that parked it may still be finishing
                        again = await self._reopen_http(
                            sess,
                            url,
                            headers,
                            (span[0] + sent, span[1], span[2]),
                            pin_key=pin_key,
                            max_connections=max_connections,
                            generation=generation,
                        )
                        if again is None:
                            return
                        resp = again
                        continue
                    await resp.aclose()
                    if attempt >= 8:
                        return
                    await asyncio.sleep(_backoff(attempt))
                    attempt += 1
                    try:
                        resp = await client.send(client.build_request("GET", url), stream=True)
                        sess.response = resp
                    except httpx.HTTPError:
                        continue
            finally:
                await self._close_http(sess)

        return status, out_headers, OwnedStream(gen(), lambda: self._close_http(sess))

    async def fetch_text(
        self,
        url: str,
        headers: dict[str, str],
        *,
        generation: int | None = None,
        source_id: str | None = None,
        max_connections: int | None = None,
    ) -> tuple[str, str]:
        self.ensure_running(generation)
        generation = self.generation
        async with self._hls_lock:
            self.ensure_running(generation)
            self._admit_source(source_id, max_connections)
            client = self._client_factory(timeout=20.0, headers=headers)
            sess = HttpSession(client, asyncio.current_task(), source_id=source_id)
            self._http.add(sess)
        try:
            resp = await client.get(url)
            sess.response = resp
            self.ensure_running(generation)
            if resp.status_code >= 400:
                raise UpstreamRefused(str(resp.status_code))
            return str(resp.url), resp.text
        finally:
            await self._close_http(sess)

    @staticmethod
    def rewrite_playlist(text: str, base_url: str, make_url: Callable[[str], str]) -> str:
        """Rewrite every URI in an HLS playlist so it flows through the proxy."""
        import re

        out = []
        for line in text.splitlines():
            s = line.strip()
            if s and not s.startswith("#"):
                out.append(make_url(urljoin(base_url, s)))
            elif 'URI="' in s:
                out.append(re.sub(r'URI="([^"]+)"', lambda m: f'URI="{make_url(urljoin(base_url, m.group(1)))}"', line))
            else:
                out.append(line)
        return "\n".join(out) + "\n"

    # ------------------------------------------------------------------ HLS remux
    @staticmethod
    def session_id(token_key: str) -> str:
        return hashlib.sha1(token_key.encode(), usedforsecurity=False).hexdigest()[:20]

    async def _drain_hls_stderr(self, sess: HlsSession) -> None:
        # Never retain/log raw ffmpeg stderr: it may contain upstream credentials.
        # Keep only the upstream HTTP status and whether a required stream was absent.
        tail = b""
        if sess.proc.stderr is not None:
            while chunk := await sess.proc.stderr.read(4096):
                sess.stderr_bytes = min(1_000_000, sess.stderr_bytes + len(chunk))
                if sess.label == "canvas" and b"matches no streams" in tail + chunk:
                    sess.missing_audio = True
                if sess.upstream_status is None:
                    found = UPSTREAM_STATUS.search(tail + chunk)
                    if found is not None:
                        sess.upstream_status = found.group(1).decode()
                tail = (tail + chunk)[-64:]

    async def _spawn_hls(
        self,
        key: str,
        sid: str,
        workdir: Path,
        attempts: list[tuple[str, list[str]]],
        *,
        source_id: str | None,
        buffered: bool = False,
        family: str | None = None,
        pin_key: str | None = None,
        lets_go: bool = False,
        generation: int | None = None,
    ) -> HlsSession:
        """Caller holds _hls_lock. Start ``attempts[0]``; the rest stay on the session as fallbacks."""
        (label, args), *fallbacks = attempts
        if generation is None:
            generation = self.generation

        def owned(proc: asyncio.subprocess.Process) -> HlsSession:
            sess = HlsSession(
                sid=sid,
                workdir=workdir,
                proc=proc,
                source_id=source_id,
                last_access=self._clock(),
                family=family,
                label=label,
                fallbacks=fallbacks,
                pin_key=pin_key,
                lets_go=lets_go and family is not None,
                last_segment=self._clock(),
                started=self._clock(),
                generation=generation,
            )
            sess.stderr_task = asyncio.create_task(self._drain_hls_stderr(sess))
            self._hls[key] = sess
            return sess

        spawn = asyncio.create_task(
            asyncio.create_subprocess_exec(*args, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE)
        )
        try:
            proc = await asyncio.shield(spawn)
        except BaseException:
            # Cancellation can race subprocess creation. Reconcile the owned
            # spawn before releasing its slot or removing its output directory.
            try:
                created = await spawn
            except Exception:
                if buffered:
                    self._buffer_stopped(key)
                    shutil.rmtree(workdir)
            else:
                # Failure to confirm termination retains the occupied slot.
                await self._stop_hls(key, expected=owned(created))
            raise
        return owned(proc)

    async def hls_session(
        self,
        key: str,
        url: str,
        headers: dict[str, str],
        *,
        live: bool,
        transcode: str,
        source_id: str | None = None,
        max_connections: int | None = None,
        generation: int | None = None,
        buffered: bool = False,
        pair_lease_id: str | None = None,
        vod: VodPlan | None = None,
        canvas_height: int | None = None,
        viewer: Viewer | None = None,
        pin_key: str | None = None,
        sid: str | None = None,
        lets_go: bool = False,
    ) -> HlsSession:
        """The running session for ``key``, started if there is none.

        ``sid`` names the session's directory and segment URLs when the key alone must not: a
        session that is stopped and started again under one key (a watch room after a seek) gets
        a new one each time, so no client mistakes the new segments for the old.

        ``lets_go``: a web VOD session whose viewer stops asking for segments is parked
        (``_park_hls``). Only for a client that carries on from where a closed playlist ends.
        """
        self.ensure_running(generation)
        generation = self.generation
        # ffmpeg asks for its input again on every seek inside the file (a Matroska index sits at
        # the end), so a file is opened by the URL of the upstream session this playback holds.
        source_url = url
        if pin_key:
            url = await self.pin(pin_key, source_url, headers)

        def attempts_for(target: str, outdir: Path) -> list[tuple[str, list[str]]]:
            if transcode == "canvas" or (vod is not None and vod.video == "canvas"):
                canvas_plan = vod or VodPlan(video="canvas", max_height=canvas_height)
                retain = (WATCHED_SEGMENTS if self.dvr.watched_session else MAX_SEGMENTS) if buffered else None
                return [
                    (
                        "canvas",
                        canvas_args(
                            self.ffmpeg, target, headers, outdir, live=live, vod=canvas_plan, retained_segments=retain
                        ),
                    ),
                    (
                        "canvas-silent",
                        canvas_args(
                            self.ffmpeg,
                            target,
                            headers,
                            outdir,
                            live=live,
                            vod=canvas_plan,
                            silent=True,
                            retained_segments=retain,
                        ),
                    ),
                ]
            if vod is not None:
                return vod_ffmpeg_attempts(self.ffmpeg, target, headers, outdir, vod, vaapi_device=self.vaapi_device)
            legacy = ffmpeg_args(
                self.ffmpeg,
                target,
                headers,
                outdir,
                live=live,
                transcode=transcode,
                vaapi_device=self.vaapi_device,
                buffered=buffered,
                segment_limit=WATCHED_SEGMENTS if self.dvr.watched_session else MAX_SEGMENTS,
                window=PAIR_SEGMENTS if pair_lease_id else LIVE_SEGMENTS,
            )
            return [("", legacy)]

        repinned = False
        reopens = 0
        capacity = max_connections or 0
        admission_deadline = self._clock() + HLS_ADMISSION_WAIT_S
        while True:
            async with self._hls_lock:
                self.ensure_running(generation)
                now = self._clock()
                if pair_lease_id:
                    lease = self._check_pair(pair_lease_id, key)
                    if lease.members[key] != source_id or capacity < 1 or self._source_use(source_id) > capacity:
                        raise Conflict("Provider capacity changed before startup.", code="multiview_capacity")
                elif any(key in lease.members for lease in self._pairs.values()):
                    raise Conflict("Channel is reserved by a multiview session.", code="source_busy")
                if vod is not None:
                    # A seek or an audio switch restarts this viewer's session: free its connection now.
                    for other_key, other in list(self._hls.items()):
                        if other_key != key and other.family == vod.family:
                            await self._stop_hls(other_key, expected=other)
                sess = self._hls.get(key)
                if sess is not None and (sess.proc.returncode is None or sess.complete):
                    if buffered and self.buffer_state(key).key != key:
                        raise Conflict(
                            "Live session already started without a buffer; restart it explicitly.",
                            code="buffer_session_active",
                        )
                    sess.last_access = now
                    break  # Same channel shares its process, including during startup.
                if sess is not None:
                    await self._stop_hls(key, expected=sess)
                peers = [(k, s) for k, s in self._hls.items() if source_id and s.source_id == source_id]
                for peer_key, peer in peers:
                    if peer.proc.returncode is not None and not peer.complete:
                        await self._stop_hls(peer_key, expected=peer)
                full = not pair_lease_id and capacity > 0 and self._source_use(source_id) >= capacity
                if full:
                    full = await self._evict_idle_hls(source_id, capacity, now)
                if not full:
                    name = sid or self.session_id(key)
                    if buffered:
                        if not live or vod is not None:
                            raise Conflict("DVR requires a live HLS stream.", code="buffer_unsupported")
                        workdir = self.buffer_state(key).reserve(key, name)
                    else:
                        workdir = self.transcode_dir / name
                        shutil.rmtree(workdir, ignore_errors=True)
                        workdir.mkdir(parents=True, exist_ok=True)
                    sess = await self._spawn_hls(
                        key,
                        name,
                        workdir,
                        attempts_for(url, workdir),
                        source_id=source_id,
                        buffered=buffered,
                        family=vod.family if vod is not None else None,
                        pin_key=pin_key,
                        lets_go=lets_go,
                        generation=generation,
                    )
                    break
                if now >= admission_deadline:
                    raise HlsSourceBusy("Source connection limit is occupied by another active channel")
            # Crucially release the lock so the existing viewer can refresh its lease.
            await self._sleep(min(0.25, max(0, admission_deadline - self._clock())))

        if viewer is not None:
            first = sess.viewers.get(viewer.profile_id)
            sess.viewers[viewer.profile_id] = (first[0] if first else viewer, self._clock())
            sess.watchers[(viewer.profile_id, viewer.session_id)] = (viewer.ref, self._clock())
        deadline = self._clock() + HLS_READY_TIMEOUT
        playlist = sess.workdir / "index.m3u8"
        while self._clock() < deadline:
            self.ensure_running(generation)
            current = self._hls.get(key)
            if current is not sess:
                if current is None and key in self._reopening:
                    # Another request of this playback is opening the channel again: wait for it.
                    await self._sleep(0.25)
                    continue
                # Another request for this session may already have moved it to its next encoder,
                # or started the channel again after the source refused it.
                if current is None or current.sid != sess.sid:
                    raise ConnectionError("HLS session stopped")
                sess = current
            sess.last_access = self._clock()  # An outstanding startup request is active.
            # With every audio track (``rendition_map``) ``index.m3u8`` is the picture alone: the
            # master playlist that joins it to the sound is what a player is given.
            joined = vod is None or not vod.audio_renditions or (sess.workdir / MASTER_PLAYLIST).exists()
            if joined and playlist.exists() and "#EXTINF" in playlist.read_text(errors="ignore"):
                return sess
            if sess.proc.returncode is not None:
                code = sess.proc.returncode
                if sess.stderr_task is not None:
                    # Let the drain read ffmpeg's last words: an upstream refusal is not an encoder failure.
                    with contextlib.suppress(Exception):
                        await asyncio.wait_for(asyncio.shield(sess.stderr_task), 0.5)
                if pin_key and url != source_url and not repinned and sess.upstream_status in PIN_EXPIRED:
                    # The panel no longer knows the pinned session: ask for a new one and start again, once.
                    repinned = True
                    async with self._hls_lock:
                        await self._stop_hls(key, expected=sess)
                    url = await self.pin(pin_key, source_url, headers, stale=url)
                    async with self._hls_lock:
                        self.ensure_running(generation)
                        if key not in self._hls:  # else another request of this playback restarted it
                            self._admit_source(source_id, max_connections)
                            sess.workdir.mkdir(parents=True, exist_ok=True)
                            watching, seen = sess.viewers, sess.watchers
                            fresh = attempts_for(url, sess.workdir)
                            tried = next((i for i, (label, _) in enumerate(fresh) if label == sess.label), 0)
                            sess = await self._spawn_hls(
                                key,
                                sess.sid,
                                sess.workdir,
                                fresh[tried:],
                                source_id=source_id,
                                family=sess.family,
                                pin_key=pin_key,
                                lets_go=lets_go,
                                generation=generation,
                            )
                            sess.viewers, sess.watchers = watching, seen
                    deadline = self._clock() + HLS_READY_TIMEOUT
                    continue
                refused = sess.upstream_status is not None and sess.upstream_status.startswith("5")
                if live and vod is None and refused and reopens < len(HLS_REOPEN_DELAYS_S):
                    # The source refused at once and nothing was produced: most likely it is still
                    # closing this channel for the stream we just let go. Ask again shortly. A pair
                    # keeps its place meanwhile (its reservation counts while the session is away).
                    wait = HLS_REOPEN_DELAYS_S[reopens]
                    reopens += 1
                    log.info(
                        "live source refused at start; asking again",
                        extra={"upstream_status": sess.upstream_status, "attempt": reopens, "source": source_id},
                    )
                    # While it is away ``release_replaced`` cannot find the session: it finds its
                    # watchers here, so a device that zaps away during the wait is not brought back.
                    leaving = sess.watchers
                    watched = bool(leaving)
                    self._reopening.setdefault(key, []).append(leaving)
                    try:
                        async with self._hls_lock:
                            await self._stop_hls(key, expected=sess)
                        await self._sleep(wait)
                        async with self._hls_lock:
                            self.ensure_running(generation)
                            if pair_lease_id:
                                self._check_pair(pair_lease_id, key)
                            started = self._hls.get(key)
                            if started is None and watched and not leaving:
                                # Everyone who asked for it has left: opening it now would hold a
                                # connection of the source for a channel nobody watches.
                                raise ConnectionError("HLS session stopped")
                            if started is None:
                                if not pair_lease_id:
                                    self._admit_source(source_id, max_connections)
                                if buffered:
                                    self.buffer_state(key).reserve(key, sess.sid)
                                else:
                                    sess.workdir.mkdir(parents=True, exist_ok=True)
                                fresh = attempts_for(url, sess.workdir)
                                tried = next((i for i, (label, _) in enumerate(fresh) if label == sess.label), 0)
                                started = await self._spawn_hls(
                                    key,
                                    sess.sid,
                                    sess.workdir,
                                    fresh[tried:],
                                    source_id=source_id,
                                    buffered=buffered,
                                    generation=generation,
                                )
                            # Whoever was waiting on the refused start is still watching this one.
                            started.viewers.update(sess.viewers)
                            started.watchers.update(sess.watchers)
                            sess = started
                    finally:
                        waiting = self._reopening[key]
                        # One entry per request doing so: two of them can hold the same refused session.
                        del waiting[next(i for i, w in enumerate(waiting) if w is leaving)]
                        if not waiting:
                            del self._reopening[key]
                    deadline = self._clock() + HLS_READY_TIMEOUT
                    continue
                async with self._hls_lock:
                    # Exit 0 with nothing written is an empty input, not an encoder that failed to start.
                    retry = code != 0 and bool(sess.fallbacks) and sess.upstream_status is None
                    retry = retry and self._hls.get(key) is sess
                    await self._stop_hls(key, expected=sess)
                    if retry and sess.fallbacks[0][0] == "canvas-silent":
                        retry = sess.missing_audio
                    if retry:
                        self.ensure_running(generation)
                        log.warning(
                            "transcode fallback", extra={"from": sess.label, "to": sess.fallbacks[0][0], "code": code}
                        )
                        if buffered:
                            self.buffer_state(key).reserve(key, sess.sid)
                        else:
                            sess.workdir.mkdir(parents=True, exist_ok=True)
                        watching, seen = sess.viewers, sess.watchers
                        sess = await self._spawn_hls(
                            key,
                            sess.sid,
                            sess.workdir,
                            sess.fallbacks,
                            source_id=source_id,
                            buffered=buffered,
                            family=sess.family,
                            pin_key=pin_key,
                            lets_go=lets_go,
                            generation=generation,
                        )
                        sess.viewers, sess.watchers = watching, seen
                        deadline = self._clock() + HLS_READY_TIMEOUT
                        continue
                if sess.upstream_status is not None:
                    raise UpstreamRefused(sess.upstream_status)
                raise ConnectionError(f"ffmpeg exited (code {code}; stderr bytes {sess.stderr_bytes})")
            await self._sleep(0.25)
        async with self._hls_lock:
            await self._stop_hls(key, expected=sess)
        raise TimeoutError("hls not ready")

    def hls_by_sid(self, sid: str) -> HlsSession | None:
        """The session a segment is asked of. Asking is the sign that its viewer is playing."""
        for s in self._hls.values():
            if s.sid == sid:
                s.last_access = s.last_segment = self._clock()
                return s
        return None

    def keep(self, key: str) -> None:
        """Do not reap ``key``'s session for idleness, nor give its connection to another viewer."""
        self._kept.add(key)

    async def stop_hls(self, key: str, *, forget: bool = False) -> None:
        """Stop one session by key. ``forget`` also ends its keep and drops the upstream session it pinned."""
        async with self._hls_lock:
            sess = self._hls.get(key)
            await self._stop_hls(key)
            if forget:
                self._kept.discard(key)
                if sess is not None:
                    self._forget_pin(sess)

    def hls_running(self, key: str) -> HlsSession | None:
        """``key``'s session while it is usable: ffmpeg running, or done with the whole file."""
        sess = self._hls.get(key)
        return sess if sess is not None and (sess.proc.returncode is None or sess.complete) else None

    async def _stop_hls(self, key: str, *, expected: HlsSession | None = None) -> None:
        """Caller holds _hls_lock, including throughout process termination."""
        sess = self._hls.get(key)
        if sess is None or (expected is not None and sess is not expected):
            return
        if sess.proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                sess.proc.terminate()
            try:
                await asyncio.wait_for(sess.proc.wait(), HLS_STOP_TIMEOUT_S)
            except TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    sess.proc.kill()
                await asyncio.wait_for(sess.proc.wait(), HLS_STOP_TIMEOUT_S)
                # A timeout leaves the slot occupied; never admit while an old upstream lives.
        self._hls.pop(key, None)
        if sess.stderr_task is not None:
            sess.stderr_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await sess.stderr_task
        try:
            shutil.rmtree(sess.workdir)
        except FileNotFoundError:
            pass
        except OSError:
            self._cleanup_pending.add(sess.workdir)
        finally:
            self._buffer_stopped(key)

    async def _park_hls(self, key: str, sess: HlsSession) -> None:
        """Caller holds _hls_lock. A paused film: stop ffmpeg, keep what it produced as a film that ends there.

        The connection to the source closes with ffmpeg. The playlist is closed too
        (``#EXT-X-ENDLIST``), so the player neither waits for more nor is told anything while it is
        paused; when it plays to that end it asks for a new session from there. A session that
        cannot be left in that state is stopped like any other, which costs the player a reconnect.
        """
        if sess.proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                sess.proc.terminate()
            try:
                await asyncio.wait_for(sess.proc.wait(), HLS_STOP_TIMEOUT_S)
            except TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    sess.proc.kill()
                with contextlib.suppress(TimeoutError):
                    await asyncio.wait_for(sess.proc.wait(), HLS_STOP_TIMEOUT_S)
        if sess.proc.returncode is None:
            await self._stop_hls(key, expected=sess)
            return
        playlist = sess.workdir / "index.m3u8"
        try:
            text = playlist.read_text(errors="ignore")
            if "#EXTINF" not in text:
                raise ValueError("nothing produced")
            if "#EXT-X-ENDLIST" not in text:
                # ffmpeg closes its playlist when asked to stop; one that was killed did not.
                closed = playlist.with_name("index.m3u8.parked")
                closed.write_text(text.rstrip("\n") + "\n#EXT-X-ENDLIST\n")
                closed.replace(playlist)
        except (OSError, ValueError):
            await self._stop_hls(key, expected=sess)
            return
        sess.parked = True
        log.info("paused film gave its connection back", extra={"mode": "hls"})

    async def _park_http(self, sess: HttpSession) -> None:
        """A paused film's transfer: close its upstream; ``passthrough`` opens it again when the client reads on."""
        sess.parked = True
        try:
            await self._close_http(sess)
        except Exception:
            # Still open upstream: it keeps its slot and is tried again on the next sweep.
            sess.parked = sess not in self._http
            return
        log.info("paused film gave its connection back", extra={"mode": "passthrough"})

    def buffer_state(self, key: str) -> DvrManager:
        return self._channel_buffers.get(key, self.dvr)

    @staticmethod
    def _buffer_failed(where: str, exc: Exception) -> None:
        # Stopping a buffered channel stops it for everyone watching: say why, so it can be found afterwards.
        log.warning(
            "buffered live session stopped",
            extra={"where": where, "err": type(exc).__name__, "reason": str(exc)[:200]},
        )

    def _buffer_stopped(self, key: str) -> None:
        state = self.buffer_state(key)
        state.stopped(key)
        self._buffer_channels.pop(key, None)
        if not state.pending:
            self._channel_buffers.pop(key, None)

    async def buffer_lease(
        self,
        key: str,
        profile: str,
        url: str,
        headers: dict[str, str],
        *,
        source_id: str,
        max_connections: int | None,
        generation: int | None,
        viewer: Viewer | None = None,
        channel_id: str | None = None,
        transcode: str = "none",
        canvas_height: int | None = None,
    ) -> dict[str, Any]:
        if not self.dvr.enabled:
            raise Conflict("Local recording is disabled.", code="recording_disabled")
        if sum(state.pending for state in set(self._channel_buffers.values())) >= 16:
            raise Conflict("DVR admission limit reached.", code="buffer_busy")
        state = self._channel_buffers.get(key)
        if state is None:
            state = self.dvr
            if self.dvr.watched_session and self.dvr in self._channel_buffers.values():
                state = self.dvr.another_channel()
            self._channel_buffers[key] = state
        tuned_at = state.now()
        state.pending += 1
        acquired = False
        lease = None
        try:
            sess = await self.hls_session(
                key,
                url,
                headers,
                live=True,
                transcode=transcode,
                source_id=source_id,
                max_connections=max_connections,
                generation=generation,
                buffered=True,
                canvas_height=canvas_height,
                viewer=viewer,
            )
            lease = state.join(key, profile, tuned_at)
            window = state.window(key, state.tuned_at.get(lease))
            if channel_id is not None:
                self._buffer_channels[key] = channel_id
            acquired = True
            return {"lease_id": lease, "session_id": sess.sid, "window": window}
        except BaseException:
            if lease is not None:
                state.leave(key, profile, lease)
            raise
        finally:
            state.pending -= 1
            if not acquired and not state.pending and not state.held(key):
                async with self._hls_lock:
                    if state.key == key:
                        await self._stop_hls(key)
                    if state.key != key:
                        self._channel_buffers.pop(key, None)

    async def buffer_release(self, key: str, profile: str, lease: str) -> None:
        async with self._hls_lock:
            self.buffer_state(key).leave(key, profile, lease)
            if self.buffer_state(key).key == key and not self.buffer_state(key).held(key):
                await self._stop_hls(key)

    async def retained_positions(self, channel_id: str, positions: list[Any]) -> list[bool]:
        async with self._hls_lock:
            candidates = [key for key, channel in self._buffer_channels.items() if channel == channel_id]
            segments = []
            for key in candidates:
                state = self.buffer_state(key)
                if state.held(key):
                    try:
                        state.refresh(key)
                    except (OSError, ValueError, ServiceError):
                        continue
                    segments.extend(state.segments)
            return [at is not None and any(s.start <= at < s.end for s in segments) for at in positions]

    async def buffer_window(self, key: str, lease: str | None = None) -> dict[str, Any]:
        async with self._hls_lock:
            try:
                state = self.buffer_state(key)
                return state.window(key, state.tuned_at.get(lease) if lease else None)
            except (ServiceError, OSError, ValueError) as exc:
                self._buffer_failed("window", exc)
                await self._stop_hls(key)
                raise

    async def buffer_manifest(self, key: str, at: Any = None, lease: str | None = None) -> str:
        async with self._hls_lock:
            try:
                state = self.buffer_state(key)
                return state.manifest(key, at, state.tuned_at.get(lease) if lease else None)
            except ServiceError as exc:
                if exc.code != "buffer_expired":
                    self._buffer_failed("manifest", exc)
                    await self._stop_hls(key)
                raise
            except (OSError, ValueError) as exc:
                self._buffer_failed("manifest", exc)
                await self._stop_hls(key)
                raise
