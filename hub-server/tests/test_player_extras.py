"""The player's extras on a title's descriptor: markers, chapters, the episodes either side, scrub previews.

The library server is respx-mocked. Every show, episode and image here is made up.
"""

from __future__ import annotations

import asyncio
import shutil
import struct
import subprocess
from collections.abc import AsyncIterator, Iterator
from contextlib import asynccontextmanager
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import httpx
import pytest
import respx
from sqlalchemy import update

from app.adapters.plex.provider import plex_chapters
from app.infra.models import Source, Title
from app.services import chapter_frames as frames_module
from app.services import playback as playback_module
from app.services.chapter_frames import ChapterFrames, ffmpeg_frame_args
from app.services.episode_nav import EpisodeNavigator
from app.services.media_probe import ENTRIES, parse_chapters, parse_probe
from app.services.thumbnails import BifError, parse_bif
from tests.conftest import Api

PLEX = "http://plex.example.test:32400"
MIN = 60_000


def bif(times_s: list[int], multiplier: int = 1000) -> bytes:
    """A small BIF file whose frame i is the bytes ``b"frame-<i>"`` (not real JPEGs: nothing decodes them)."""
    frames = [f"frame-{i}".encode() for i in range(len(times_s))]
    header = b"\x89BIF\r\n\x1a\n" + struct.pack("<III", 0, len(frames), multiplier) + b"\0" * 44
    offset = len(header) + 8 * (len(frames) + 1)
    index = b""
    for stamp, frame in zip(times_s, frames, strict=True):
        index += struct.pack("<II", stamp, offset)
        offset += len(frame)
    index += struct.pack("<II", 0xFFFFFFFF, offset)
    return header + index + b"".join(frames)


class Plex:
    """Metadata with markers for any rating key in ``items``; preview indexes in ``indexes``."""

    def __init__(self, router: respx.MockRouter) -> None:
        self.items: dict[str, dict[str, Any]] = {}
        self.indexes: dict[str, bytes] = {}
        self.down = False
        self.asked: list[str] = []
        router.get(url__regex=rf"^{PLEX}/library/metadata/(?P<key>\d+)(?P<sub>/allLeaves|/children)?(\?.*)?$").mock(
            side_effect=self.metadata
        )
        router.get(url__regex=rf"^{PLEX}/library/parts/(?P<part>\d+)/indexes/sd(\?.*)?$").mock(side_effect=self.index)

    def metadata(self, request: httpx.Request, key: str, sub: str | None = None) -> httpx.Response:
        self.asked.append(f"{key}{sub or ''}?{request.url.query.decode()}")
        if self.down:
            return httpx.Response(500)
        rows = [self.items[key]] if key in self.items and not sub else []
        return httpx.Response(200, json={"MediaContainer": {"Metadata": rows}})

    def index(self, request: httpx.Request, part: str) -> httpx.Response:
        assert request.headers["x-plex-token"] == "plex-token"
        return httpx.Response(200, content=self.indexes[part]) if part in self.indexes else httpx.Response(404)


@pytest.fixture
def plex() -> Iterator[Plex]:
    with respx.mock(assert_all_mocked=True, assert_all_called=False) as router:
        router.route(host="hub.test").pass_through()
        yield Plex(router)


def ep(source: str, show: str, season: int, number: int, *, key: str | None = None, **kw: Any) -> Title:
    return Title(
        source_id=source,
        ext_id=key or f"{show}-s{season}e{number}",
        kind="episode",
        title=kw.pop("title", f"Episode {number}"),
        parent_ext_id=f"{show}-s{season}",
        season_number=season,
        episode_number=number,
        duration_ms=50 * MIN,
        poster=f"{PLEX}/library/metadata/{key or number}/thumb/1" if source == "plex" else None,
        extra={"part_key": f"/library/parts/{key or number}/file.mkv", "container": "mkv"},
        **kw,
    )


def season(source: str, show: str, number: int) -> Title:
    return Title(
        source_id=source,
        ext_id=f"{show}-s{number}",
        kind="season",
        title=f"Season {number}",
        parent_ext_id=show,
        season_number=number,
    )


async def library(api: Api, *rows: Title, sources: tuple[Source, ...] = ()) -> None:
    await api.accept_disclaimer()
    config = api.c.crypto.encrypt_json({"server_url": PLEX, "token": "plex-token"})
    async with api.c.db.session() as s:
        s.add(Source(id="plex", type="plex", name="Library", config_enc=config))
        s.add_all(sources)
        await s.flush()
        s.add(Title(source_id="plex", ext_id="show", kind="show", title="The Lighthouse Keepers", tmdb_id=9001))
        s.add_all([season("plex", "show", 1), season("plex", "show", 2)])
        s.add_all(
            [
                ep("plex", "show", 1, 1, key="71", title="Arrival"),
                ep("plex", "show", 1, 2, key="72", title="The Storm"),
                ep("plex", "show", 2, 1, key="73"),
                ep("plex", "show", 2, 2, key="74", title="Low Tide"),
            ]
        )
        film = {"part_key": "/library/parts/55/file.mkv", "container": "mkv"}
        s.add(Title(source_id="plex", ext_id="55", kind="movie", title="The Mill", duration_ms=120 * MIN, extra=film))
        s.add_all(rows)
        await s.commit()


async def resolve(api: Api, ref: str) -> dict[str, Any]:
    r = await api.post("/playback/resolve", json={"id": ref, "client": "android_tv"})
    assert r.status_code == 200, r.text
    return dict(r.json())


def marked(key: str, *markers: tuple[str, int, int], part: dict[str, Any] | None = None) -> dict[str, Any]:
    return {
        "ratingKey": key,
        "type": "episode",
        "Marker": [{"type": t, "startTimeOffset": a, "endTimeOffset": b} for t, a, b in markers],
        "Media": [{"Part": [part or {"id": 900 + int(key), "key": f"/library/parts/{key}/file.mkv"}]}],
    }


# ---------------------------------------------------------------- markers and numbers
async def test_an_episode_carries_its_markers_numbers_show_and_neighbours(api: Api, plex: Plex) -> None:
    await library(api)
    plex.items["72"] = marked(
        "72", ("credits", 48 * MIN, 50 * MIN), ("intro", 30_000, 95_000), ("commercial", 600_000, 660_000)
    )
    d = await resolve(api, "lib:plex:72")
    assert d["markers"] == [
        {"type": "intro", "start_ms": 30_000, "end_ms": 95_000},
        {"type": "credits", "start_ms": 48 * MIN, "end_ms": 50 * MIN},
    ]
    assert (d["show"], d["season_number"], d["episode_number"]) == (
        {"id": "tmdb:tv:9001", "title": "The Lighthouse Keepers"},
        1,
        2,
    )
    assert any("includeMarkers=1" in q for q in plex.asked)
    # The last episode of season 1: next crosses into season 2, previous stays in season 1.
    assert d["next"] == {
        "id": "lib:plex:73",
        "title": "Episode 1",
        "subtitle": "S2 · E1",
        "image": d["next"]["image"],
        "duration_ms": 50 * MIN,
    }
    assert d["next"]["image"].startswith("http://hub.test/api/v1/images/")
    assert d["previous"]["id"] == "lib:plex:71" and d["previous"]["title"] == "Arrival"
    assert d["thumbnails"] is None  # this part has no preview index


async def test_first_and_last_episodes_have_one_side_and_a_film_has_none(api: Api, plex: Plex) -> None:
    await library(api)
    first, last = await resolve(api, "lib:plex:71"), await resolve(api, "lib:plex:74")
    assert first["previous"] is None and first["next"]["id"] == "lib:plex:72"
    assert last["next"] is None and last["previous"] == {**last["previous"], "id": "lib:plex:73", "subtitle": "S2 · E1"}
    # Season 2's first episode goes back to season 1's last.
    assert (await resolve(api, "lib:plex:73"))["previous"]["id"] == "lib:plex:72"
    plex.items["55"] = {
        "ratingKey": "55",
        "type": "movie",
        "Marker": [{"type": "credits", "startTimeOffset": 110 * MIN, "endTimeOffset": 120 * MIN}],
    }
    film = await resolve(api, "lib:plex:55")
    assert film["markers"] == [{"type": "credits", "start_ms": 110 * MIN, "end_ms": 120 * MIN}]
    assert (film["show"], film["next"], film["previous"], film["season_number"]) == (None, None, None, None)


async def test_a_season_held_only_by_another_copy_still_counts(api: Api, plex: Plex) -> None:
    other = Source(
        id="vod", type="m3u", name="Provider", config_enc=api.c.crypto.encrypt_json({"url": "http://x.test"})
    )
    await library(
        api,
        Title(source_id="vod", ext_id="sh", kind="series", title="The Lighthouse Keepers", tmdb_id=9001),
        season("vod", "sh", 2),
        season("vod", "sh", 3),
        ep("vod", "sh", 2, 1),
        ep("vod", "sh", 3, 1, title="New Light"),
        ep("vod", "sh", 3, 2),
        sources=(other,),
    )
    d = await resolve(api, "lib:plex:74")
    # Season 3 exists only in the other copy; season 2 is the library's own, so its episodes come first.
    assert d["next"]["id"] == "lib:vod:sh-s3e1" and d["next"]["title"] == "New Light"
    assert d["next"]["image"] is None
    assert d["previous"]["id"] == "lib:plex:73"


async def test_an_episode_the_viewer_may_not_open_is_not_offered(api: Api, plex: Plex) -> None:
    await library(api)
    async with api.c.db.session() as s:
        await s.execute(update(Title).where(Title.ext_id == "73").values(adult=True))
        await s.commit()
    # Adult and not unlocked on this session: neither direction offers it.
    assert (await resolve(api, "lib:plex:72"))["next"] is None
    assert (await resolve(api, "lib:plex:74"))["previous"] is None

    class Policy:
        enabled = True

        def applies_to(self, principal: Any) -> bool:
            return True

        async def require(self, profile_id: str, ref: str, at: Any = None) -> None:
            return None

        async def allowed_refs(self, profile_id: str, refs: list[str], at: Any = None, **kw: Any) -> set[str]:
            return {r for r in refs if r != "lib:plex:71"}

        def is_restricted(self, profile: Any) -> bool:
            return False

    original = api.c.playback.content_policy
    api.c.playback.content_policy = Policy()
    try:
        # A rating limit that refuses episode 1 leaves episode 2 without a previous one.
        d = await resolve(api, "lib:plex:72")
        assert d["previous"] is None
    finally:
        api.c.playback.content_policy = original


async def test_the_library_server_failing_or_hanging_never_fails_playback(
    api: Api, plex: Plex, monkeypatch: pytest.MonkeyPatch
) -> None:
    await library(api)
    plex.down = True
    d = await resolve(api, "lib:plex:72")
    assert d["markers"] == [] and d["thumbnails"] is None
    assert d["next"]["id"] == "lib:plex:73"  # the catalog still knows the episodes

    async def hangs(*args: Any, **kwargs: Any) -> Any:
        import asyncio

        await asyncio.sleep(30)

    monkeypatch.setattr(playback_module, "EXTRAS_TIMEOUT_S", 0.05)
    monkeypatch.setattr(api.c.playback._navigator, "neighbours", hangs)
    plex.down = False
    d = await resolve(api, "lib:plex:71")
    assert (d["next"], d["previous"], d["show"]) == (None, None, None)
    assert d["episode_number"] == 1 and d["url"]


# ---------------------------------------------------------------- scrub previews
async def test_preview_frames_are_served_from_the_parts_index(api: Api, plex: Plex) -> None:
    await library(api)
    plex.items["72"] = marked("72", part={"id": 501, "key": "/library/parts/72/file.mkv", "indexes": "sd"})
    plex.indexes["501"] = bif([0, 5, 10, 15], multiplier=1000)
    d = await resolve(api, "lib:plex:72")
    thumbs = d["thumbnails"]
    assert thumbs["url"].startswith("http://hub.test/api/v1/thumbnails/") and thumbs["interval_ms"] > 0
    path = thumbs["url"].removeprefix("http://hub.test/api/v1")
    for ms, frame in (
        (0, b"frame-0"),
        (4_999, b"frame-0"),
        (5_000, b"frame-1"),
        (12_000, b"frame-2"),
        (99_000, b"frame-3"),
    ):
        r = await api.client.get("/api/v1" + path, params={"ms": ms})
        assert r.status_code == 200 and r.content == frame
        assert r.headers["content-type"] == "image/jpeg"
        assert r.headers["cache-control"].startswith("public, max-age=") and "immutable" in r.headers["cache-control"]
    # The index was fetched once and kept; the next descriptor knows its spacing.
    assert (await resolve(api, "lib:plex:72"))["thumbnails"]["interval_ms"] == 5_000
    assert (await api.client.get("/api/v1/thumbnails/not-a-grant", params={"ms": 0})).status_code == 404
    assert (await api.client.get("/api/v1" + path, params={"ms": -1})).status_code == 422


async def test_a_missing_preview_index_is_a_404_not_an_error(api: Api, plex: Plex) -> None:
    await library(api)
    plex.items["72"] = marked("72", part={"id": 502, "key": "/library/parts/72/file.mkv", "indexes": "sd"})
    d = await resolve(api, "lib:plex:72")
    r = await api.client.get(
        "/api/v1" + d["thumbnails"]["url"].removeprefix("http://hub.test/api/v1"), params={"ms": 0}
    )
    assert r.status_code == 404


def test_bif_parsing() -> None:
    parsed = parse_bif(bif([0, 2, 4, 6, 8], multiplier=1000))
    assert (len(parsed), parsed.interval_ms, parsed.times_ms[-1]) == (5, 2000, 8000)
    assert parsed.frame(3_999) == b"frame-1" and parsed.frame(4_000) == b"frame-2"
    # A multiplier of 0 means seconds.
    assert parse_bif(bif([0, 10], multiplier=0)).times_ms == [0, 10_000]
    for broken in (b"", b"not a bif" * 20, bif([0, 1])[:70], bif([5, 1])):
        with pytest.raises(BifError):
            parse_bif(broken)
    corrupt = bytearray(bif([0, 1]))
    struct.pack_into("<I", corrupt, 64 + 4, 10_000)  # first frame's offset past the end of the file
    with pytest.raises(BifError):
        parse_bif(bytes(corrupt))


# ---------------------------------------------------------------- chapters
def chaptered(key: str, *chapters: dict[str, Any], part: dict[str, Any] | None = None) -> dict[str, Any]:
    return {**marked(key, part=part), "Chapter": list(chapters)}


async def test_plex_chapters_carry_names_ends_and_proxied_images(api: Api, plex: Plex) -> None:
    await library(api)
    plex.items["55"] = {
        **chaptered(
            "55",
            {"tag": "The Mill at Dawn", "startTimeOffset": 340_000, "endTimeOffset": 900_000, "thumb": "/c/2.jpg"},
            {"tag": "", "startTimeOffset": 0, "endTimeOffset": 340_000, "thumb": "/library/media/9/chapterImages/1"},
            {"startTimeOffset": 900_000},
            {"tag": "Broken", "startTimeOffset": "soon"},
            {"tag": "Elsewhere", "startTimeOffset": 1_000_000, "thumb": "http://cdn.example.test/x.jpg"},
        ),
        "type": "movie",
    }
    film = await resolve(api, "lib:plex:55")
    assert any("includeChapters=1" in q and "includeMarkers=1" in q for q in plex.asked)
    chapters = film["chapters"]
    assert [(c["title"], c["start_ms"], c["end_ms"]) for c in chapters] == [
        ("Chapter 1", 0, 340_000),
        ("The Mill at Dawn", 340_000, 900_000),
        ("Chapter 3", 900_000, 1_000_000),  # no end of its own: it runs to the next chapter
        ("Elsewhere", 1_000_000, None),
    ]
    # Plex's images go through the hub's signed image proxy: the token never reaches the client.
    assert chapters[0]["thumb"].startswith("http://hub.test/api/v1/images/")
    assert chapters[1]["thumb"].startswith("http://hub.test/api/v1/images/")
    assert all("plex-token" not in (c["thumb"] or "") and PLEX not in (c["thumb"] or "") for c in chapters)
    # An image off the server is not fetched with the token, and not offered either.
    assert chapters[3]["thumb"] is None


async def test_plex_chapters_without_images_fall_back_to_the_scrub_previews(api: Api, plex: Plex) -> None:
    await library(api)
    part = {"id": 503, "key": "/library/parts/72/file.mkv", "indexes": "sd"}
    plex.items["72"] = chaptered(
        "72", {"tag": "Cold Open", "startTimeOffset": 0}, {"tag": "Act One", "startTimeOffset": 95_000}, part=part
    )
    d = await resolve(api, "lib:plex:72")
    assert d["thumbnails"] is not None
    assert d["chapters"] == [
        {"title": "Cold Open", "start_ms": 0, "end_ms": 95_000, "thumb": None},
        {"title": "Act One", "start_ms": 95_000, "end_ms": None, "thumb": None},
    ]


async def test_no_chapters_is_an_empty_list_and_a_failing_server_never_fails_playback(api: Api, plex: Plex) -> None:
    await library(api)
    assert (await resolve(api, "lib:plex:71"))["chapters"] == []
    plex.items["72"] = chaptered("72", {"tag": "Act One", "startTimeOffset": 0})
    plex.down = True
    d = await resolve(api, "lib:plex:72")
    assert d["chapters"] == [] and d["url"]


def test_plex_chapter_parsing_keeps_only_sound_entries() -> None:
    meta = {
        "Chapter": [
            {"tag": "B", "startTimeOffset": 10, "endTimeOffset": 5},
            {"tag": "A", "startTimeOffset": 0, "endTimeOffset": 10, "thumb": "/t"},
            {"tag": "neg", "startTimeOffset": -1},
            {"tag": "bool", "startTimeOffset": True},
            "junk",
        ]
    }
    parsed = plex_chapters(meta, PLEX)
    assert [(c.title, c.start_ms, c.end_ms, c.thumb_url) for c in parsed] == [
        ("A", 0, 10, f"{PLEX}/t"),
        ("B", 10, None, None),
    ]
    assert plex_chapters({}, PLEX) == []


# ---------------------------------------------------------------- chapters of a probed file
MANAGER = "http://manager.example.test"
JPEG = b"\xff\xd8\xff\xe0fake-jpeg"


def probed(chapters: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "video": {"codec": "h264", "width": 1920, "height": 1080, "pix_fmt": "yuv420p"},
        "audio": [],
        "container": "matroska,webm",
        "duration_ms": 120 * MIN,
        "probed_at": datetime.now(UTC).isoformat(),
        "chapters": chapters,
    }


class OpensFiles:
    """Stands in for ffprobe's availability; nothing here runs ffprobe (the TV never probes)."""

    available = True

    async def run(self, url: str, headers: dict[str, str]) -> None:
        raise AssertionError("a TV resolve must not probe")


async def iptv_film(api: Api, chapters: list[dict[str, Any]] | None) -> None:
    await api.accept_disclaimer()
    cfg = {"server_url": MANAGER, "username": "alice", "password": "s3cret"}
    extra: dict[str, Any] = {"ext": "mkv"}
    if chapters is not None:
        extra["probe"] = probed(chapters)
    async with api.c.db.session() as s:
        s.add(Source(id="iptv", type="xtream", name="Manager", config_enc=api.c.crypto.encrypt_json(cfg)))
        s.add(Title(source_id="iptv", ext_id="7", kind="movie", title="The Mill", extra=extra))
        await s.commit()


@pytest.fixture
def frames(api: Api, monkeypatch: pytest.MonkeyPatch) -> list[tuple[str, int]]:
    """Chapter frames wired as in production (ffmpeg stubbed): the calls ffmpeg would get."""
    calls: list[tuple[str, int]] = []
    monkeypatch.setattr(api.c.playback, "probe", OpensFiles())
    monkeypatch.setattr(api.c.playback, "pin", None)
    monkeypatch.setattr(api.c.chapter_frames, "open_file", api.c.playback.open_for_frames)

    async def run(self: ChapterFrames, url: str, headers: dict[str, str], ms: int) -> bytes:
        calls.append((url, ms))
        return JPEG

    monkeypatch.setattr(ChapterFrames, "_run", run)
    return calls


async def test_a_probed_files_chapters_get_frames_taken_from_the_file(api: Api, frames: list[tuple[str, int]]) -> None:
    await iptv_film(
        api,
        [
            {"title": None, "start_ms": 0, "end_ms": 340_000},
            {"title": "The Storm", "start_ms": 340_000, "end_ms": None},
        ],
    )
    d = await resolve(api, "lib:iptv:7")
    assert d["thumbnails"] is None
    assert [(c["title"], c["start_ms"], c["end_ms"]) for c in d["chapters"]] == [
        ("Chapter 1", 0, 340_000),
        ("The Storm", 340_000, None),
    ]
    thumbs = [c["thumb"] for c in d["chapters"]]
    assert all(t.startswith("http://hub.test/api/v1/chapter-frames/") for t in thumbs)
    # The grant names the title and the position, never the file's URL or its credentials.
    assert all("s3cret" not in t and "manager" not in t for t in thumbs)
    for _ in range(2):
        r = await api.client.get(thumbs[1].removeprefix("http://hub.test"))
        assert r.status_code == 200 and r.content == JPEG
        assert r.headers["content-type"] == "image/jpeg"
        assert "immutable" in r.headers["cache-control"]
    # Extracted once at the chapter's start, from the file's own URL; the second answer came from the cache.
    assert frames == [(f"{MANAGER}/movie/alice/s3cret/7.mkv", 340_000)]


async def test_chapter_frame_grants_are_checked(api: Api, frames: list[tuple[str, int]]) -> None:
    await iptv_film(api, [{"title": "One", "start_ms": 0, "end_ms": None}])
    assert (await api.client.get("/api/v1/chapter-frames/not-a-grant")).status_code == 404
    # An artwork grant is not a chapter-frame grant, and the other way round.
    from app.services.image_grants import image_payload

    artwork = api.c.crypto.sign_json(image_payload("iptv", f"{MANAGER}/movie/alice/s3cret/7.mkv"))
    assert (await api.client.get(f"/api/v1/chapter-frames/{artwork}")).status_code == 404
    d = await resolve(api, "lib:iptv:7")
    token = d["chapters"][0]["thumb"].rsplit("/", 1)[1]
    assert (await api.client.get(f"/api/v1/images/{token}")).status_code == 404
    expired = api.c.crypto.sign_json({"k": "chapter-frame", "s": "iptv", "e": "7", "m": 0, "u": "", "x": 1})
    assert (await api.client.get(f"/api/v1/chapter-frames/{expired}")).status_code == 403
    assert frames == []


async def test_a_file_without_chapters_or_unprobed_offers_none(api: Api, frames: list[tuple[str, int]]) -> None:
    await iptv_film(api, [])
    assert (await resolve(api, "lib:iptv:7"))["chapters"] == []
    async with api.c.db.session() as s:
        await s.execute(update(Title).where(Title.ext_id == "7").values(extra={"ext": "mkv"}))
        await s.commit()
    assert (await resolve(api, "lib:iptv:7"))["chapters"] == []


async def test_without_a_way_to_take_frames_a_probed_chapter_has_no_image(api: Api) -> None:
    await iptv_film(api, [{"title": "One", "start_ms": 0, "end_ms": None}])
    d = await resolve(api, "lib:iptv:7")
    assert d["chapters"] == [{"title": "One", "start_ms": 0, "end_ms": None, "thumb": None}]


async def test_frame_extraction_is_bounded_and_failures_are_remembered(monkeypatch: pytest.MonkeyPatch) -> None:
    class Crypto:
        def sign_json(self, payload: dict[str, Any]) -> str:
            import json

            return json.dumps(payload)

        def verify_json(self, token: str) -> Any:
            import json

            return json.loads(token)

    service = ChapterFrames(Crypto())
    running = 0
    peak = 0
    opened: list[str] = []

    @asynccontextmanager
    async def open_file(source_id: str, ext_id: str) -> AsyncIterator[tuple[str, dict[str, str]]]:
        opened.append(ext_id)
        if ext_id == "gone":
            raise FileNotFoundError
        yield f"http://files.test/{ext_id}", {}

    async def run(self: ChapterFrames, url: str, headers: dict[str, str], ms: int) -> bytes:
        nonlocal running, peak
        running += 1
        peak = max(peak, running)
        await asyncio.sleep(0.01)
        running -= 1
        return JPEG

    service.open_file = open_file
    monkeypatch.setattr(ChapterFrames, "_run", run)
    tokens = [service.url("s", f"e{i}", 1000 * i, lambda p: p).rsplit("/", 1)[1] for i in range(6)]
    # The same frame asked twice at once is extracted once.
    results = await asyncio.gather(*(service.frame(t) for t in [*tokens, tokens[0]]))
    assert all(body == JPEG for body, _ in results)
    assert peak <= frames_module.CONCURRENT_FRAMES and opened.count("e0") == 1
    gone = service.url("s", "gone", 0, lambda p: p).rsplit("/", 1)[1]
    for _ in range(2):
        with pytest.raises(Exception):  # noqa: B017 - the first try fails upstream, the second from memory
            await service.frame(gone)
    assert opened.count("gone") == 1


def test_ffmpeg_frame_arguments_seek_first_and_scale() -> None:
    args = ffmpeg_frame_args("ffmpeg", "http://files.test/a.mkv", {"User-Agent": "UA", "X-Auth": "k"}, 340_500)
    assert args.index("-ss") < args.index("-i")
    assert args[args.index("-ss") + 1] == "340.500"
    assert "scale=320:-2" in args and args[-1] == "pipe:1"
    assert args[args.index("-user_agent") + 1] == "UA" and args[args.index("-headers") + 1] == "X-Auth: k\r\n"


@pytest.mark.skipif(not (shutil.which("ffmpeg") and shutil.which("ffprobe")), reason="needs ffmpeg and ffprobe")
def test_real_ffmpeg_reads_chapters_and_takes_a_frame(tmp_path: Path) -> None:
    import json

    meta = tmp_path / "meta.txt"
    meta.write_text(
        ";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=2000\ntitle=Opening\n"
        "[CHAPTER]\nTIMEBASE=1/1000\nSTART=2000\nEND=4000\n"
    )
    film = tmp_path / "film.mkv"
    source = ["-f", "lavfi", "-i", "testsrc=size=640x360:rate=10", "-i", str(meta), "-t", "4"]
    mapping = ["-map", "0", "-map_metadata", "1", "-map_chapters", "1", "-c:v", "mpeg4", str(film)]
    subprocess.run(["ffmpeg", "-v", "error", "-y", *source, *mapping], check=True)
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-of", "json", "-show_entries", ENTRIES, "-i", str(film)],
        check=True,
        capture_output=True,
    ).stdout
    found = parse_probe(json.loads(out))
    assert found is not None
    assert found["chapters"] == [
        {"title": "Opening", "start_ms": 0, "end_ms": 2000},
        {"title": None, "start_ms": 2000, "end_ms": 4000},
    ]
    body = asyncio.run(ChapterFrames(None)._run(str(film), {}, 2000))
    assert body.startswith(b"\xff\xd8") and len(body) < frames_module.MAX_FRAME_BYTES


def test_probe_chapter_parsing() -> None:
    raw = [
        {"start_time": "340.000000", "end_time": "900.5", "tags": {"TITLE": " The Storm "}},
        {"start_time": "0.000000", "end_time": "340.000000", "tags": {}},
        {"start_time": "900.5", "end_time": "900.5"},
        {"start_time": "N/A"},
        "junk",
    ]
    assert parse_chapters(raw) == [
        {"title": None, "start_ms": 0, "end_ms": 340_000},
        {"title": "The Storm", "start_ms": 340_000, "end_ms": 900_500},
        {"title": None, "start_ms": 900_500, "end_ms": None},
    ]
    assert parse_chapters(None) == []
    assert ":chapter=" in ENTRIES and "chapter_tags=title" in ENTRIES


# ---------------------------------------------------------------- the navigator on its own
def nav(rows: list[Title], copies: dict[str, list[Title]] | None = None) -> EpisodeNavigator:
    by_key = {(r.source_id, r.ext_id): r for r in rows}

    async def title_row(source: str, ext: str) -> Title | None:
        return by_key.get((source, ext))

    async def children(row: Title) -> list[Title]:
        if row.kind in ("show", "series"):
            seasons = [r for r in rows if r.source_id == row.source_id and r.parent_ext_id == row.ext_id]
            ids = {s.ext_id for s in seasons if s.kind == "season"}
            return seasons + [r for r in rows if r.source_id == row.source_id and r.parent_ext_id in ids]
        return [r for r in rows if r.source_id == row.source_id and r.parent_ext_id == row.ext_id]

    async def nothing(row: Title) -> list[Title]:
        return []

    async def copy_rows(show: Title) -> list[Title]:
        return (copies or {}).get(show.ext_id, [show])

    return EpisodeNavigator(title_row=title_row, stored_children=children, fetch_children=nothing, copies=copy_rows)


def show(source: str, ext: str) -> Title:
    return Title(source_id=source, ext_id=ext, kind="series", title="Fixture")


async def test_previous_reaches_back_into_a_season_only_another_copy_has() -> None:
    a, b = show("a", "x"), show("b", "y")
    rows = [
        a,
        b,
        season("a", "x", 3),
        ep("a", "x", 3, 1),
        ep("a", "x", 3, 2),
        season("b", "y", 1),
        season("b", "y", 2),
        ep("b", "y", 2, 1),
        ep("b", "y", 2, 7),
        season("b", "y", 0),
        ep("b", "y", 0, 1),
    ]
    navigator = nav(rows, {"x": [a, b], "y": [b, a]})
    near = await navigator.neighbours(rows[3])
    # Season 2 is the other copy's; its last episode (by number) comes before season 3.
    assert near.previous is not None and near.previous.ext_id == "y-s2e7"
    assert near.next is not None and near.next.ext_id == "x-s3e2"
    # Specials are never stepped into: season 1 has no episodes, so nothing comes before season 2.
    first = await navigator.neighbours(rows[7])
    assert first.previous is None and first.next is not None and first.next.ext_id == "y-s2e7"
    special = await navigator.neighbours(rows[10])
    assert (special.previous, special.next) == (None, None)


async def test_gaps_in_numbering_and_missing_parents() -> None:
    a = show("a", "x")
    rows = [a, season("a", "x", 1), ep("a", "x", 1, 1), ep("a", "x", 1, 4), ep("a", "x", 1, 9)]
    near = await nav(rows).neighbours(rows[3])
    assert near.previous is not None and near.next is not None
    assert (near.previous.episode_number, near.next.episode_number) == (1, 9)
    orphan = Title(source_id="a", ext_id="o", kind="episode", title="E", parent_ext_id="gone", episode_number=2)
    assert await nav(rows).neighbours(orphan) == type(near)()


async def test_following_walks_on_to_the_end_of_the_series_in_up_next_order() -> None:
    a, b = show("a", "x"), show("b", "y")
    rows = [
        a,
        b,
        season("a", "x", 0),
        ep("a", "x", 0, 1),
        season("a", "x", 1),
        *(ep("a", "x", 1, n) for n in (1, 2, 3)),
        season("a", "x", 2),  # held, but empty in this copy
        season("b", "y", 2),
        *(ep("b", "y", 2, n) for n in (1, 2)),
        season("a", "x", 3),
        ep("a", "x", 3, 1),
    ]
    by_ext = {r.ext_id: r for r in rows}
    navigator = nav(rows, {"x": [a, b], "y": [b, a]})

    async def after(ext: str) -> list[str]:
        return [e.ext_id async for e in navigator.following(by_ext[ext])]

    # The rest of the season, then each later season that has episodes; an empty one is passed over.
    assert await after("x-s1e1") == ["x-s1e2", "x-s1e3", "x-s3e1"]
    assert (await navigator.neighbours(by_ext["x-s1e3"])).next is by_ext["x-s3e1"]
    assert await after("x-s3e1") == []
    # Specials lead nowhere, as for Up next.
    assert await after("x-s0e1") == []
    # From the other copy: its own season, then the later season only the first copy holds.
    assert await after("y-s2e1") == ["y-s2e2", "x-s3e1"]


async def test_following_reads_a_series_without_season_rows_as_one_list() -> None:
    a = show("a", "x")
    flat = [
        Title(source_id="a", ext_id=f"x-{s}-{n}", kind="episode", title=f"Episode {n}", parent_ext_id="x",
              season_number=s, episode_number=n)
        for s, n in ((2, 1), (1, 2), (1, 1), (2, 2))
    ]  # fmt: skip
    navigator = nav([a, *flat])
    assert [e.ext_id async for e in navigator.following(flat[2])] == ["x-1-2", "x-2-1", "x-2-2"]
