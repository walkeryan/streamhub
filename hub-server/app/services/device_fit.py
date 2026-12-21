"""What a TV can play of a file, from what it says it decodes and what the hub knows of the file.

The TV sends its decoders with each request (``PlaybackRequest.device``); the answer
(``PlaybackDescriptor.device_gaps``) names what it cannot play, so the TV asks for the converted
form before it tries, instead of finding out by failing (or, for a Dolby Vision-only picture, by
showing the wrong colours). Only what is known on both sides counts: an unknown codec, or a TV
that did not say, is no gap.
"""

from __future__ import annotations

import re
from typing import Any

from app.services.media_probe import cached_probe
from app.services.video_quality import quality_of

VIDEO = {
    "h264": "h264",
    "avc": "h264",
    "avc1": "h264",
    "hevc": "hevc",
    "h265": "hevc",
    "vp9": "vp9",
    "av1": "av1",
    "mpeg2video": "mpeg2",
    "mpeg2": "mpeg2",
    "vc1": "vc1",
    "wvc1": "vc1",
    "mpeg4": "mpeg4",
}
AUDIO = {
    "aac": "aac",
    "ac3": "ac3",
    "eac3": "eac3",
    "dts": "dts",
    "dca": "dts",
    "truehd": "truehd",
    "flac": "flac",
    "opus": "opus",
    "mp3": "mp3",
    "vorbis": "vorbis",
    "mp2": "mp2",
}
HDR_TRANSFERS = ("smpte2084", "arib-std-b67")


def _audio(codec: Any) -> str | None:
    name = str(codec or "").lower()
    if name.startswith("pcm_"):
        return "pcm"
    return AUDIO.get(name)


def _ten_bit(video: dict[str, Any], profile: Any) -> bool:
    return "10" in str(profile or "") or bool(re.search(r"p0?10(le|be)?$", str(video.get("pix_fmt") or "")))


def gaps(extra: dict[str, Any] | None, device: dict[str, Any]) -> list[str]:
    """What of this file the device cannot play: ``video_codec``, ``hevc_10bit``, ``dolby_vision``, ``audio``."""
    found: list[str] = []
    quality = quality_of(extra) or {}
    probe = cached_probe(extra) or {}
    raw_video = probe.get("video")
    video = raw_video if isinstance(raw_video, dict) else {}
    codecs = {str(c).lower() for c in device.get("video_codecs") or []}
    codec = VIDEO.get(str(video.get("codec") or quality.get("video_codec") or "").lower())
    if codecs and codec is not None and codec not in codecs:
        found.append("video_codec")
    elif codec == "hevc" and device.get("hevc_main10") is False and _ten_bit(video, quality.get("video_profile")):
        found.append("hevc_10bit")
    # A Dolby Vision picture with no HDR10 or HLG base (profile 5): without a Dolby Vision decoder it
    # plays, but in the wrong colours, so no decoder error ever says so. The same happens with a decoder
    # that does not list the file's profile, or on a screen that says it shows no Dolby Vision.
    if (
        codecs
        and video.get("dolby_vision")
        and video.get("transfer") not in HDR_TRANSFERS
        and "video_codec" not in found
    ):
        profiles = device.get("dolby_vision_profiles")
        screen = device.get("hdr")
        profile = video.get("dv_profile")
        if (
            "dolby_vision" not in codecs
            or (isinstance(profiles, list) and profiles and isinstance(profile, int) and profile not in profiles)
            or (isinstance(screen, list) and "dolby_vision" not in screen)
        ):
            found.append("dolby_vision")
    # Sound: only when not one of the file's tracks is something the TV decodes or passes through.
    plays = {str(c).lower() for c in device.get("audio_codecs") or []}
    tracks = [t for t in probe.get("audio") or [] if isinstance(t, dict)]
    known = [a for t in tracks if (a := _audio(t.get("codec"))) is not None]
    if plays and tracks and len(known) == len(tracks) and not any(a in plays for a in known):
        found.append("audio")
    return found
