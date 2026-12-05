"""Finding the stretch of audio that episodes of a season share: their opening theme or end credits.

Pure functions over audio fingerprints: lists of 32-bit integers, one per short step of audio, where
similar sound gives integers that differ in few bits. Two sources give them (``media_analysis``):
chromaprint (``fpcalc`` or ffmpeg's chromaprint muxer, a step of about 0.124 s) and, without it, a
fingerprint ffmpeg's own filters can make (``band_fingerprint``: 33 band energies a step of 0.125 s,
one bit per pair of neighbouring bands, set when their difference grew since the previous step).
Fingerprints of different kinds are never compared.

Matching two fingerprints: candidate alignments are found by votes (an item of one equal in either
16-bit half to an item of the other votes for that offset; values that are everywhere, such as
silence, do not vote), then each candidate is walked item by item and the longest run of similar
items, allowing short gaps, is the shared stretch. A season's episodes are each compared with a few
others and keep their longest stretch.
"""

from __future__ import annotations

import itertools
from collections import Counter, defaultdict
from collections.abc import Mapping, Sequence
from dataclasses import dataclass

CHROMAPRINT_ITEM_S = 4096 / 3 / 11025
BAND_ITEM_S = 0.125
# Items differing in at most this many of 32 bits are the same sound. Unrelated audio differs in
# about 16 bits of a band fingerprint, but in only 11 to 14 of a chromaprint one, so that is stricter.
BAND_MAX_BITS = 10
CHROMAPRINT_MAX_BITS = 6
# A stretch may carry on through this much dissimilar audio (a sound effect over the theme).
MAX_GAP_S = 3.5
# ...but must be mostly similar: at least this share of the items in any window of DENSITY_WINDOW_S.
# (Unrelated audio has a similar item now and then, ~2.5% of them, so gaps alone would chain those.)
DENSITY_WINDOW_S = 2.0
MIN_DENSITY = 0.5
# Values more common than this in one fingerprint (silence, a held tone) say nothing about alignment.
COMMON_SHARE = 0.01
CANDIDATE_SHIFTS = 8
MIN_VOTES = 3

INTRO_MIN_S = 15.0
INTRO_MAX_S = 150.0
CREDITS_MIN_S = 15.0
CREDITS_MAX_S = 600.0
# Each episode is compared with at most this many others of its season.
COMPARISONS = 3

# Band fingerprint (``band_fingerprint``): 33 bands from 250 Hz to 3.5 kHz, log spaced.
BANDS = 33
BAND_LOW_HZ = 250.0
BAND_HIGH_HZ = 3500.0
SILENCE_DB = -120.0


@dataclass(frozen=True, slots=True)
class Segment:
    """Where a shared stretch lies in each of the two fingerprints, in seconds from their start."""

    a_start: float
    a_end: float
    b_start: float
    b_end: float

    @property
    def length(self) -> float:
        return self.a_end - self.a_start


def band_centres() -> list[float]:
    ratio = BAND_HIGH_HZ / BAND_LOW_HZ
    return [BAND_LOW_HZ * ratio ** (i / (BANDS - 1)) for i in range(BANDS)]


def band_fingerprint(energies: Sequence[Sequence[float]]) -> list[int]:
    """One 32-bit item per step from per-step band energies in dB (``BANDS`` values each).

    Bit ``k`` is set when ``E[k] - E[k+1]`` rose since the previous step (Haitsma and Kalker's
    scheme), so it follows the shape of the spectrum, not the loudness.
    """
    out: list[int] = []
    prev: Sequence[float] | None = None
    for row in energies:
        if len(row) != BANDS:
            continue
        if prev is None:
            prev = row
            continue
        value = 0
        for k in range(BANDS - 1):
            if (row[k] - row[k + 1]) - (prev[k] - prev[k + 1]) > 0:
                value |= 1 << k
        out.append(value)
        prev = row
    return out


def _common(fp: Sequence[int]) -> set[int]:
    limit = max(4, int(len(fp) * COMMON_SHARE))
    common = {v for v, n in Counter(fp).items() if n > limit}
    return common | {0, 0xFFFFFFFF}


def candidate_shifts(a: Sequence[int], b: Sequence[int], limit: int = CANDIDATE_SHIFTS) -> list[int]:
    """Offsets ``s`` (item ``i`` of ``a`` against item ``i - s`` of ``b``) most worth a closer look."""
    skip = _common(a) | _common(b)
    lo: dict[int, list[int]] = defaultdict(list)
    hi: dict[int, list[int]] = defaultdict(list)
    for i, v in enumerate(a):
        if v not in skip:
            lo[v & 0xFFFF].append(i)
            hi[v >> 16].append(i)
    votes: Counter[int] = Counter()
    for j, v in enumerate(b):
        if v in skip:
            continue
        for i in {*lo.get(v & 0xFFFF, ()), *hi.get(v >> 16, ())}:
            votes[i - j] += 1
    # Neighbouring offsets are the same alignment seen with a little jitter.
    smoothed: Counter[int] = Counter()
    for s, n in votes.items():
        smoothed[s] = n + votes.get(s - 1, 0) + votes.get(s + 1, 0)
    out: list[int] = []
    for s, n in smoothed.most_common():
        if n < MIN_VOTES or len(out) >= limit:
            break
        if all(abs(s - t) > 1 for t in out):
            out.append(s)
    return out


def _longest_run(similar: Sequence[bool], max_gap: int) -> tuple[int, int] | None:
    """(first, last) index of the longest run of ``True`` with at most ``max_gap`` ``False`` in a row inside."""
    best: tuple[int, int] | None = None
    start = last = -1
    for i, ok in enumerate(similar):
        if not ok:
            continue
        if start < 0 or i - last - 1 > max_gap:
            start = i
        last = i
        if best is None or last - start > best[1] - best[0]:
            best = (start, last)
    return best


def _dense(similar: Sequence[bool], window: int) -> list[bool]:
    """Items inside a window (centred on them) in which at least ``MIN_DENSITY`` of the items are similar."""
    sums = [0, *itertools.accumulate(int(x) for x in similar)]
    half = window // 2
    n = len(similar)
    out = []
    for i in range(n):
        lo, hi = max(0, i - half), min(n, i + half + 1)
        out.append(similar[i] and (sums[hi] - sums[lo]) >= MIN_DENSITY * (hi - lo))
    return out


def best_segment(
    a: Sequence[int],
    b: Sequence[int],
    item_s: float,
    *,
    min_s: float = INTRO_MIN_S,
    max_s: float = INTRO_MAX_S,
    max_bits: int = BAND_MAX_BITS,
) -> Segment | None:
    """The longest stretch ``a`` and ``b`` share, between ``min_s`` and ``max_s`` long, or None."""
    if not a or not b:
        return None
    skip = _common(a) | _common(b)
    max_gap = round(MAX_GAP_S / item_s)
    window = max(1, round(DENSITY_WINDOW_S / item_s))
    best: Segment | None = None
    for s in candidate_shifts(a, b):
        first = max(0, s)
        last = min(len(a), len(b) + s)
        if last - first <= 0:
            continue
        similar = [a[i] not in skip and (a[i] ^ b[i - s]).bit_count() <= max_bits for i in range(first, last)]
        run = _longest_run(_dense(similar, window), max_gap)
        if run is None:
            continue
        # The run's ends are the outermost items that are similar themselves.
        lo, hi = run
        while lo < hi and not similar[lo]:
            lo += 1
        while hi > lo and not similar[hi]:
            hi -= 1
        run = (lo, hi)
        i0, i1 = first + run[0], first + run[1] + 1
        seg = Segment(i0 * item_s, i1 * item_s, (i0 - s) * item_s, (i1 - s) * item_s)
        if not min_s <= seg.length <= max_s:
            continue
        if best is None or seg.length > best.length:
            best = seg
    return best


def _partners(keys: Sequence[str], index: int, count: int) -> list[str]:
    """The episodes nearest ``keys[index]`` in order, alternating after and before it."""
    out: list[str] = []
    for d in itertools.count(1):
        if len(out) >= count or (index + d >= len(keys) and index - d < 0):
            break
        for j in (index + d, index - d):
            if 0 <= j < len(keys) and len(out) < count:
                out.append(keys[j])
    return out


def shared_segments(
    fingerprints: Mapping[str, Sequence[int]],
    item_s: float,
    *,
    min_s: float = INTRO_MIN_S,
    max_s: float = INTRO_MAX_S,
    comparisons: int = COMPARISONS,
    max_bits: int = BAND_MAX_BITS,
) -> dict[str, tuple[float, float]]:
    """Each episode's (start, end) in seconds of the stretch it shares with another of its season.

    ``fingerprints`` in episode order. An episode that shares nothing long enough is left out.
    """
    keys = list(fingerprints)
    found: dict[str, tuple[float, float]] = {}
    done: dict[tuple[int, int], Segment | None] = {}
    for i, key in enumerate(keys):
        for other in _partners(keys, i, comparisons):
            j = keys.index(other)
            # Each pair is matched once, the earlier episode as ``a``.
            pair = (min(i, j), max(i, j))
            if pair not in done:
                a, b = fingerprints[keys[pair[0]]], fingerprints[keys[pair[1]]]
                done[pair] = best_segment(a, b, item_s, min_s=min_s, max_s=max_s, max_bits=max_bits)
            seg = done[pair]
            if seg is None:
                continue
            mine = (seg.a_start, seg.a_end) if i < j else (seg.b_start, seg.b_end)
            if key not in found or mine[1] - mine[0] > found[key][1] - found[key][0]:
                found[key] = mine
    return found
