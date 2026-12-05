"""Exercise the exact FFmpeg and ID3 wire format used by native HLS and the web player."""

import io
import itertools
import shutil
import subprocess
from pathlib import Path

import pytest
from PIL import Image

from app.proxy.canvas import packed_audio, read_frames
from app.proxy.stream_proxy import canvas_args


@pytest.mark.parametrize("live,with_audio", [(True, True), (False, False)])
def test_real_canvas_segments(tmp_path: Path, live: bool, with_audio: bool) -> None:
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        pytest.skip("ffmpeg is not installed")
    source = tmp_path / "source.mkv"
    inputs = ["-f", "lavfi", "-i", "testsrc2=size=160x90:rate=24"]
    if with_audio:
        inputs += ["-f", "lavfi", "-i", "sine=frequency=440"]
    subprocess.run([ffmpeg, "-loglevel", "error", *inputs, "-t", "4.3", "-c:v", "ffv1", str(source)], check=True)
    subprocess.run(
        canvas_args(ffmpeg, str(source), {}, tmp_path, live=live, vod=None, silent=not with_audio),
        check=True,
        timeout=20,
    )
    segments = sorted(tmp_path.glob("seg_*.ts"))
    assert len(segments) >= 2
    for path in segments:
        packed = packed_audio(path)
        assert packed.startswith(b"ID3\x04") and b"com.apple.streaming.transportStreamTimestamp\0" in packed
        frames = read_frames(packed)
        # Every frame of the 24 fps source is its own JPEG, 1/24 s apart on the audio clock.
        assert len(frames) == 48 or path == segments[-1]
        times = [at for at, _ in frames]
        assert all(abs(b - a - 1000 / 24) <= 1 for a, b in itertools.pairwise(times))
        assert abs(times[0]) <= 50
        for _, jpeg in frames[:: len(frames) - 1 or 1]:
            assert Image.open(io.BytesIO(jpeg)).size == (160, 90)
        # The ID3 tag ends at the last JPEG byte. What follows is an AAC ADTS stream.
        end = 10 + sum(b << shift for b, shift in zip(packed[6:10], (21, 14, 7, 0), strict=True))
        assert packed[end - 2 : end] == b"\xff\xd9"
        assert packed[end] == 0xFF and packed[end + 1] & 0xF0 == 0xF0
    first = packed_audio(segments[0])
    decoded = subprocess.run(
        [ffmpeg, "-v", "error", "-f", "aac", "-i", "pipe:", "-f", "s16le", "-"],
        input=first,
        capture_output=True,
        check=True,
    ).stdout
    assert len(decoded) > 100_000 and bool(any(decoded)) == with_audio


def test_live_canvas_reads_its_source_at_playback_speed(tmp_path: Path) -> None:
    """A source that sends faster than it plays (a start-up backlog, a provider's looping filler clip)
    must not roll the six-segment live window away before a viewer can fetch from it."""
    import time

    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        pytest.skip("ffmpeg is not installed")
    source = tmp_path / "source.mkv"
    subprocess.run(
        [ffmpeg, "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=24", "-f", "lavfi", "-i",
         "sine=frequency=440", "-t", "60", "-c:v", "libx264", "-preset", "ultrafast", str(source)],
        check=True,
    )  # fmt: skip
    proc = subprocess.Popen(canvas_args(ffmpeg, str(source), {}, tmp_path, live=True, vod=None))
    try:
        time.sleep(5)
        newest = max(int(path.stem[4:]) for path in tmp_path.glob("seg_*.ts"))
    finally:
        proc.kill()
        proc.wait()
    # Six seconds of start-up burst and five of playback: about five segments, never the whole minute.
    assert 2 <= newest <= 8


def test_incomplete_segment_cannot_return_a_picture(tmp_path: Path) -> None:
    path = tmp_path / "broken.ts"
    path.write_bytes(b"not a complete transport packet")
    with pytest.raises(ValueError):
        packed_audio(path)


@pytest.mark.parametrize(("rate", "expected"), [(25, 25), (30, 30), (50, 25), (60, 30), ("30000/1001", 29.97)])
def test_canvas_sends_the_source_frame_rate_up_to_30(tmp_path: Path, rate: int | str, expected: float) -> None:
    """Films stay at 24, PAL at 25, NTSC at 30: no repeated or dropped frames. 50 and 60 fps send every other one."""
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        pytest.skip("ffmpeg is not installed")
    source = tmp_path / "source.mkv"
    subprocess.run(
        [ffmpeg, "-v", "error", "-f", "lavfi", "-i", f"testsrc2=size=160x90:rate={rate}", "-t", "4.5",
         "-c:v", "libx264", "-preset", "ultrafast", str(source)],
        check=True,
    )  # fmt: skip
    subprocess.run(
        canvas_args(ffmpeg, str(source), {}, tmp_path, live=False, vod=None, silent=True), check=True, timeout=30
    )
    frames = read_frames(packed_audio(tmp_path / "seg_00000.ts"))
    span = (frames[-1][0] - frames[0][0]) / (len(frames) - 1)
    assert abs(span - 1000 / expected) < 1
    assert abs(len(frames) - 2 * expected) <= 1


@pytest.mark.parametrize(("height", "width"), [(720, 1280), (1080, 1920)])
def test_hd_canvas_sends_full_size_frames(tmp_path: Path, height: int, width: int) -> None:
    from app.proxy.stream_proxy import VodPlan

    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        pytest.skip("ffmpeg is not installed")
    source = tmp_path / "hd.mkv"
    subprocess.run(
        [ffmpeg, "-v", "error", "-f", "lavfi", "-i", "color=size=1920x1080:rate=24", "-t", "3",
         "-c:v", "libx264", "-preset", "ultrafast", str(source)],
        check=True,
    )  # fmt: skip
    args = canvas_args(
        ffmpeg, str(source), {}, tmp_path, live=False, vod=VodPlan(video="canvas", max_height=height), silent=True
    )
    subprocess.run(args, check=True, timeout=30)
    data = packed_audio(tmp_path / "seg_00000.ts")
    frames = read_frames(data)
    assert len(frames) == 48
    for _, jpeg in frames[::12]:
        with Image.open(io.BytesIO(jpeg)) as frame:
            assert frame.size == (width, height)
    end = 10 + sum(b << shift for b, shift in zip(data[6:10], (21, 14, 7, 0), strict=True))
    assert data[end : end + 1] == b"\xff"  # first AAC frame


def test_fps_filter_halves_fast_sources_and_has_a_fallback() -> None:
    from app.proxy.canvas import fps_filter

    assert fps_filter() == "fps='min(30,if(gt(source_fps,31),source_fps/2,if(gt(source_fps,1),source_fps,24)))'"
