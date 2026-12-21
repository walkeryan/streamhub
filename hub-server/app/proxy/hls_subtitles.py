"""Text subtitles served beside a converted stream, as HLS WebVTT.

ffmpeg's own HLS subtitle segmenter cannot follow a transcode that starts part way into a film, so the
hub has ffmpeg write each subtitle track whole, as one growing WebVTT file in the film's own times
(``-copyts``), and slices it here: each subtitle segment holds the cues that begin during the picture
segment of the same number, stamped with ``X-TIMESTAMP-MAP`` so a player lines them up with the picture.
"""

from __future__ import annotations

import re
from dataclasses import dataclass

# ``sub_2.m3u8`` (track 2's playlist) and ``sub_2_00014.vtt`` (its slice for picture segment 14).
SUBTITLE_NAME = re.compile(r"^sub_(\d{1,2})(?:_(\d{5}))?\.(m3u8|vtt)$")
_TIME = re.compile(r"^(?:(\d+):)?(\d{1,2}):(\d{2})\.(\d{3})$")
_SEGMENT = re.compile(r"_(\d{5})\.(?:ts|m4s|mp4)$")
VTT_HEAD = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n"


@dataclass(frozen=True)
class Cue:
    start: float
    end: float
    block: str


@dataclass(frozen=True)
class Window:
    number: int
    start: float
    end: float


def _seconds(text: str) -> float | None:
    m = _TIME.match(text.strip())
    if m is None:
        return None
    hours, minutes, seconds, millis = m.groups()
    return int(hours or 0) * 3600 + int(minutes) * 60 + int(seconds) + int(millis) / 1000


def cues(vtt: str) -> list[Cue]:
    """The finished cues of a WebVTT file ffmpeg is still writing. ffmpeg writes each cue whole, the blank
    line before it and the line break after it, so only a last block not yet ending in a break is unfinished."""

    text = vtt.replace("\r\n", "\n")
    blocks = text.split("\n\n")
    if not text.endswith("\n"):
        blocks = blocks[:-1]  # the last block may be half written
    out: list[Cue] = []
    for raw in blocks:
        block = raw.strip("\n")
        lines = block.split("\n")
        timing = next((i for i, line in enumerate(lines) if "-->" in line), None)
        if timing is None:
            continue  # the WEBVTT header, a NOTE or a STYLE block
        left, _, right = lines[timing].partition("-->")
        start, end = _seconds(left), _seconds(right.strip().split(" ", 1)[0])
        if start is None or end is None or end < start:
            continue
        out.append(Cue(start, end, "\n".join(lines[timing:])))
    return out


def windows(index: str, start_s: float) -> list[Window]:
    """Each picture segment's number and time span, in the film's own times, from its media playlist."""

    out: list[Window] = []
    at = max(0.0, start_s)
    duration: float | None = None
    for line in index.splitlines():
        if line.startswith("#EXTINF:"):
            try:
                duration = float(line.split(":", 1)[1].split(",", 1)[0])
            except ValueError:
                duration = None
        elif line and not line.startswith("#"):
            m = _SEGMENT.search(line)
            if m is not None and duration is not None:
                out.append(Window(int(m.group(1)), at, at + duration))
                at += duration
            duration = None
    return out


def subtitle_playlist(index: str, n: int) -> str:
    """Track ``n``'s playlist: the picture's, with each segment's subtitle slice in its place."""

    lines = []
    for line in index.splitlines():
        if line.startswith("#EXT-X-MAP"):
            continue
        if line and not line.startswith("#"):
            m = _SEGMENT.search(line)
            if m is None:
                continue
            line = f"sub_{n}_{m.group(1)}.vtt"
        lines.append(line)
    return "\n".join(lines) + "\n"


def subtitle_segment(vtt: str, index: str, number: int, start_s: float) -> str | None:
    """The cues that begin during picture segment ``number`` (the first also takes those still showing when
    the film starts), or ``None`` when the playlist does not yet list that segment."""

    spans = windows(index, start_s)
    span = next((w for w in spans if w.number == number), None)
    if span is None:
        return None
    first = span is spans[0]
    picked = [
        c.block
        for c in cues(vtt)
        if (span.start <= c.start < span.end) or (first and c.start < span.start and c.end > span.start)
    ]
    return VTT_HEAD + "".join(f"\n{block}\n" for block in picked)
