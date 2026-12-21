"""Web VOD against the real ffprobe and ffmpeg, on a generated two-second file. No network."""

from __future__ import annotations

import asyncio
import os
import shutil
from pathlib import Path

import pytest

from app.proxy.hls_subtitles import subtitle_playlist, subtitle_segment, windows
from app.proxy.stream_proxy import StreamProxy, VodPlan, named_master
from app.services.device_fit import converted_sound
from app.services.media_probe import MediaProbe
from app.services.playback import picture_subtitle_names, web_vod_plan
from tests.vobsub import write_vobsub

FFMPEG = os.environ.get("STREAMHUB_TEST_FFMPEG") or shutil.which("ffmpeg")
FFPROBE = os.environ.get("STREAMHUB_TEST_FFPROBE") or shutil.which("ffprobe")
pytestmark = pytest.mark.skipif(not (FFMPEG and FFPROBE), reason="ffmpeg and ffprobe are not installed")


async def test_real_probe_and_transcode_of_a_file_no_browser_plays(tmp_path: Path) -> None:
    assert FFMPEG and FFPROBE
    clip = tmp_path / "film.mkv"
    # MPEG-4 video with two AC-3 tracks, the second one French: nothing here plays in a browser.
    generated = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "testsrc=size=320x180:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000"),
        *("-t", "2", "-map", "0:v", "-map", "1:a", "-map", "2:a"),
        *("-c:v", "mpeg4", "-c:a", "ac3", "-ac:a:0", "6", "-ac:a:1", "2"),
        *("-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=fre"),
        *("-disposition:a:0", "default", "-disposition:a:1", "0"),
        str(clip),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await generated.communicate()
    assert generated.returncode == 0, stderr.decode(errors="replace")

    probe = MediaProbe(FFPROBE)
    probe.available = True
    found = await probe.run(str(clip), {})
    assert found is not None
    assert found["video"]["codec"] == "mpeg4" and (found["video"]["width"], found["video"]["height"]) == (320, 180)
    assert [(t["language"], t["codec"], t["channels"], t["default"]) for t in found["audio"]] == [
        ("eng", "ac3", 6, True),
        ("fra", "ac3", 2, False),
    ]
    assert "matroska" in found["container"] and 1500 <= found["duration_ms"] <= 2500
    assert web_vod_plan(found, 1) == "transcode"

    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    plan = VodPlan(video="transcode", hw="none", codec="mpeg4", width=320, audio_track=1, family="viewer")
    session = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan)
    try:
        assert await asyncio.wait_for(session.proc.wait(), 60) == 0
        playlist = (session.workdir / "index.m3u8").read_text()
        assert "#EXT-X-PLAYLIST-TYPE:EVENT" in playlist and playlist.rstrip().endswith("#EXT-X-ENDLIST")
        assert session.complete and proxy._source_use(None) == 0
        segment = await probe.run(str(session.workdir / "seg_00000.ts"), {})
        assert segment is not None
        assert (segment["video"]["codec"], segment["video"]["pix_fmt"]) == ("h264", "yuv420p")
        assert [(t["codec"], t["channels"]) for t in segment["audio"]] == [("aac", 2)]
    finally:
        await proxy.shutdown()
    assert not session.workdir.exists()


async def test_real_converted_form_keeps_both_audio_tracks(tmp_path: Path) -> None:
    assert FFMPEG and FFPROBE
    clip = tmp_path / "film.mkv"
    generated = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "testsrc=size=320x180:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000"),
        *("-t", "6", "-map", "0:v", "-map", "1:a", "-map", "2:a"),
        *("-c:v", "mpeg4", "-c:a", "ac3"),
        *("-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=fre"),
        str(clip),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await generated.communicate()
    assert generated.returncode == 0, stderr.decode(errors="replace")

    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    both = (("eng", "English"), ("fra", "French"))
    plan = VodPlan(
        video="transcode", hw="none", codec="mpeg4", width=320, audio_track=1, family="tv", audio_renditions=both
    )
    session = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan)
    try:
        # Ready means the master playlist is there too: the picture's playlist alone has no sound.
        assert (session.workdir / "master.m3u8").exists()
        assert await asyncio.wait_for(session.proc.wait(), 60) == 0
        master = (session.workdir / "master.m3u8").read_text()
        media = [line for line in master.splitlines() if line.startswith("#EXT-X-MEDIA:TYPE=AUDIO")]
        assert len(media) == 2 and 'URI="audio_0.m3u8"' in media[0] and 'URI="audio_1.m3u8"' in media[1]
        assert "DEFAULT=YES" in media[1] and 'LANGUAGE="fra"' in media[1]
        assert "index.m3u8" in master.splitlines()
        probe = MediaProbe(FFPROBE)
        probe.available = True
        picture = await probe.run(str(session.workdir / "index_00000.ts"), {})
        sound = await probe.run(str(session.workdir / "audio_1_00000.ts"), {})
        assert picture is not None and picture["video"]["codec"] == "h264" and not picture["audio"]
        assert sound is not None and [(t["codec"], t["channels"]) for t in sound["audio"]] == [("aac", 2)]
    finally:
        await proxy.shutdown()


async def test_real_converted_form_keeps_dolby_and_encodes_other_surround(tmp_path: Path) -> None:
    assert FFMPEG and FFPROBE
    clip = tmp_path / "film.mkv"
    # 5.1 Dolby Digital and 5.1 lossless (FLAC, as a TrueHD or DTS-HD track would be): one is kept, one encoded.
    generated = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "testsrc=size=320x180:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000"),
        *("-t", "6", "-map", "0:v", "-map", "1:a", "-map", "2:a"),
        *("-c:v", "mpeg4", "-c:a:0", "ac3", "-c:a:1", "flac", "-ac", "6"),
        *("-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=fre"),
        str(clip),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await generated.communicate()
    assert generated.returncode == 0, stderr.decode(errors="replace")

    probe = MediaProbe(FFPROBE)
    probe.available = True
    found = await probe.run(str(clip), {})
    assert found is not None
    sound = converted_sound(found["audio"], ["aac", "ac3", "eac3"])
    assert sound == ["copy", "eac3/6"]
    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    both = (("eng", "English"), ("fra", "French"))
    plan = VodPlan(
        video="transcode",
        hw="none",
        codec="mpeg4",
        width=320,
        family="tv",
        audio_renditions=both,
        audio_out=tuple(sound),
    )
    session = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan)
    try:
        assert await asyncio.wait_for(session.proc.wait(), 60) == 0
        kept = await probe.run(str(session.workdir / "audio_0_00000.ts"), {})
        encoded = await probe.run(str(session.workdir / "audio_1_00000.ts"), {})
        assert kept is not None and [(t["codec"], t["channels"]) for t in kept["audio"]] == [("ac3", 6)]
        assert encoded is not None and [(t["codec"], t["channels"]) for t in encoded["audio"]] == [("eac3", 6)]
    finally:
        await proxy.shutdown()


async def test_real_converted_form_serves_text_subtitles_in_step_with_the_picture(tmp_path: Path) -> None:
    assert FFMPEG and FFPROBE
    srt = tmp_path / "film.srt"
    srt.write_text("1\n00:00:02,000 --> 00:00:04,000\nHello\n\n2\n00:00:06,000 --> 00:00:07,500\nWorld\n\n")
    clip = tmp_path / "film.mkv"
    generated = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "testsrc=size=320x180:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-i", str(srt)),
        *("-t", "10", "-map", "0:v", "-map", "1:a", "-map", "2:s"),
        *("-c:v", "mpeg4", "-c:a", "ac3", "-c:s", "srt", "-metadata:s:s:0", "language=eng"),
        str(clip),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await generated.communicate()
    assert generated.returncode == 0, stderr.decode(errors="replace")

    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    plan = VodPlan(
        video="transcode",
        hw="none",
        codec="mpeg4",
        width=320,
        start_s=3,
        family="tv",
        audio_renditions=(("eng", "English"),),
        subtitle_tracks=((0, "eng", "English", False),),
    )
    session = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan)
    try:
        assert await asyncio.wait_for(session.proc.wait(), 60) == 0
        master = named_master((session.workdir / "master.m3u8").read_text(), ["English"], plan.subtitle_tracks)
        assert any(
            line.startswith("#EXT-X-MEDIA:TYPE=SUBTITLES") and 'URI="sub_0.m3u8"' in line
            for line in master.splitlines()
        )
        assert 'SUBTITLES="subs"' in master
        index = (session.workdir / "index.m3u8").read_text()
        vtt = (session.workdir / "sub_0.vtt").read_text()
        # The picture keeps the film's own clock, so the subtitles' times line up with it.
        probe = MediaProbe(FFPROBE)
        probe.available = True
        spans = windows(index, plan.start_s)
        assert spans and spans[0].number == 0
        slices = {w.number: subtitle_segment(vtt, index, w.number, plan.start_s) or "" for w in spans}
        assert "Hello" in slices[0]  # still showing when the film starts at 3 s
        assert sum("World" in s for s in slices.values()) == 1
        assert sum("Hello" in s for s in slices.values()) == 1
        assert all(s.startswith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,") for s in slices.values())
        first = await asyncio.create_subprocess_exec(
            FFPROBE,
            *("-v", "error", "-select_streams", "v:0", "-show_entries", "packet=pts_time"),
            *("-read_intervals", "%+#1", "-of", "csv=p=0"),
            str(session.workdir / "index_00000.ts"),
            stdout=asyncio.subprocess.PIPE,
        )
        out, _ = await first.communicate()
        assert 2.5 < float(out.decode().split()[0].strip(",")) < 3.5
        assert "sub_0_00000.vtt" in subtitle_playlist(index, 0)
    finally:
        await proxy.shutdown()


async def _brightness(ffmpeg: str, playlist: Path, at_s: float) -> float:
    """How bright the strip where the subtitle is drawn is, at ``at_s`` into the stream (0 black, 255 white)."""
    grab = await asyncio.create_subprocess_exec(
        ffmpeg,
        *("-hide_banner", "-loglevel", "error", "-nostdin", "-i", str(playlist), "-ss", str(at_s)),
        *("-frames:v", "1", "-vf", "crop=200:30:60:140,format=gray", "-f", "rawvideo", "-"),
        stdout=asyncio.subprocess.PIPE,
    )
    out, _ = await grab.communicate()
    assert out
    return sum(out) / len(out)


async def test_real_converted_form_draws_a_dvd_subtitle_into_the_picture(tmp_path: Path) -> None:
    assert FFMPEG and FFPROBE
    # A white box from 1 s to 2.5 s on a DVD's 720x480 canvas, over a black 320x180 picture.
    idx = write_vobsub(tmp_path / "subs", at_s=1.0, show_s=1.5, box=(260, 380, 200, 40))
    clip = tmp_path / "film.mkv"
    generated = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "color=c=black:size=320x180:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-i", str(idx)),
        *("-t", "4", "-map", "0:v", "-map", "1:a", "-map", "2:s"),
        *("-c:v", "mpeg4", "-c:a", "ac3", "-c:s", "copy"),
        str(clip),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await generated.communicate()
    assert generated.returncode == 0, stderr.decode(errors="replace")
    probe = MediaProbe(FFPROBE)
    probe.available = True
    found = await probe.run(str(clip), {})
    assert found is not None
    assert picture_subtitle_names(found["subtitles"]) == [[0, "eng", "English", False]]

    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    plan = VodPlan(video="transcode", hw="none", codec="mpeg4", width=320, height=180, family="tv", burn_subtitle=0)
    session = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan)
    try:
        assert await asyncio.wait_for(session.proc.wait(), 60) == 0
        playlist = session.workdir / "index.m3u8"
        # Drawn only while it shows, and never waited on before its first line.
        assert await _brightness(FFMPEG, playlist, 0.5) < 2
        assert await _brightness(FFMPEG, playlist, 1.5) > 30
        assert await _brightness(FFMPEG, playlist, 3.5) < 2
    finally:
        await proxy.shutdown()
