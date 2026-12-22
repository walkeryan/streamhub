"""device_fit.gaps: what of a file a TV cannot play, from what it decodes and what is known of the file."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from app.services.device_fit import converted_sound, gaps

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


def test_dolby_vision_without_an_hdr_base_needs_a_decoder_for_its_profile_and_a_screen_that_shows_it() -> None:
    dv_tv = {**TV, "video_codecs": [*TV["video_codecs"], "dolby_vision"], "dolby_vision_profiles": [5, 8]}
    p5 = {"codec": "hevc", "pix_fmt": "yuv420p10le", "dolby_vision": True, "dv_profile": 5}
    assert gaps(probed(p5, "eac3"), dv_tv) == []
    assert gaps(probed(p5, "eac3"), {**dv_tv, "dolby_vision_profiles": [8]}) == ["dolby_vision"]
    # A screen that says it shows HDR10 only; one that said nothing is not judged.
    assert gaps(probed(p5, "eac3"), {**dv_tv, "hdr": ["hdr10"]}) == ["dolby_vision"]
    assert gaps(probed(p5, "eac3"), {**dv_tv, "hdr": ["hdr10", "dolby_vision"]}) == []
    assert gaps(probed(p5, "eac3"), {**dv_tv, "hdr": None}) == []
    # A decoder that listed no profiles, or a file probed before the profile was kept, is not judged by profile.
    assert gaps(probed(p5, "eac3"), {**dv_tv, "dolby_vision_profiles": None}) == []
    assert gaps(probed({**p5, "dv_profile": None}, "eac3"), {**dv_tv, "dolby_vision_profiles": [8]}) == []
    # Profile 7 and 8 carry an HDR10 base, which any HDR TV shows.
    p7 = {**p5, "dv_profile": 7, "transfer": "smpte2084"}
    assert gaps(probed(p7, "truehd"), {**dv_tv, "audio_codecs": ["truehd"]}) == []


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


def test_the_probe_keeps_the_dolby_vision_profile() -> None:
    from app.services.media_probe import parse_probe

    stream = {
        "codec_type": "video",
        "codec_name": "hevc",
        "width": 3840,
        "height": 2160,
        "pix_fmt": "yuv420p10le",
        "side_data_list": [{"side_data_type": "DOVI configuration record", "dv_profile": 5}],
    }
    probe = parse_probe({"streams": [stream], "format": {}})
    assert probe is not None
    assert probe["video"]["dolby_vision"] is True and probe["video"]["dv_profile"] == 5


def test_converted_sound_keeps_dolby_and_surround_the_tv_plays() -> None:
    tracks = [
        {"codec": "eac3", "channels": 6},  # Dolby Digital Plus, maybe with Atmos: untouched
        {"codec": "dts", "channels": 8},  # 7.1 becomes 5.1
        {"codec": "aac", "channels": 2},
        {"codec": "truehd", "channels": 6},
        {"codec": "ac3", "channels": 2},  # stereo Dolby is not kept: stereo AAC
    ]
    assert converted_sound(tracks, ["aac", "ac3", "eac3"]) == ["copy", "eac3/6", "", "eac3/6", ""]
    # Only AC-3: E-AC-3 is encoded as AC-3; no Dolby at all: 5.1 AAC, which every Android TV decodes.
    assert converted_sound(tracks, ["AAC", "ac3"]) == ["ac3/6", "ac3/6", "", "ac3/6", ""]
    assert converted_sound(tracks, ["aac"]) == ["aac/6", "aac/6", "", "aac/6", ""]
    # Four channels stay four.
    assert converted_sound([{"codec": "flac", "channels": 4}], ["aac"]) == ["aac/4"]


def test_converted_sound_is_stereo_as_before_when_nothing_would_change() -> None:
    tracks = [{"codec": "dts", "channels": 6}]
    assert converted_sound(tracks, None) == [] and converted_sound(tracks, []) == []  # the TV did not say
    assert converted_sound([{"codec": "aac", "channels": 2}, {"codec": "mp3", "channels": 1}], ["eac3"]) == []
    # A series whose two tracks were stereo Dolby Digital Plus played silent on a TV that had refused the
    # file itself: the converted stream carried the same sound. Both are stereo AAC now.
    assert converted_sound([{"codec": "eac3", "channels": 2}, {"codec": "eac3", "channels": 2}], ["aac", "eac3"]) == []
    # An unknown or malformed channel count is treated as stereo.
    assert converted_sound([{"codec": "dts", "channels": True}, {"codec": "dts"}], ["eac3"]) == []
