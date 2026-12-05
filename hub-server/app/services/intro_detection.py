"""Intro and credits markers for episodes whose source has none (``media_analysis``).

Per episode the audio of the first ``INTRO_WINDOW_S`` and of the last ``CREDITS_WINDOW_S`` is
fingerprinted (ffmpeg decodes it to mono PCM; chromaprint's ``fpcalc`` fingerprints it, or, without
fpcalc, ffmpeg's own band filters give ``intro_match.band_fingerprint``'s kind). The fingerprints are
kept, and per season ``intro_match.shared_segments`` finds the stretch each episode shares with
others: at the start that is the opening theme (an intro marker), at the end the credits (from
where the shared stretch starts to the end of the file).
"""

from __future__ import annotations

import base64
import json
import math
import shutil
import sys
from array import array
from dataclasses import dataclass
from typing import Any

from app.services import intro_match
from app.services.ffmpeg_jobs import Job, ToolFailed, input_args

INTRO_WINDOW_S = 600
CREDITS_WINDOW_S = 300
# Shorter files are not looked at for credits: the two windows would overlap most of them.
CREDITS_MIN_DURATION_S = 15 * 60
# An intro starting this close to the beginning starts at the beginning.
INTRO_SNAP_S = 2.0
WINDOW_TIMEOUT_S = 15 * 60.0
CHROMAPRINT = "chromaprint"
BANDS = "bands"
SAMPLE_RATE = 11025
BAND_RATE = 8000
BAND_STEP = int(BAND_RATE * intro_match.BAND_ITEM_S)


def item_seconds(kind: str) -> float:
    return intro_match.CHROMAPRINT_ITEM_S if kind == CHROMAPRINT else intro_match.BAND_ITEM_S


def max_bits(kind: str) -> int:
    return intro_match.CHROMAPRINT_MAX_BITS if kind == CHROMAPRINT else intro_match.BAND_MAX_BITS


def encode(fp: list[int]) -> str:
    data = array("I", fp)
    if sys.byteorder != "little":
        data.byteswap()
    return base64.b64encode(data.tobytes()).decode()


def decode(text: Any) -> list[int]:
    if not isinstance(text, str) or not text:
        return []
    try:
        data = array("I")
        data.frombytes(base64.b64decode(text))
    except ValueError:
        return []
    if sys.byteorder != "little":
        data.byteswap()
    return list(data)


def _seek(start_s: float) -> list[str]:
    return ["-ss", f"{start_s:.3f}"] if start_s > 0 else []


def pcm_args(ffmpeg: str, url: str, headers: dict[str, str], start_s: float, length_s: float) -> list[str]:
    """Mono 16-bit PCM at ``SAMPLE_RATE`` of ``length_s`` from ``start_s``, on stdout."""
    return [
        ffmpeg,
        "-v",
        "error",
        "-hide_banner",
        "-nostdin",
        *input_args(url, headers),
        *_seek(start_s),
        "-i",
        url,
        "-t",
        str(int(length_s)),
        "-map",
        "0:a:0",
        "-vn",
        "-sn",
        "-dn",
        "-ac",
        "1",
        "-ar",
        str(SAMPLE_RATE),
        "-f",
        "s16le",
        "pipe:1",
    ]


def fpcalc_args(fpcalc: str, length_s: float) -> list[str]:
    return [
        fpcalc,
        "-raw",
        "-json",
        "-rate",
        str(SAMPLE_RATE),
        "-channels",
        "1",
        "-format",
        "s16le",
        "-length",
        str(int(length_s) + 1),
        "-",
    ]


def band_graph() -> str:
    """Band energies per step: the audio split into ``intro_match.BANDS`` band-passed channels whose
    RMS levels ``astats`` prints for every ``BAND_STEP`` samples."""
    n = intro_match.BANDS
    centres = intro_match.band_centres()
    split = "".join(f"[s{i}]" for i in range(n))
    bands = ";".join(f"[s{i}]bandpass=f={f:.0f}:width_type=q:w=8[b{i}]" for i, f in enumerate(centres))
    merged = "".join(f"[b{i}]" for i in range(n))
    return (
        f"aresample={BAND_RATE},aformat=channel_layouts=mono,asetnsamples=n={BAND_STEP}:p=0,asplit={n}{split};"
        f"{bands};{merged}amerge=inputs={n},"
        "astats=metadata=1:reset=1:measure_perchannel=RMS_level:measure_overall=none,"
        "ametadata=print:file=pipe\\\\:1"
    )


def band_args(ffmpeg: str, url: str, headers: dict[str, str], start_s: float, length_s: float) -> list[str]:
    return [
        ffmpeg,
        "-v",
        "error",
        "-hide_banner",
        "-nostdin",
        *input_args(url, headers),
        *_seek(start_s),
        "-i",
        url,
        "-t",
        str(int(length_s)),
        "-map",
        "0:a:0",
        "-vn",
        "-sn",
        "-dn",
        "-filter:a",
        band_graph(),
        "-f",
        "null",
        "-",
    ]


def parse_band_levels(text: str) -> list[list[float]]:
    """``ametadata=print`` output to one row of ``BANDS`` levels (dB) per step."""
    n = intro_match.BANDS
    rows: list[list[float]] = []
    current: list[float] | None = None
    for line in text.splitlines():
        if line.startswith("frame:"):
            current = [math.nan] * n
            rows.append(current)
        elif current is not None and line.startswith("lavfi.astats.") and ".RMS_level=" in line:
            channel, _, value = line[len("lavfi.astats.") :].partition(".RMS_level=")
            try:
                k, level = int(channel) - 1, float(value)
            except ValueError:
                continue
            if 0 <= k < n:
                current[k] = level if math.isfinite(level) else intro_match.SILENCE_DB
    return [[intro_match.SILENCE_DB if math.isnan(v) else v for v in row] for row in rows]


def parse_fpcalc(out: bytes) -> list[int]:
    try:
        found = json.loads(out)
    except ValueError as exc:
        raise ToolFailed("fpcalc output") from exc
    fp = found.get("fingerprint") if isinstance(found, dict) else None
    if not isinstance(fp, list) or not all(isinstance(v, int) for v in fp):
        raise ToolFailed("fpcalc output")
    return [v & 0xFFFFFFFF for v in fp]


class Fingerprinter:
    def __init__(self, ffmpeg: str, fpcalc: str | None) -> None:
        self._ffmpeg = ffmpeg
        self._fpcalc = fpcalc if fpcalc and shutil.which(fpcalc) else None

    @property
    def kind(self) -> str:
        return CHROMAPRINT if self._fpcalc else BANDS

    async def window(self, job: Job, url: str, headers: dict[str, str], start_s: float, length_s: float) -> list[int]:
        """The fingerprint of ``length_s`` of audio from ``start_s`` (fewer items if the file ends)."""
        if self._fpcalc:
            out = await job.pipe(
                pcm_args(self._ffmpeg, url, headers, start_s, length_s),
                fpcalc_args(self._fpcalc, length_s),
                WINDOW_TIMEOUT_S,
            )
            return parse_fpcalc(out)
        out = await job.run(band_args(self._ffmpeg, url, headers, start_s, length_s), WINDOW_TIMEOUT_S)
        return intro_match.band_fingerprint(parse_band_levels(out.decode("utf-8", "replace")))


@dataclass(slots=True)
class EpisodePrint:
    """What is kept of one episode for its season's comparison."""

    key: str
    kind: str
    intro: list[int]
    credits: list[int]
    credits_offset_s: float
    duration_ms: int | None


def season_markers(episodes: list[EpisodePrint]) -> dict[str, list[dict[str, Any]]]:
    """Each episode's markers (``[{type, start_ms, end_ms}]``, possibly empty), from the shared stretches.

    ``episodes`` in episode order and of one fingerprint kind.
    """
    out: dict[str, list[dict[str, Any]]] = {e.key: [] for e in episodes}
    if len(episodes) < 2:
        return out
    kind = episodes[0].kind
    item_s, bits = item_seconds(kind), max_bits(kind)
    intros = intro_match.shared_segments(
        {e.key: e.intro for e in episodes if e.intro},
        item_s,
        min_s=intro_match.INTRO_MIN_S,
        max_s=intro_match.INTRO_MAX_S,
        max_bits=bits,
    )
    with_credits = {e.key: e.credits for e in episodes if e.credits and e.duration_ms}
    credits = intro_match.shared_segments(
        with_credits, item_s, min_s=intro_match.CREDITS_MIN_S, max_s=intro_match.CREDITS_MAX_S, max_bits=bits
    )
    for e in episodes:
        if e.key in intros:
            start, end = intros[e.key]
            if start < INTRO_SNAP_S:
                start = 0.0
            out[e.key].append({"type": "intro", "start_ms": int(start * 1000), "end_ms": int(end * 1000)})
        if e.key in credits and e.duration_ms:
            start_ms = int((e.credits_offset_s + credits[e.key][0]) * 1000)
            if start_ms < e.duration_ms:
                out[e.key].append({"type": "credits", "start_ms": start_ms, "end_ms": e.duration_ms})
    return out
