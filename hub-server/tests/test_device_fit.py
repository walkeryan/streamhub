"""device_fit.gaps: what of a file a TV cannot play, from what it decodes and what is known of the file."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from app.services.device_fit import gaps

TV = {"video_codecs": ["h264", "hevc", "vp9"], "hevc_main10": True, "audio_codecs": ["aac", "ac3", "eac3"]}


def probed(video: dict[str, Any] | None = None, *audio: str) -> dict[str, Any]:
    return {
        "probe": {
            "video": video,
            "audio": [{"index": i, "codec": c} for i, c in enumerate(audio)],
            "probed_at": datetime.now(UTC).isoformat(),
        }
    }


def test_a_file_the_tv_decodes_has_no_gaps() -> None:
    assert gaps(probed({"codec": "h264", "pix_fmt": "yuv420p"}, "aac", "dts"), TV) == []
    assert gaps(probed({"codec": "hevc", "pix_fmt": "yuv420p10le", "transfer": "smpte2084"}, "eac3"), TV) == []


def test_a_picture_with_no_decoder_is_a_gap_from_the_probe_or_the_library_server() -> None:
    assert gaps(probed({"codec": "av1"}, "aac"), TV) == ["video_codec"]
    assert gaps(probed({"codec": "mpeg2video"}, "ac3"), TV) == ["video_codec"]
    # No probe: Plex or Jellyfin said what the file is.
    assert gaps({"av": {"codec": "vc1", "width": 1920, "height": 1080}}, TV) == ["video_codec"]


def test_ten_bit_hevc_needs_a_ten_bit_decoder() -> None:
    eight_bit_only = {**TV, "hevc_main10": False}
    assert gaps(probed({"codec": "hevc", "pix_fmt": "yuv420p10le"}, "aac"), eight_bit_only) == ["hevc_10bit"]
    assert gaps({"av": {"codec": "hevc", "profile": "main 10"}}, eight_bit_only) == ["hevc_10bit"]
    assert gaps(probed({"codec": "hevc", "pix_fmt": "yuv420p"}, "aac"), eight_bit_only) == []
    # A TV that did not say is not judged.
    assert gaps(probed({"codec": "hevc", "pix_fmt": "yuv420p10le"}, "aac"), {**TV, "hevc_main10": None}) == []


def test_dolby_vision_without_an_hdr_base_needs_a_dolby_vision_decoder() -> None:
    only = {"codec": "hevc", "pix_fmt": "yuv420p10le", "dolby_vision": True}
    assert gaps(probed(only, "eac3"), TV) == ["dolby_vision"]
    assert gaps(probed(only, "eac3"), {**TV, "video_codecs": [*TV["video_codecs"], "dolby_vision"]}) == []
    # Profile 8 and 7 carry an HDR10 base the TV shows when it has no Dolby Vision decoder.
    assert gaps(probed({**only, "transfer": "smpte2084"}, "eac3"), TV) == []


def test_sound_is_a_gap_only_when_no_track_plays() -> None:
    assert gaps(probed({"codec": "h264"}, "dts", "truehd"), TV) == ["audio"]
    assert gaps(probed({"codec": "h264"}, "truehd", "ac3"), TV) == []
    assert gaps(probed({"codec": "h264"}, "pcm_s24le"), TV) == ["audio"]
    assert gaps(probed({"codec": "h264"}, "pcm_s24le"), {**TV, "audio_codecs": ["pcm"]}) == []
    # A track of a codec the hub does not know is never held against the TV.
    assert gaps(probed({"codec": "h264"}, "dts", "cook"), TV) == []


def test_nothing_known_is_no_gap() -> None:
    assert gaps({}, TV) == []
    assert gaps(None, TV) == []
    assert gaps(probed({"codec": "av1"}, "dts"), {}) == []
    assert gaps(probed({"codec": "weird"}, "aac"), TV) == []
