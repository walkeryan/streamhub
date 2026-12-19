"""A viewer's quality cap (``max_height``): the transcode it makes, the session it keys, what it leaves alone.

ffmpeg and ffprobe are stubbed as in ``test_web_vod.py``; nothing here opens a stream.
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Any

import pytest
from sqlalchemy import select

from app.infra.models import Source, Title
from app.services.media_info import QUALITY_KBPS, capped_height, output_size, tv_quality
from app.services.playback import RoomScope
from tests.conftest import FIXTURES, Api, add_m3u
from tests.test_web_vod import MANAGER, FakeProbe, Process, add_film, after, attempts, grant_of, local, probe

UHD = {"codec": "hevc", "width": 3840, "height": 2160, "pix_fmt": "yuv420p10le"}
MP4 = "mov,mp4,m4a,3gp,3g2,mj2"
AAC = [{"index": 0, "language": "eng", "codec": "aac", "channels": 2, "title": None, "default": True}]


def film(video: dict[str, Any] = UHD, **kw: Any) -> dict[str, Any]:
    return {**probe(), "video": video, **kw}


@pytest.fixture
def spawned(monkeypatch: pytest.MonkeyPatch) -> list[tuple[list[str], Process]]:
    """Stub ffmpeg: every spawn writes a one-segment playlist, like a session that started."""
    runs: list[tuple[list[str], Process]] = []

    async def spawn(*args: Any, **kwargs: Any) -> Process:
        proc = Process()
        runs.append((list(args), proc))
        Path(args[-1]).write_text("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.000000,\nseg_00000.ts\n")
        return proc

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
    return runs


# ---------------------------------------------------------------- the rule
def test_a_cap_applies_only_to_a_source_that_is_taller() -> None:
    assert capped_height(2160, 1080) == 1080 and capped_height(1080, 720) == 720 and capped_height(720, 480) == 480
    # At or below the cap, or of unknown height: as without one. Nothing is scaled up.
    assert capped_height(1080, 1080) is None and capped_height(576, 720) is None
    assert capped_height(None, 720) is None and capped_height("1080", 720) is None
    assert capped_height(2160, None) is None and capped_height(2160, 360) is None
    assert sorted(QUALITY_KBPS) == [480, 720, 1080, 2160]


def test_capped_output_keeps_the_shape_and_even_sizes() -> None:
    assert output_size(3840, 2160, 1080) == (1920, 1080) and output_size(3840, 2160, 720) == (1280, 720)
    assert output_size(1920, 1080, 480) == (854, 480) and output_size(1920, 800, 480) == (1152, 480)
    assert output_size(1440, 1080, 720) == (960, 720)  # 4:3 stays 4:3
    # A wide film is already under the cap once it is 1920 wide: the width rule alone decides.
    assert output_size(3840, 1600, 1080) == (1920, 800)
    assert output_size(1280, 536, 720) == (1280, 536)


# ---------------------------------------------------------------- ffmpeg arguments
@pytest.mark.parametrize(
    ("cap", "size", "rate"), [(1080, "1920:1080", 5000), (720, "1280:720", 2800), (480, "854:480", 1400)]
)
def test_each_cap_scales_and_holds_the_rate_on_every_encoder(tmp_path: Path, cap: int, size: str, rate: int) -> None:
    plan = {"video": "transcode", "codec": "hevc", "width": 3840, "height": 2160, "max_height": cap}
    chain = attempts(tmp_path, hw="nvenc", **plan)
    # The same ladder as an uncapped transcode: hardware first, software last.
    assert [label for label, _ in chain] == ["nvenc+cuda", "nvenc", "libx264"]
    for _, args in chain:
        assert after(args, "-vf") == f"scale={size},format=yuv420p"
        assert (after(args, "-maxrate"), after(args, "-bufsize")) == (f"{rate}k", f"{rate * 2}k")
        assert after(args, "-force_key_frames") == "expr:gte(t,n_forced*4)"
        # The audio of a capped quality is what it always is in HLS: one track, AAC stereo.
        assert (after(args, "-c:a"), after(args, "-ac"), after(args, "-b:a")) == ("aac", "2", "160k")
    assert after(chain[0][1], "-c:v") == "h264_nvenc" and after(chain[2][1], "-c:v") == "libx264"
    [(_, software)] = attempts(tmp_path, hw="none", **plan)
    assert after(software, "-vf") == f"scale={size},format=yuv420p" and after(software, "-crf") == "23"
    vaapi, fallback = attempts(tmp_path, hw="vaapi", **plan)
    width, height = size.split(":")
    assert after(vaapi[1], "-vf") == f"format=nv12|vaapi,hwupload,scale_vaapi=w={width}:h={height}:format=nv12"
    assert after(vaapi[1], "-maxrate") == f"{rate}k" and fallback[0] == "libx264"
    qsv, _ = attempts(tmp_path, hw="qsv", **plan)
    assert after(qsv[1], "-vf") == f"scale={size}" and after(qsv[1], "-maxrate") == f"{rate}k"


def test_without_a_cap_the_transcode_is_as_it_was(tmp_path: Path) -> None:
    [(_, args)] = attempts(tmp_path, video="transcode", hw="none", codec="hevc", width=3840, height=2160)
    assert after(args, "-vf") == "scale=1920:-2,format=yuv420p"
    assert (after(args, "-maxrate"), after(args, "-bufsize")) == ("8M", "16M")
    [(_, small)] = attempts(tmp_path, video="transcode", hw="none", codec="hevc", width=1280, height=720)
    assert after(small, "-vf") == "format=yuv420p"
    [(_, qsv), _] = attempts(tmp_path, video="transcode", hw="qsv", codec="hevc", width=3840, height=2160)
    assert "-vf" not in qsv
    # A cap on a source whose width nobody knows still bounds the height.
    [(_, blind)] = attempts(tmp_path, video="transcode", hw="none", codec="hevc", height=2160, max_height=720)
    assert after(blind, "-vf") == "scale=-2:720,format=yuv420p" and after(blind, "-maxrate") == "2800k"


# ---------------------------------------------------------------- resolve
async def test_a_cap_below_the_source_transcodes_and_is_reported(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(film())
    await api.patch("/settings", json={"transcode_hw": "nvenc"})
    d = (await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": 720})).json()
    grant = grant_of(api, d)
    assert d["mode"] == "hls" and d["start_position_ms"] == 0
    assert (grant.vod_video, grant.vod_width, grant.vod_height, grant.max_height) == ("transcode", 3840, 2160, 720)
    info = d["media_info"]
    assert (info["delivery"], info["encoder"], info["max_height"]) == ("transcode", "hardware", 720)
    assert (info["output_width"], info["output_height"]) == (1280, 720)
    assert (info["video"]["width"], info["video"]["height"]) == (3840, 2160)  # the file is still what it is
    # Without one the same film is transcoded to 1080p as before, and says no cap is in force.
    plain = (await api.post("/playback/resolve", json={"id": "lib:iptv:7"})).json()
    assert grant_of(api, plain).max_height is None and "max_height" not in plain["media_info"]
    assert (plain["media_info"]["output_width"], plain["media_info"]["output_height"]) == (1920, 1080)
    # A change of quality mid-film restarts where the viewer is.
    moved = {"id": "lib:iptv:7", "max_height": 480, "start_position_ms": 1_234_567}
    again = (await api.post("/playback/resolve", json=moved)).json()
    assert again["start_position_ms"] == 1_230_000 and grant_of(api, again).max_height == 480


async def test_a_cap_turns_copied_video_and_a_browser_ready_file_into_a_transcode(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(probe("h264", "yuv420p"))  # 1080p H.264 in MKV: copied
    assert grant_of(api, (await api.post("/playback/resolve", json={"id": "lib:iptv:7"})).json()).vod_video == "copy"
    capped = (await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": 480})).json()
    grant = grant_of(api, capped)
    assert (grant.vod_video, grant.max_height) == ("transcode", 480)
    assert capped["media_info"]["delivery"] == "transcode" and capped["media_info"]["output_height"] == 480
    # A file the browser plays as it is becomes a restart-at-offset stream only while it is capped.
    async with api.c.db.session() as session:
        row = (await session.execute(select(Title).where(Title.source_id == "iptv"))).scalar_one()
        row.extra = {"ext": "mp4"}
        await session.commit()
    api.c.playback.probe = FakeProbe(probe("h264", "yuv420p", MP4, audio=AAC))
    direct = (await api.post("/playback/resolve", json={"id": "lib:iptv:7"})).json()
    assert direct["mode"] == "direct" and direct["start_position_ms"] is None
    saver = (await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": 720})).json()
    assert saver["mode"] == "hls" and saver["start_position_ms"] == 0 and saver["audio_track"] == 0
    assert grant_of(api, saver).vod_video == "transcode"


async def test_a_cap_at_or_above_the_source_changes_nothing(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(probe("h264", "yuv420p"))  # 1920x1080
    for cap in (1080, None):
        body = {"id": "lib:iptv:7", **({"max_height": cap} if cap else {})}
        d = (await api.post("/playback/resolve", json=body)).json()
        grant = grant_of(api, d)
        assert (grant.vod_video, grant.max_height) == ("copy", None)
        assert d["media_info"]["delivery"] == "remux" and "max_height" not in d["media_info"]
    # A file that could not be probed has no known height: it is transcoded blind, uncapped, as before.
    async with api.c.db.session() as session:
        row = (await session.execute(select(Title).where(Title.source_id == "iptv"))).scalar_one()
        row.extra = {"ext": "mkv"}
        await session.commit()
    api.c.playback._probe_retry.clear()
    api.c.playback.probe = FakeProbe(None)
    blind = (await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": 480})).json()
    assert grant_of(api, blind).max_height is None and grant_of(api, blind).vod_video == "transcode"


async def test_only_the_listed_heights_are_accepted(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(film())
    for bad in (360, 0, 1440, "720p", 720.5):
        refused = await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": bad})
        assert refused.status_code == 422, (bad, refused.text)
    assert (await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_height": None})).status_code == 200
    # 2160 and a rate of its own are a TV's: a browser that sends them gets what it gets without.
    asked = {"id": "lib:iptv:7", "max_height": 2160, "max_bitrate_kbps": 15000, "video_hevc": "main10"}
    web = (await api.post("/playback/resolve", json=asked)).json()
    grant = grant_of(api, web)
    assert (grant.max_height, grant.max_kbps, grant.hevc) == (None, None, None)
    assert "max_height" not in web["media_info"] and "max_bitrate_kbps" not in web["media_info"]
    for bad_rate in (0, 299, 80001, "fast"):
        refused = await api.post("/playback/resolve", json={"id": "lib:iptv:7", "max_bitrate_kbps": bad_rate})
        assert refused.status_code == 422, (bad_rate, refused.text)
    refused = await api.post("/playback/resolve", json={"id": "lib:iptv:7", "video_hevc": "av1"})
    assert refused.status_code == 422


async def test_the_tv_a_channel_and_a_room_ignore_the_cap(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(film())
    # android_tv plays the file itself (its converted form is another matter: see the next test).
    tv = await api.post("/playback/resolve", json={"id": "lib:iptv:7", "client": "android_tv", "max_height": 480})
    assert tv.status_code == 200, tv.text
    assert tv.json()["mode"] == "direct" and "max_height" not in tv.json()["media_info"]
    # A channel is delivered as it is: the field is accepted and unused.
    await add_m3u(api, FIXTURES / "sample.m3u")
    channel = (await api.get("/channels")).json()["channels"][0]
    live = await api.post("/playback/resolve", json={"id": channel["id"], "max_height": 480})
    assert live.status_code == 200, live.text
    assert live.json()["live"] is True and "max_height" not in (live.json()["media_info"] or {})
    if live.json()["mode"] != "direct":
        assert grant_of(api, live.json()).max_height is None
    # A room: whatever a member asks, the title is resolved without a cap.
    seen: list[int | None] = []

    async def resolve_title(*args: Any, max_height: int | None = None, **kwargs: Any) -> dict[str, Any]:
        seen.append(max_height)
        return {}

    monkeypatch.setattr(api.c.playback, "_resolve_title", resolve_title)
    scope = RoomScope(code="ABCDEF", position_ms=0)
    await api.c.playback.resolve(api.profile_id, "lib:iptv:7", client="web", max_height=480, room=scope)
    await api.c.playback.resolve(api.profile_id, "lib:iptv:7", client="web", max_height=480)
    assert seen == [None, 480]


async def test_the_tv_compatible_form_of_a_file_takes_the_cap(api: Api) -> None:
    """The TV's quality choice: ``prefer_hls`` with the selected file is the converted stream, at the cap asked for."""
    await api.accept_disclaimer()
    key = "lib:library:7"
    async with api.c.db.session() as session:
        config = api.c.crypto.encrypt_json({"server_url": MANAGER, "token": "fixture"})
        session.add(Source(id="library", type="plex", name="Library", config_enc=config))
        extra = {"part_key": "/library/parts/7/file.mkv", "container": "mkv"}
        session.add(Title(source_id="library", ext_id="7", kind="movie", title="The Mill", extra=extra))
        await session.commit()
    api.c.playback.probe = FakeProbe(film())
    file = {"id": key, "client": "android_tv", "variant_id": key, "source_id": "library"}
    # The file itself: the cap is accepted and unused, as it always was for this client.
    direct = (await api.post("/playback/resolve", json={**file, "max_height": 720})).json()
    assert direct["mode"] in ("direct", "proxy") and direct["tv_compatible_available"]
    assert "max_height" not in (direct["media_info"] or {})
    # Its converted form at the viewer's cap, from where the viewer is.
    asked = {**file, "prefer_hls": True, "replaces": key, "max_height": 720, "start_position_ms": 1_234_567}
    d = (await api.post("/playback/resolve", json=asked)).json()
    grant = grant_of(api, d)
    assert d["mode"] == "hls" and d["start_position_ms"] == 1_230_000 and d["resume_position_ms"] == 1_234_567
    assert (grant.client, grant.vod_video, grant.vod_height, grant.max_height) == ("android_tv", "transcode", 2160, 720)
    info = d["media_info"]
    assert (info["delivery"], info["max_height"]) == ("transcode", 720)
    assert (info["output_width"], info["output_height"]) == (1280, 720)
    lowest = (await api.post("/playback/resolve", json={**asked, "max_height": 480})).json()
    assert grant_of(api, lowest).max_height == 480 and lowest["media_info"]["output_height"] == 480
    # Without a cap the converted form is held to 1080p, as before.
    plain = (await api.post("/playback/resolve", json={**file, "prefer_hls": True, "replaces": key})).json()
    assert grant_of(api, plain).max_height == 1080
    # A file no taller than the cap is converted at its own size: nothing is scaled up.
    api.c.playback._probe_retry.clear()
    async with api.c.db.session() as session:
        row = (await session.execute(select(Title).where(Title.source_id == "library"))).scalar_one()
        row.extra = {"part_key": "/library/parts/7/file.mkv", "container": "mkv"}
        await session.commit()
    api.c.playback.probe = FakeProbe(probe())  # 1920x1080
    same = (await api.post("/playback/resolve", json={**asked, "max_height": 1080})).json()
    assert grant_of(api, same).vod_video == "transcode" and grant_of(api, same).max_height is None
    assert "max_height" not in same["media_info"]


async def test_a_tv_switching_renderers_releases_its_previous_stream(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    """Into the converted form and back to the file itself: the stream left behind is stopped first."""
    await add_film(api)
    released: list[tuple[str, bool]] = []

    async def release(profile_id: str, session_id: str | None, ref: str, *, include_vod: bool = False) -> int:
        released.append((ref, include_vod))
        return 1

    monkeypatch.setattr(api.c.proxy, "release_replaced", release)
    tv = {"id": "lib:iptv:7", "client": "android_tv"}
    # Back to the file itself, naming the title: the capped stream's encode does not linger.
    back = await api.post("/playback/resolve", json={**tv, "replaces": "lib:iptv:7"})
    assert back.status_code == 200 and back.json()["mode"] == "direct"
    assert released == [("lib:iptv:7", True)]
    # An ordinary resolve, or one that names another title, releases nothing here.
    await api.post("/playback/resolve", json=tv)
    await api.post("/playback/resolve", json={**tv, "replaces": "lib:iptv:8"})
    assert released == [("lib:iptv:7", True)]


# ---------------------------------------------------------------- sessions
@pytest.mark.parametrize("hdr", [False, True])
async def test_the_session_key_carries_the_cap(api: Api, spawned: list, hdr: bool) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(film(UHD if hdr else {**UHD, "pix_fmt": "yuv420p"}))
    variant = "transcode-sdr" if hdr else "transcode"

    async def play(**body: Any) -> list[str]:
        d = (await api.post("/playback/resolve", json={"id": "lib:iptv:7", **body})).json()
        playlist = await api.client.get(local(d["url"]))
        assert playlist.status_code == 200, playlist.text
        return list(api.c.proxy._hls)

    def check_scale(args: list[str], size: str) -> None:
        filters = after(args, "-vf")
        if hdr:
            assert filters.startswith(f"scale={size}:flags=fast_bilinear,libplacebo=")
        else:
            assert filters == f"scale={size},format=yuv420p"

    [original] = await play()
    assert original.endswith(f":vod:{variant}:none:1:0:0")
    args, first = spawned[0]
    check_scale(args, "1920:-2")
    assert after(args, "-maxrate") == "8M"
    # Another quality is another session with its own output, never the first one's segments...
    [capped] = await play(max_height=720)
    assert capped.endswith(f":vod:{variant}:none:1:0:720") and capped != original
    args, second = spawned[1]
    check_scale(args, "1280:720")
    assert after(args, "-maxrate") == "2800k"
    # ...and it replaces this viewer's previous one at once, as a seek does: one transcoder, one connection.
    assert first.stopped and not second.stopped and len(spawned) == 2
    # The same quality again shares the session that is running.
    assert await play(max_height=720) == [capped] and len(spawned) == 2
    [lower] = await play(max_height=480, start_position_ms=600_000)
    assert lower.endswith(f":vod:{variant}:none:1:600:480") and second.stopped
    args, _ = spawned[2]
    assert after(args, "-ss") == "600"
    check_scale(args, "854:480")
    await api.c.proxy.shutdown()


@pytest.mark.parametrize("live", [False, True])
async def test_canvas_quality_reaches_the_encoder_even_at_source_height(api: Api, spawned: list, live: bool) -> None:
    if live:
        await add_m3u(api, FIXTURES / "sample.m3u")
        title_id = (await api.get("/channels")).json()["channels"][0]["id"]
    else:
        await add_film(api)
        api.c.playback.probe = FakeProbe(probe())
        title_id = "lib:iptv:7"
    for height in (720, 1080):
        response = await api.post(
            "/playback/resolve",
            json={
                "id": title_id,
                "prefer_canvas": True,
                "max_height": height,
                "replaces": title_id,
            },
        )
        assert response.status_code == 200, response.text
        descriptor = response.json()
        assert grant_of(api, descriptor).max_height == height
        assert (await api.client.get(local(descriptor["url"]))).status_code == 200
        filters = after(spawned[-1][0], "-vf")
        assert f"min(ih,{height})" in filters and filters.startswith("fps=")
    await api.c.proxy.shutdown()


# ---------------------------------------------------------------- a TV's quality: 4K, HDR kept, a rate of its own
SDR = {"height": 2160, "hdr": False, "deep": False, "dolby_only": False}
HDR = {"height": 2160, "hdr": True, "deep": True, "dolby_only": False}


def test_a_tv_quality_is_hevc_only_where_h264_cannot_do_the_job() -> None:
    def quality(asked: int | None, kbps: int | None, decodes: str | None, hw: str = "nvenc", **source: Any) -> Any:
        return tv_quality(asked=asked, kbps=kbps, decodes=decodes, hw=hw, **source)

    # 4K of an 8-bit film: HEVC Main, at the rate asked for or the default of the class.
    assert quality(2160, 15000, "main", **SDR) == (2160, 15000, "main")
    assert quality(2160, None, "main10", **SDR) == (2160, 25000, "main")
    # 1080p and below of an 8-bit film stay H.264, which every TV decodes.
    assert quality(1080, 8000, "main10", **SDR) == (1080, 8000, None)
    assert quality(720, None, "main10", **SDR) == (720, 2800, None)
    # An HDR film keeps its colours at every size when the TV decodes 10-bit HEVC.
    assert quality(2160, 40000, "main10", **HDR) == (2160, 40000, "main10")
    assert quality(1080, 12000, "main10", **HDR) == (1080, 12000, "main10")
    assert quality(480, None, "main10", **HDR) == (480, 1400, "main10")
    # A TV with an 8-bit decoder gets 4K of the HDR film tone-mapped to HEVC Main; below 4K, as one that
    # names no decoder, H.264 at 1080p at most (tone-mapped too).
    assert quality(2160, 25000, "main", **HDR) == (2160, 25000, "main")
    assert quality(1080, 8000, "main", **HDR) == (1080, 8000, None)
    assert quality(2160, 25000, None, **SDR) == (1080, 25000, None)
    # A screen that shows no HDR: tone-mapped the same way, even with a 10-bit decoder. One that did not say keeps HDR.
    assert quality(2160, 25000, "main10", screen_hdr=False, **HDR) == (2160, 25000, "main")
    assert quality(1080, 8000, "main10", screen_hdr=False, **HDR) == (1080, 8000, None)
    assert quality(2160, 25000, "main10", screen_hdr=True, **HDR) == (2160, 25000, "main10")
    assert quality(2160, 25000, "main", screen_hdr=False, **SDR) == (2160, 25000, "main")
    # Without NVENC here there is no HEVC, and Dolby Vision alone means nothing to an ordinary decoder.
    assert quality(2160, 15000, "main10", hw="none", **HDR) == (1080, 15000, None)
    assert quality(2160, 15000, "main10", hw="vaapi", **SDR) == (1080, 15000, None)
    assert quality(1080, 15000, "main10", **{**HDR, "hdr": False, "dolby_only": True}) == (1080, 15000, None)
    # ...though in 4K it is tone-mapped here, as at 1080p, and sent as HEVC Main.
    assert quality(2160, 15000, "main10", **{**HDR, "hdr": False, "dolby_only": True}) == (2160, 15000, "main")
    # A rate alone on a file no taller than its class: the size stays, the ceiling holds.
    assert quality(1080, 5000, "main10", height=1080, hdr=False, deep=False, dolby_only=False) == (1080, 5000, None)
    assert quality(1080, None, "main10", height=1080, hdr=False, deep=False, dolby_only=False) == (None, None, None)
    # The decoder's fallback (nothing asked): 1080p at most, and no rate of its own.
    assert quality(None, None, None, **SDR) == (1080, None, None)
    assert quality(None, None, None, height=720, hdr=False, deep=False, dolby_only=False) == (None, None, None)


def test_the_4k_quality_is_3840_wide_at_most() -> None:
    assert output_size(3840, 2160, 2160) == (3840, 2160) and output_size(3840, 1600, 2160) == (3840, 1600)
    assert output_size(7680, 4320, 2160) == (3840, 2160)
    # Every other quality is still 1920 wide at most.
    assert output_size(3840, 1600, 1080) == (1920, 800) and output_size(3840, 2160, None) == (1920, 1080)


def test_hevc_keeps_the_frames_on_the_gpu_and_falls_back_to_h264(tmp_path: Path) -> None:
    source = {"video": "transcode", "codec": "hevc", "width": 3840, "height": 2160, "color_convert": True}
    chain = attempts(tmp_path, hw="nvenc", hevc="main10", max_height=2160, max_kbps=25000, **source)
    assert [label for label, _ in chain] == ["hevc+cuda", "hevc", "nvenc-sdr", "libx264-sdr"]
    gpu, soft = chain[0][1], chain[1][1]
    for args in (gpu, soft):
        assert after(args, "-c:v") == "hevc_nvenc"
        assert (after(args, "-maxrate"), after(args, "-bufsize")) == ("25000k", "50000k")
        assert after(args, "-force_key_frames") == "expr:gte(t,n_forced*4)"
        assert (after(args, "-c:a"), after(args, "-ac"), after(args, "-b:a")) == ("aac", "2", "160k")
        assert "libplacebo" not in " ".join(args)  # the colours are the source's: nothing is tone-mapped
    # At the source's own size nothing is scaled; decoded on the GPU the frames stay there.
    assert (after(gpu, "-hwaccel"), after(gpu, "-hwaccel_output_format")) == ("cuda", "cuda") and "-vf" not in gpu
    assert "-hwaccel" not in soft and after(soft, "-vf") == "format=p010le"
    # The fallback is the H.264 every TV gets: tone-mapped, 1080p at most, the rate kept.
    assert "scale=1920:1080" in after(chain[2][1], "-vf") and after(chain[2][1], "-c:v") == "h264_nvenc"
    assert after(chain[3][1], "-maxrate") == "25000k"
    # A lower class is scaled on the GPU (or in software when the GPU cannot decode the file).
    lower = attempts(tmp_path, hw="nvenc", hevc="main10", max_height=1080, max_kbps=8000, **source)
    assert (
        after(lower[0][1], "-vf") == "scale_cuda=1920:1080"
        and after(lower[1][1], "-vf") == "scale=1920:1080,format=p010le"
    )
    assert after(lower[0][1], "-maxrate") == "8000k"
    # An 8-bit film in 4K is HEVC Main; a codec the GPU does not decode skips the first attempt.
    eight = {"video": "transcode", "codec": "prores", "width": 3840, "height": 1600}
    chain = attempts(tmp_path, hw="nvenc", hevc="main", max_height=2160, max_kbps=15000, **eight)
    assert [label for label, _ in chain] == ["hevc", "nvenc", "libx264"]
    assert (
        after(chain[0][1], "-vf") == "format=yuv420p" and after(chain[1][1], "-vf") == "scale=1920:800,format=yuv420p"
    )
    # Without NVENC the plan is never HEVC, whatever the grant says.
    assert [label for label, _ in attempts(tmp_path, hw="none", hevc="main", max_height=2160, **eight)] == ["libx264"]


def test_a_rate_of_its_own_holds_h264_without_resizing(tmp_path: Path) -> None:
    plan = {"video": "transcode", "codec": "h264", "width": 1920, "height": 1080, "max_height": 1080}
    for _, args in attempts(tmp_path, hw="nvenc", max_kbps=12000, **plan):
        assert after(args, "-vf") == "format=yuv420p"
        assert (after(args, "-maxrate"), after(args, "-bufsize")) == ("12000k", "24000k")
    # A taller file is still scaled, at the rate asked for instead of the class's own.
    taller = {**plan, "width": 3840, "height": 2160}
    for _, args in attempts(tmp_path, hw="nvenc", max_kbps=20000, **taller):
        assert after(args, "-vf") == "scale=1920:1080,format=yuv420p" and after(args, "-maxrate") == "20000k"


async def test_the_tv_picks_4k_hdr_and_a_rate(api: Api, spawned: list) -> None:
    """The whole path: the TV's request, the grant, what the descriptor reports, the stream that starts."""
    await api.accept_disclaimer()
    key = "lib:library:7"
    async with api.c.db.session() as session:
        config = api.c.crypto.encrypt_json({"server_url": MANAGER, "token": "fixture"})
        session.add(Source(id="library", type="plex", name="Library", config_enc=config))
        extra = {"part_key": "/library/parts/7/file.mkv", "container": "mkv"}
        session.add(Title(source_id="library", ext_id="7", kind="movie", title="The Mill", extra=extra))
        await session.commit()
    api.c.playback.probe = FakeProbe(film({**UHD, "transfer": "smpte2084"}))
    file = {"id": key, "client": "android_tv", "variant_id": key, "source_id": "library"}
    # Software encoding here: no HEVC is offered, and 4K falls to H.264 at 1080p.
    assert (await api.post("/playback/resolve", json=file)).json()["tv_hevc_available"] is False
    ask = {
        **file,
        "prefer_hls": True,
        "replaces": key,
        "max_height": 2160,
        "max_bitrate_kbps": 25000,
        "video_hevc": "main10",
    }
    soft = (await api.post("/playback/resolve", json=ask)).json()
    assert (grant_of(api, soft).max_height, grant_of(api, soft).hevc) == (1080, None)
    assert soft["media_info"]["max_height"] == 1080 and soft["media_info"]["output_height"] == 1080
    # With NVENC: HEVC with the film's own colours, at its own size, held to the rate asked for.
    await api.patch("/settings", json={"transcode_hw": "nvenc"})
    direct = (await api.post("/playback/resolve", json=file)).json()
    assert direct["tv_hevc_available"] is True and direct["tv_compatible_available"] is True
    d = (await api.post("/playback/resolve", json=ask)).json()
    grant = grant_of(api, d)
    assert (grant.vod_video, grant.max_height, grant.max_kbps, grant.hevc) == ("transcode", 2160, 25000, "main10")
    info = d["media_info"]
    assert (info["delivery"], info["max_height"], info["max_bitrate_kbps"]) == ("transcode", 2160, 25000)
    assert (info["output_width"], info["output_height"]) == (3840, 2160) and d["tv_hevc_available"] is True
    assert (await api.client.get(local(d["url"]))).status_code == 200
    args = spawned[-1][0]
    assert after(args, "-c:v") == "hevc_nvenc" and after(args, "-maxrate") == "25000k" and "-vf" not in args
    # Another rate of the same class is another stream: output encoded for one is never served as the other.
    lower = (await api.post("/playback/resolve", json={**ask, "max_bitrate_kbps": 15000})).json()
    assert (await api.client.get(local(lower["url"]))).status_code == 200
    assert after(spawned[-1][0], "-maxrate") == "15000k" and spawned[-1][0] is not args
    # 1080p of the HDR film is HEVC too (the colours stay); a TV that names no decoder gets H.264.
    hd = (await api.post("/playback/resolve", json={**ask, "max_height": 1080, "max_bitrate_kbps": 8000})).json()
    assert (grant_of(api, hd).max_height, grant_of(api, hd).max_kbps, grant_of(api, hd).hevc) == (1080, 8000, "main10")
    assert (hd["media_info"]["output_width"], hd["media_info"]["output_height"]) == (1920, 1080)
    plain = (await api.post("/playback/resolve", json={**file, "prefer_hls": True, "replaces": key})).json()
    assert (grant_of(api, plain).max_height, grant_of(api, plain).max_kbps, grant_of(api, plain).hevc) == (
        1080,
        None,
        None,
    )
    # A screen that shows no HDR gets the 4K film tone-mapped here, as 8-bit HEVC; one that did not say keeps HDR.
    sdr_screen = {**ask, "device": {"video_codecs": ["h264", "hevc"], "hevc_main10": True, "hdr": []}}
    mapped = (await api.post("/playback/resolve", json=sdr_screen)).json()
    assert (grant_of(api, mapped).max_height, grant_of(api, mapped).hevc) == (2160, "main")
    assert (await api.client.get(local(mapped["url"]))).status_code == 200
    args = spawned[-1][0]
    assert after(args, "-c:v") == "hevc_nvenc" and "libplacebo" in after(args, "-vf")
    unknown = {**ask, "device": {"video_codecs": ["h264", "hevc"], "hevc_main10": True}}
    assert grant_of(api, (await api.post("/playback/resolve", json=unknown)).json()).hevc == "main10"
    shows = {**ask, "device": {"video_codecs": ["hevc"], "hevc_main10": True, "hdr": ["hdr10"]}}
    assert grant_of(api, (await api.post("/playback/resolve", json=shows)).json()).hevc == "main10"


def test_4k_for_a_screen_without_hdr_is_tone_mapped_hevc(tmp_path: Path) -> None:
    source = {"video": "transcode", "codec": "hevc", "width": 3840, "height": 2160, "color_convert": True}
    chain = attempts(tmp_path, hw="nvenc", hevc="main", max_height=2160, max_kbps=25000, **source)
    assert [label for label, _ in chain] == ["hevc-sdr", "nvenc-sdr", "libx264-sdr"]
    args = chain[0][1]
    assert after(args, "-c:v") == "hevc_nvenc" and after(args, "-maxrate") == "25000k"
    assert after(args, "-vf").startswith("libplacebo=format=yuv420p:") and "apply_dolbyvision=1" in after(args, "-vf")
    assert (after(args, "-color_trc"), after(args, "-init_hw_device")) == ("bt709", "vulkan=colors")
    assert "-hwaccel" not in args  # decoded in software, so Dolby Vision's metadata reaches the filter
    # A wider-than-4K source is scaled first, at source precision.
    wide = attempts(tmp_path, hw="nvenc", hevc="main", max_height=2160, **{**source, "width": 4096})
    assert after(wide[0][1], "-vf").startswith("scale=3840:2024:flags=fast_bilinear,libplacebo")
