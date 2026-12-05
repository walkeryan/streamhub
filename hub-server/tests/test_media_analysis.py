"""Scrub previews and intro/credits markers the hub makes itself (``services/media_analysis``).

The matching logic is tested on made-up fingerprints; the ffmpeg and fpcalc parts on media generated
with ffmpeg's lavfi sources (tones and colours), skipped where the tools are not installed. Every
title, source and address here is made up.
"""

from __future__ import annotations

import io
import random
import shutil
import subprocess
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import pytest
from PIL import Image
from sqlalchemy import select, update

from app.infra.models import MediaAnalysis as Entry
from app.infra.models import Progress, Source, Title
from app.services import intro_detection, intro_match
from app.services.errors import Conflict, NotFound
from app.services.ffmpeg_jobs import Job, Stopped, low_priority
from app.services.intro_detection import EpisodePrint, Fingerprinter
from app.services.media_analysis import CONTINUE, PLAYED, RECENT, season_key
from app.services.scrub_previews import INTERVAL_MS, PreviewMaker, pack_bif, preview_args, preview_key
from app.services.thumbnails import parse_bif
from tests.conftest import Api

MANAGER = "http://manager.example.test"
MIN = 60_000
FFMPEG = shutil.which("ffmpeg")
FPCALC = shutil.which("fpcalc")
needs_ffmpeg = pytest.mark.skipif(FFMPEG is None, reason="ffmpeg is not installed")


# ---------------------------------------------------------------- matching (pure)
def noise(n: int, seed: int) -> list[int]:
    rnd = random.Random(seed)
    return [rnd.getrandbits(32) for _ in range(n)]


def blur(fp: list[int], seed: int, bits: int = 3) -> list[int]:
    """The same sound heard again: a few bits of every item flipped."""
    rnd = random.Random(seed)
    out = []
    for v in fp:
        for _ in range(rnd.randint(0, bits)):
            v ^= 1 << rnd.randrange(32)
        out.append(v)
    return out


ITEM = intro_match.BAND_ITEM_S


def seconds(n: float) -> int:
    return round(n / ITEM)


def episode(theme: list[int], before_s: float, seed: int, total_s: float = 300) -> list[int]:
    head = noise(seconds(before_s), seed)
    tail = noise(seconds(total_s) - len(head) - len(theme), seed + 1000)
    return head + blur(theme, seed) + tail


def test_a_shared_stretch_is_found_where_it_lies_in_each() -> None:
    theme = noise(seconds(40), 1)
    a, b = episode(theme, 20, 2), episode(theme, 65, 3)
    seg = intro_match.best_segment(a, b, ITEM)
    assert seg is not None
    assert abs(seg.a_start - 20) < 0.5 and abs(seg.a_end - 60) < 0.5
    assert abs(seg.b_start - 65) < 0.5 and abs(seg.b_end - 105) < 0.5


def test_unrelated_audio_and_silence_share_nothing() -> None:
    assert intro_match.best_segment(noise(2000, 1), noise(2000, 2), ITEM) is None
    silence = [0] * 1000
    assert intro_match.best_segment(silence + noise(500, 3), silence + noise(500, 4), ITEM) is None
    assert intro_match.best_segment([], noise(10, 1), ITEM) is None


def test_too_short_or_too_long_stretches_are_not_intros() -> None:
    short = noise(seconds(8), 5)
    assert intro_match.best_segment(episode(short, 10, 6), episode(short, 30, 7), ITEM) is None
    long_theme = noise(seconds(200), 8)
    a, b = episode(long_theme, 5, 9, 400), episode(long_theme, 15, 10, 400)
    assert intro_match.best_segment(a, b, ITEM) is None
    assert intro_match.best_segment(a, b, ITEM, max_s=intro_match.CREDITS_MAX_S) is not None


def test_a_sound_effect_over_the_theme_does_not_split_it() -> None:
    theme = noise(seconds(40), 11)
    a = episode(theme, 10, 12)
    b = episode(theme, 10, 13)
    start = seconds(10) + seconds(18)
    b[start : start + seconds(2)] = noise(seconds(2), 14)  # two seconds of something else
    seg = intro_match.best_segment(a, b, ITEM)
    assert seg is not None and abs(seg.length - 40) < 0.5


def test_each_episode_of_a_season_gets_its_own_side() -> None:
    theme = noise(seconds(30), 20)
    starts = {"e1": 0.0, "e2": 45.0, "e3": 12.0, "e4": 90.0}
    fps = {k: episode(theme, s, 21 + i) for i, (k, s) in enumerate(starts.items())}
    fps["e5"] = noise(seconds(300), 99)  # an episode without the theme
    found = intro_match.shared_segments(fps, ITEM)
    assert set(found) == set(starts)
    for key, start in starts.items():
        assert abs(found[key][0] - start) < 0.5 and abs(found[key][1] - start - 30) < 0.5


def test_partners_are_the_nearest_episodes() -> None:
    keys = ["a", "b", "c", "d", "e"]
    assert intro_match._partners(keys, 0, 3) == ["b", "c", "d"]
    assert intro_match._partners(keys, 2, 3) == ["d", "b", "e"]
    assert intro_match._partners(["a"], 0, 3) == []


def test_band_fingerprint_follows_the_spectrum_shape_not_loudness() -> None:
    rnd = random.Random(3)
    rows = [[rnd.uniform(-60, -20) for _ in range(intro_match.BANDS)] for _ in range(50)]
    louder = [[v + 12 for v in row] for row in rows]
    fp = intro_match.band_fingerprint(rows)
    assert len(fp) == 49 and fp == intro_match.band_fingerprint(louder)
    assert intro_match.band_fingerprint([[1.0, 2.0]]) == []


def test_band_levels_parse_with_silence() -> None:
    text = "frame:0    pts:0       pts_time:0\n"
    text += "".join(f"lavfi.astats.{k + 1}.RMS_level={-30 - k}\n" for k in range(intro_match.BANDS))
    text += "frame:1    pts:1000    pts_time:0.125\nlavfi.astats.1.RMS_level=-inf\n"
    rows = intro_detection.parse_band_levels(text)
    assert rows[0][:2] == [-30.0, -31.0] and rows[1][0] == intro_match.SILENCE_DB
    assert rows[1][5] == intro_match.SILENCE_DB


def test_fingerprints_survive_storage() -> None:
    fp = [*noise(100, 1), 0, 0xFFFFFFFF]
    assert intro_detection.decode(intro_detection.encode(fp)) == fp
    assert intro_detection.decode(None) == [] and intro_detection.decode("!!") == []


def test_season_markers_snap_intros_and_run_credits_to_the_end() -> None:
    theme, credits = noise(seconds(30), 40), noise(seconds(60), 41)
    prints = []
    for i, start in enumerate((1.0, 40.0, 70.0)):
        end_window = noise(seconds(100 + 10 * i), 50 + i) + blur(credits, 60 + i) + noise(seconds(20), 70 + i)
        prints.append(
            EpisodePrint(
                key=f"e{i}",
                kind=intro_detection.BANDS,
                intro=episode(theme, start, 30 + i),
                credits=end_window,
                credits_offset_s=2400.0,
                duration_ms=2700 * 1000,
            )
        )
    markers = intro_detection.season_markers(prints)
    intro0 = markers["e0"][0]
    assert intro0["type"] == "intro" and intro0["start_ms"] == 0 and abs(intro0["end_ms"] - 31_000) < 600
    credits1 = markers["e1"][1]
    assert credits1["type"] == "credits" and credits1["end_ms"] == 2700 * 1000
    assert abs(credits1["start_ms"] - (2400 + 110) * 1000) < 600
    assert intro_detection.season_markers(prints[:1]) == {"e0": []}


# ---------------------------------------------------------------- previews (pure)
def test_bif_packing_round_trips_through_the_thumbnail_reader() -> None:
    frames = [b"\xff\xd8one", b"\xff\xd8two", b"\xff\xd8three"]
    bif = parse_bif(pack_bif(frames))
    assert bif.interval_ms == INTERVAL_MS and bif.times_ms == [0, 10_000, 20_000]
    assert bif.frame(0) == frames[0] and bif.frame(19_999) == frames[1] and bif.frame(99_000) == frames[2]


def test_preview_arguments_decode_key_frames_only_and_pass_headers() -> None:
    args = preview_args("ffmpeg", "http://h/f.mkv", {"User-Agent": "UA", "Referer": "r"}, "/w/%06d.jpg")
    assert args[args.index("-skip_frame") + 1] == "nokey" and args.index("-skip_frame") < args.index("-i")
    assert args[args.index("-user_agent") + 1] == "UA" and "Referer: r\r\n" in args
    assert "fps=1000/10000" in args[args.index("-vf") + 1] and "tonemap" not in args[args.index("-vf") + 1]
    hdr = preview_args("ffmpeg", "/f.mkv", {}, "/w/%06d.jpg", tonemap=True)
    assert "tonemap" in hdr[hdr.index("-vf") + 1] and "-rw_timeout" not in hdr


def test_tools_run_at_the_lowest_priority() -> None:
    argv = low_priority(["ffmpeg", "-i", "x"])
    assert argv[-3:] == ["ffmpeg", "-i", "x"]
    if shutil.which("nice"):
        assert argv[:3] == ["nice", "-n", "19"]


# ---------------------------------------------------------------- giving way to viewers
async def test_background_work_gives_way_to_anyone_the_limit_would_turn_away(api: Api) -> None:
    proxy = api.c.proxy
    stopped: list[str] = []
    # Nothing else may take the source's only connection while the work holds it... except that the
    # work is stopped and the connection counted free the moment a probe (or viewer) needs it.
    async with proxy.background_slot("src", 1, lambda: stopped.append("bg")), proxy.probe_slot("src", 1):
        assert stopped == ["bg"]
        with pytest.raises(Conflict):
            async with proxy.background_slot("src", 1, lambda: None):
                pass
    # Unlimited sources: no one is stopped.
    async with proxy.background_slot("other", None, lambda: stopped.append("x")), proxy.probe_slot("other", None):
        pass
    assert stopped == ["bg"]


async def test_a_stopped_job_ends_its_process_and_says_so() -> None:
    if not shutil.which("sleep"):
        pytest.skip("no sleep binary")
    job = Job()
    import asyncio

    task = asyncio.ensure_future(job.run(["sleep", "30"], 60))
    await asyncio.sleep(0.2)
    job.stop()
    with pytest.raises(Stopped):
        await asyncio.wait_for(task, 5)


# ---------------------------------------------------------------- the queue and the descriptor
class FakeMaker:
    def __init__(self) -> None:
        self.calls: list[str] = []
        self.fail: Exception | None = None

    async def make(self, job: Job, url: str, headers: dict[str, str], *, hdr: bool = False) -> tuple[bytes, int]:
        self.calls.append(url)
        if self.fail is not None:
            raise self.fail
        return pack_bif([b"\xff\xd8a", b"\xff\xd8b"]), 2


class FakePrints:
    """Fingerprints from a table: (ext id, window start) -> items."""

    kind = intro_detection.BANDS

    def __init__(self, table: dict[tuple[str, float], list[int]]) -> None:
        self.table = table
        self.calls: list[tuple[str, float]] = []

    async def window(self, job: Job, url: str, headers: dict[str, str], start_s: float, length_s: float) -> list[int]:
        ext = url.rsplit("/", 1)[1].split(".")[0]
        self.calls.append((ext, start_s))
        return self.table.get((ext, start_s), noise(100, 7))


class OpensFiles:
    available = True

    async def run(self, url: str, headers: dict[str, str]) -> None:
        raise AssertionError("nothing here probes")


async def library(api: Api, *rows: Title) -> None:
    await api.accept_disclaimer()
    cfg = {"server_url": MANAGER, "username": "alice", "password": "s3cret"}
    async with api.c.db.session() as s:
        s.add(Source(id="iptv", type="xtream", name="Manager", config_enc=api.c.crypto.encrypt_json(cfg)))
        await s.flush()
        s.add(Title(source_id="iptv", ext_id="7", kind="movie", title="The Mill", duration_ms=90 * MIN, extra={}))
        s.add_all(rows)
        await s.commit()


def ep(number: int, *, season: int = 1, duration_ms: int = 45 * MIN) -> Title:
    return Title(
        source_id="iptv",
        ext_id=f"{season}{number:02d}",
        kind="episode",
        title=f"Episode {number}",
        parent_ext_id="show",
        season_number=season,
        episode_number=number,
        duration_ms=duration_ms,
        extra={"ext": "mkv"},
    )


@pytest.fixture
async def wired(api: Api, monkeypatch: pytest.MonkeyPatch) -> AsyncIterator[dict[str, Any]]:
    """Analysis wired as in production, with ffmpeg's work stubbed."""
    c = api.c
    maker, prints = FakeMaker(), FakePrints({})
    monkeypatch.setattr(c.playback, "probe", OpensFiles())
    monkeypatch.setattr(c.analysis, "available", True)
    monkeypatch.setattr(c.analysis, "open_file", c.playback.open_for_analysis)
    monkeypatch.setattr(c.analysis, "source_extras", c.playback.source_extras)
    monkeypatch.setattr(c.analysis, "_previews", maker)
    monkeypatch.setattr(c.analysis, "_fingerprinter", prints)
    yield {"maker": maker, "prints": prints}


async def entries(api: Api) -> dict[tuple[str, str], Entry]:
    async with api.c.db.session() as s:
        return {(e.ext_id, e.kind): e for e in (await s.execute(select(Entry))).scalars()}


async def drain(api: Api, limit: int = 50) -> int:
    ran = 0
    while ran < limit and await api.c.analysis.run_once():
        ran += 1
    return ran


async def resolve(api: Api, ref: str) -> dict[str, Any]:
    r = await api.post("/playback/resolve", json={"id": ref, "client": "android_tv"})
    assert r.status_code == 200, r.text
    return dict(r.json())


async def settle(api: Api) -> None:
    import asyncio

    await asyncio.gather(*api.c.analysis._background)


async def test_playing_a_film_queues_previews_that_then_serve_as_its_thumbnails(
    api: Api, wired: dict[str, Any]
) -> None:
    await library(api)
    d = await resolve(api, "lib:iptv:7")
    assert d["thumbnails"] is None and d["markers"] == []
    await settle(api)
    queued = await entries(api)
    assert set(queued) == {("7", "previews")}  # a film has no intro to find
    assert queued[("7", "previews")].priority == PLAYED
    assert await drain(api) == 1
    # Read from the file's own URL, at no viewer's expense.
    assert wired["maker"].calls == [f"{MANAGER}/movie/alice/s3cret/7.mp4"]
    done = (await entries(api))[("7", "previews")]
    assert done.state == "done" and done.data["interval_ms"] == INTERVAL_MS and done.data["frames"] == 2
    d = await resolve(api, "lib:iptv:7")
    assert d["thumbnails"]["interval_ms"] == INTERVAL_MS
    url = d["thumbnails"]["url"]
    assert url.startswith("http://hub.test/api/v1/thumbnails/") and "s3cret" not in url
    r = await api.client.get(url.removeprefix("http://hub.test"), params={"ms": 12_000})
    assert r.status_code == 200 and r.content == b"\xff\xd8b" and r.headers["content-type"] == "image/jpeg"
    # Asked again: nothing more is queued or made.
    await settle(api)
    assert await drain(api) == 0 and len(wired["maker"].calls) == 1


async def test_a_preview_the_cache_dropped_is_made_again(api: Api, wired: dict[str, Any]) -> None:
    await library(api)
    await api.c.analysis.request([await api.c.catalog.title_row("iptv", "7")], ["previews"], RECENT)
    await drain(api)
    path = api.c.analysis._store._path("iptv", preview_key("7"))
    path.unlink()
    d = await resolve(api, "lib:iptv:7")
    assert d["thumbnails"] is None
    entry = (await entries(api))[("7", "previews")]
    assert entry.state == "queued" and entry.priority == PLAYED
    await drain(api)
    assert len(wired["maker"].calls) == 2 and path.exists()


async def test_busy_sources_failures_and_unopenable_files(
    api: Api, wired: dict[str, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    await library(api)
    film = await api.c.catalog.title_row("iptv", "7")
    analysis = api.c.analysis
    assert film is not None

    @asynccontextmanager
    async def busy(source_id: str, ext_id: str, stop: Any) -> AsyncIterator[tuple[str, dict[str, str]]]:
        raise Conflict("Source connection limit is occupied.", code="source_busy")
        yield ("", {})

    monkeypatch.setattr(analysis, "open_file", busy)
    await analysis.request([film], ["previews"], CONTINUE)
    assert await drain(api) == 1
    entry = (await entries(api))[("7", "previews")]
    # Every connection was in use: tried again later, not counted as a failure.
    assert entry.state == "queued" and entry.attempts == 0 and entry.error == "source_busy"
    assert entry.next_try_at is not None and await drain(api) == 0

    monkeypatch.setattr(analysis, "open_file", api.c.playback.open_for_analysis)
    wired["maker"].fail = RuntimeError("ffmpeg broke")
    for _ in range(3):
        async with api.c.db.session() as s:
            await s.execute(update(Entry).values(next_try_at=None))
            await s.commit()
        await drain(api)
    entry = (await entries(api))[("7", "previews")]
    assert entry.state == "failed" and entry.attempts == 3 and entry.error == "RuntimeError"

    # A file the hub may not open (the owner said never) is skipped for good.
    await api.patch("/settings", json={"proxy_mode": "never"})
    async with api.c.db.session() as s:
        await s.execute(update(Entry).values(state="queued", attempts=0, next_try_at=None))
        await s.commit()
    await drain(api)
    assert (await entries(api))[("7", "previews")].state == "skipped"


async def test_switched_off_nothing_is_queued_or_run(api: Api, wired: dict[str, Any]) -> None:
    await library(api, ep(1), ep(2))
    r = await api.patch("/settings", json={"scrub_previews": False, "intro_detection": False})
    assert r.status_code == 200 and r.json()["scrub_previews"] is False and r.json()["intro_detection"] is False
    await resolve(api, "lib:iptv:101")
    await settle(api)
    assert await entries(api) == {}
    film = await api.c.catalog.title_row("iptv", "7")
    assert film is not None
    await api.c.analysis.request([film], ["previews"], RECENT)
    assert await drain(api) == 0
    await api.patch("/settings", json={"scrub_previews": True})
    assert await drain(api) == 1


async def test_a_season_is_compared_once_every_episode_is_read_and_serves_markers(
    api: Api, wired: dict[str, Any]
) -> None:
    theme, credits = noise(seconds(30), 1), noise(seconds(45), 2)
    table: dict[tuple[str, float], list[int]] = {}
    for i, start in enumerate((5.0, 50.0, 20.0), start=1):
        table[(f"10{i}", 0)] = episode(theme, start, 10 + i, total_s=600)
        table[(f"10{i}", 45 * 60 - 300)] = (
            noise(seconds(200), 20 + i) + blur(credits, 30 + i) + noise(seconds(55), 500 + i)
        )
    wired["prints"].table = table
    await library(api, ep(1), ep(2), ep(3), ep(1, season=2))
    await api.patch("/settings", json={"scrub_previews": False})
    d = await resolve(api, "lib:iptv:102")
    assert d["markers"] == []
    await settle(api)
    assert set(await entries(api)) == {("102", "intro")}
    assert await drain(api) == 3
    # The played episode pulled in its season (not the next season), and each was read once, both ends.
    got = await entries(api)
    assert set(got) == {("101", "intro"), ("102", "intro"), ("103", "intro")}
    assert sorted(wired["prints"].calls) == sorted(table)
    assert {e.state for e in got.values()} == {"done"} and got[("101", "intro")].season_key == "show|1"
    d = await resolve(api, "lib:iptv:102")
    intro, end = d["markers"]
    assert intro["type"] == "intro" and abs(intro["start_ms"] - 50_000) < 600 and abs(intro["end_ms"] - 80_000) < 600
    assert end["type"] == "credits" and end["end_ms"] == 45 * MIN
    assert abs(end["start_ms"] - (45 * 60 - 300 + 200) * 1000) < 600
    # Idempotent: asking again reads nothing.
    await api.c.analysis.request([await api.c.catalog.title_row("iptv", "101")], ["intro"], PLAYED)
    assert await drain(api) == 0

    # An episode added later is read on its own and compared with the stored fingerprints.
    async with api.c.db.session() as s:
        s.add(ep(4))
        await s.commit()
    table[("104", 0)] = episode(theme, 33, 44, total_s=600)
    await api.c.analysis.request([await api.c.catalog.title_row("iptv", "104")], ["intro"], PLAYED)
    assert await drain(api) == 1
    found = (await entries(api))[("104", "intro")].data["markers"]
    assert abs(found[0]["start_ms"] - 33_000) < 600
    assert sum(1 for call in wired["prints"].calls if call[0] != "104") == len(table) - 1


async def test_a_season_waits_for_a_busy_episode_and_resumes_after_a_restart(api: Api, wired: dict[str, Any]) -> None:
    await library(api, ep(1), ep(2))
    analysis = api.c.analysis
    first = await api.c.catalog.title_row("iptv", "101")
    assert first is not None
    await analysis.request([first], ["intro"], PLAYED)
    assert await analysis.run_once()
    got = await entries(api)
    assert got[("101", "intro")].state == "fingerprinted" and got[("102", "intro")].state == "queued"
    # A restart mid-way: the entry left running is queued again and the season completes.
    async with api.c.db.session() as s:
        await s.execute(update(Entry).where(Entry.ext_id == "102").values(state="running"))
        await s.commit()
    await analysis.reset_running()
    assert await drain(api) == 1
    assert {e.state for e in (await entries(api)).values()} == {"done"}


async def test_source_markers_win_and_are_not_redone(api: Api, wired: dict[str, Any], monkeypatch: Any) -> None:
    await library(api, ep(1), ep(2))
    from app.domain.entities import PlaybackExtras, PlaybackMarker

    async def extras(row: Title) -> PlaybackExtras:
        return PlaybackExtras(markers=[PlaybackMarker("intro", 0, 30_000)], preview_index_url="http://x/bif")

    monkeypatch.setattr(api.c.analysis, "source_extras", extras)
    await api.c.analysis.request([await api.c.catalog.title_row("iptv", "101")], ["intro", "previews"], PLAYED)
    await drain(api)
    got = await entries(api)
    assert got[("101", "intro")].state == "skipped" and got[("101", "intro")].error == "source_has_markers"
    assert got[("101", "previews")].error == "source_has_previews"
    assert wired["prints"].calls == [] and wired["maker"].calls == []


async def test_continue_watching_and_recently_added_are_queued(api: Api, wired: dict[str, Any]) -> None:
    from datetime import UTC, datetime, timedelta

    now = datetime.now(UTC)
    fresh = ep(5)
    fresh.added_at = now - timedelta(days=1)
    await library(api, ep(1), fresh)
    async with api.c.db.session() as s:
        s.add(Progress(profile_id=api.profile_id, ref_id="lib:iptv:101", position_ms=60_000, updated_at=now))
        s.add(Progress(profile_id=api.profile_id, ref_id="lib:iptv:7", position_ms=60_000, completed=True))
        await s.commit()
    assert await api.c.analysis.sweep() == 4
    got = await entries(api)
    assert got[("101", "previews")].priority == CONTINUE and got[("105", "intro")].priority == RECENT
    assert ("7", "previews") not in got
    assert await api.c.analysis.sweep() == 0


async def test_status_is_for_the_administrator(api: Api, wired: dict[str, Any]) -> None:
    await library(api, ep(1))
    await api.c.analysis.request([await api.c.catalog.title_row("iptv", "101")], ["previews", "intro"], RECENT)
    r = await api.get("/settings/media_analysis")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["available"] is True and body["fingerprint"] == "bands"
    assert body["previews"] == {"enabled": True, "states": {"queued": 1}}
    assert body["intro"]["states"] == {"queued": 1} and body["running"] is None
    assert body["cache_max_bytes"] == api.c.settings.preview_cache_max_mb * 1024 * 1024
    assert (await api.get("/settings")).json()["scrub_previews"] is True


def test_season_keys() -> None:
    assert season_key(ep(3, season=2)) == "show|2"
    loose = Title(source_id="s", ext_id="x", kind="episode", title="x")
    assert season_key(loose) == "|"


# ---------------------------------------------------------------- real ffmpeg / fpcalc
def run_ffmpeg(*args: str) -> None:
    assert FFMPEG is not None
    subprocess.run([FFMPEG, "-v", "error", "-y", *args], check=True, timeout=120)


@needs_ffmpeg
async def test_real_previews_take_a_frame_every_ten_seconds(tmp_path: Path) -> None:
    clip = tmp_path / "clip.mkv"
    colours = ["red", "green", "blue", "white", "black", "yellow"]
    inputs: list[str] = []
    for colour in colours:
        inputs += ["-f", "lavfi", "-i", f"color=c={colour}:s=320x180:r=10:d=10"]
    chain = "".join(f"[{i}:v]" for i in range(len(colours))) + f"concat=n={len(colours)}:v=1:a=0[v]"
    run_ffmpeg(*inputs, "-filter_complex", chain, "-map", "[v]", "-c:v", "libx264", "-g", "10", str(clip))
    maker = PreviewMaker(FFMPEG or "ffmpeg", tmp_path / "work")
    body, count = await maker.make(Job(), str(clip), {})
    bif = parse_bif(body)
    assert count == len(bif) and 6 <= count <= 7
    expected = {"red": (255, 0, 0), "green": (0, 128, 0), "blue": (0, 0, 255), "yellow": (255, 255, 0)}
    for i, colour in enumerate(colours):
        if colour not in expected:
            continue
        img = Image.open(io.BytesIO(bif.frame(i * 10_000 + 5_000))).convert("RGB")
        assert img.width == 320
        pixel = img.getpixel((160, 90))
        assert isinstance(pixel, tuple)
        assert all(abs(a - b) < 60 for a, b in zip(pixel, expected[colour], strict=True)), (colour, pixel)
    assert not any((tmp_path / "work").iterdir())  # the frames were cleaned up


def melody(seed: int, seconds_: int, rate: float) -> str:
    """A made-up tune: a tone that jumps to a pseudo-random pitch ``rate`` times a second."""
    pitch = f"(200+800*(0.5+0.5*sin(floor(t*{rate})*12.9898+{seed})))"
    upper = f"(1000+900*(0.5+0.5*sin(floor(t*{rate * 0.77})*78.233+{seed})))"
    return f"aevalsrc='0.4*sin(2*PI*t*{pitch})+0.2*sin(2*PI*t*{upper})':s=22050:d={seconds_}"


def season_files(tmp_path: Path) -> dict[str, tuple[Path, float]]:
    """Three episodes: their own tune, then a shared 30 s theme, then their own tune again."""
    out = {}
    for i in (1, 2, 3):
        before = 10 + 7 * i
        path = tmp_path / f"ep{i}.mkv"
        run_ffmpeg(
            *("-f", "lavfi", "-i", melody(17 * i, before, 3 + 0.3 * i)),
            *("-f", "lavfi", "-i", melody(5, 30, 4)),
            *("-f", "lavfi", "-i", melody(31 * i + 100, 60, 2 + 0.2 * i)),
            *("-f", "lavfi", "-i", f"anoisesrc=c=pink:seed={i}:a=0.02:r=22050:d={before + 90}"),
            *("-filter_complex", "[0][1][2]concat=n=3:v=0:a=1[c];[c][3]amix=inputs=2:normalize=0[a]"),
            *("-map", "[a]", "-c:a", "aac", str(path)),
        )
        out[f"e{i}"] = (path, float(before))
    return out


async def season_intros(fingerprinter: Fingerprinter, files: dict[str, tuple[Path, float]]) -> dict[str, Any]:
    prints = []
    for key, (path, _) in files.items():
        fp = await fingerprinter.window(Job(), str(path), {}, 0, intro_detection.INTRO_WINDOW_S)
        prints.append(EpisodePrint(key, fingerprinter.kind, fp, [], 0.0, None))
    return intro_detection.season_markers(prints)


@needs_ffmpeg
async def test_real_band_fingerprints_find_the_shared_theme(tmp_path: Path) -> None:
    files = season_files(tmp_path)
    fingerprinter = Fingerprinter(FFMPEG or "ffmpeg", None)
    assert fingerprinter.kind == intro_detection.BANDS
    found = await season_intros(fingerprinter, files)
    for key, (_, start) in files.items():
        (intro,) = found[key]
        assert abs(intro["start_ms"] / 1000 - start) < 2.5, (key, intro)
        assert abs(intro["end_ms"] / 1000 - (start + 30)) < 2.5, (key, intro)


@needs_ffmpeg
@pytest.mark.skipif(FPCALC is None, reason="fpcalc (chromaprint) is not installed")
async def test_real_chromaprint_fingerprints_find_the_shared_theme(tmp_path: Path) -> None:
    files = season_files(tmp_path)
    fingerprinter = Fingerprinter(FFMPEG or "ffmpeg", FPCALC)
    assert fingerprinter.kind == intro_detection.CHROMAPRINT
    found = await season_intros(fingerprinter, files)
    for key, (_, start) in files.items():
        (intro,) = found[key]
        # Chromaprint looks at a few seconds at once, so its edges are softer on synthetic tones.
        assert abs(intro["start_ms"] / 1000 - start) < 8, (key, intro)
        assert abs(intro["end_ms"] / 1000 - (start + 30)) < 8, (key, intro)


async def test_unopenable_titles_raise_not_found(api: Api, wired: dict[str, Any]) -> None:
    await library(api)
    with pytest.raises(NotFound):
        async with api.c.playback.open_for_analysis("iptv", "missing", lambda: None):
            pass


async def test_a_limited_source_is_left_alone_while_anyone_plays_from_it(api: Api, wired: dict[str, Any]) -> None:
    await library(api)
    cfg = {"server_url": MANAGER, "username": "alice", "password": "s3cret", "max_connections": 1}
    async with api.c.db.session() as s:
        await s.execute(update(Source).where(Source.id == "iptv").values(config_enc=api.c.crypto.encrypt_json(cfg)))
        await s.commit()
    streams, playback = api.c.streams, api.c.playback
    stopped: list[bool] = []
    # Taken while the source is idle; stopped as soon as anyone resolves a title of it (a viewer
    # playing straight from the source holds a connection the proxy never sees).
    async with playback.open_for_analysis("iptv", "7", lambda: stopped.append(True)):
        streams.admit("u1", "p1", "s1", "lib:other:1", title="x", kind="movie", client="web", limit=None)
        assert stopped == []
        streams.admit("u1", "p1", "s1", "lib:iptv:9", title="x", kind="movie", client="web", limit=None)
        assert stopped == [True]
    assert streams.on_admit == []
    # ...and not taken at all while that viewer is playing.
    with pytest.raises(Conflict):
        async with playback.open_for_analysis("iptv", "7", lambda: None):
            pass
