"""What is playing and how it reaches the viewer: the facts behind the player's stream information.

Everything here is read from the cached media probe (``Title.extra["probe"]``) and from the plan the
resolver made for the stream. Only neutral facts leave the server: codecs, sizes, rates, and whether
the file is sent as it is, remuxed or transcoded. Never a URL, a host name or anything from the
source's configuration other than the name the owner gave it.
"""

from __future__ import annotations

from typing import Any

# Encoders that run on a GPU (the ``transcode_hw`` setting); anything else encodes in software.
HARDWARE_ENCODERS = {"nvenc", "vaapi", "qsv"}
# A transcode for a browser is at most this wide (``vod_ffmpeg_attempts``).
MAX_WIDTH = 1920
# The 2160 quality is for a TV alone (``tv_quality``), and is this wide at most.
UHD_WIDTH = 3840
# The qualities a viewer can cap a film at (``max_height``), and the video bit rate in kbit/s each is
# held to unless the request names its own (``max_bitrate_kbps``, a TV's choice). The audio beside it
# is always 160 kbit/s AAC, so a client can say what an hour will cost.
QUALITY_KBPS = {2160: 25000, 1080: 5000, 720: 2800, 480: 1400}
# An uncapped transcode is held to this much video.
UNCAPPED_KBPS = 8000
# ffprobe's ``color_transfer`` values that mean high dynamic range.
HDR_TRANSFERS = {"smpte2084": "hdr10", "arib-std-b67": "hlg"}


def frame_rate(raw: Any) -> float | None:
    """ffprobe's ``avg_frame_rate`` ("24000/1001") as frames per second; ``None`` for "0/0" and the like."""
    try:
        top, _, bottom = str(raw).partition("/")
        rate = float(top) / float(bottom or 1)
    except (ValueError, ZeroDivisionError):
        return None
    return round(rate, 3) if 0 < rate < 1000 else None


def dynamic_range(transfer: Any) -> str | None:
    """``sdr``, ``hdr10`` or ``hlg`` from the transfer characteristic; ``None`` when the file does not say."""
    name = str(transfer or "").lower()
    if not name or name in ("unknown", "unspecified", "reserved"):
        return None
    return HDR_TRANSFERS.get(name, "sdr")


def _even(value: float) -> int:
    return max(2, round(value / 2) * 2)


def capped_height(height: Any, max_height: int | None) -> int | None:
    """The cap that takes effect: only for a source known to be taller. Otherwise the file is
    delivered as it would be without one, and nothing is ever scaled up."""
    if max_height not in QUALITY_KBPS or not isinstance(height, int) or isinstance(height, bool):
        return None
    return max_height if height > max_height else None


def cap_height(cap_kbps: int) -> int:
    """The tallest quality whose rate fits under a bit rate cap; 480 when none does."""
    return max((height for height, kbps in QUALITY_KBPS.items() if kbps <= cap_kbps), default=min(QUALITY_KBPS))


def within_cap(max_height: int | None, kbps: int | None, cap: int | None) -> tuple[int | None, int | None]:
    """The quality a playback request asks for (``max_height``, a TV's ``max_bitrate_kbps``) held to the
    server's bit rate cap for where it comes from. ``None`` is no cap.

    Never raised: a lower quality or rate the client asked for is kept. The height comes down to the
    tallest quality whose rate fits under the cap (``cap_height``: 8000 kbit/s is 1080p at most), and a
    rate the client named comes down to the cap.
    """
    if cap is None:
        return max_height, kbps
    top = cap_height(cap)
    height = None if max_height is None and top == 2160 else min(max_height or top, top)
    return height, None if kbps is None else min(kbps, cap)


def held_to_cap(max_height: int | None, kbps: int | None, cap: int | None) -> int | None:
    """The rate ceiling of a transcode under a bit rate cap: ``kbps`` as it was when the rate the transcode
    gets anyway (``kbps``, else its quality's, else an uncapped transcode's) fits under the cap, else the cap."""
    if cap is None:
        return kbps
    rate = kbps or QUALITY_KBPS.get(max_height or 0) or UNCAPPED_KBPS
    return cap if rate > cap else kbps


def output_size(width: int | None, height: int | None, max_height: int | None = None) -> tuple[int, int] | None:
    """The picture size a transcode delivers, keeping the shape: ``None`` when the source's is unknown."""
    if not width or not height:
        return None
    limit = UHD_WIDTH if max_height == 2160 else MAX_WIDTH
    if width > limit:
        width, height = limit, _even(height * limit / width)
    if max_height and height > max_height:
        width, height = _even(width * max_height / height), max_height
    return width, height


def encoder_kind(delivery: str, hw: str) -> str | None:
    """Who encodes the video of a transcode. A hardware encoder that fails to start falls back to
    software for that session (``StreamProxy.hls_session``); this is the plan, made before it starts."""
    if delivery != "transcode":
        return None
    return "hardware" if hw in HARDWARE_ENCODERS else "software"


def _positive(value: Any) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) and value > 0 else None


def media_info(
    *,
    source_name: str | None,
    probe: dict[str, Any] | None,
    audio_track: int | None,
    mode: str,
    video_plan: str | None,
    hw: str,
    live_transcode: bool = False,
    max_height: int | None = None,
    max_bitrate_kbps: int | None = None,
) -> dict[str, Any] | None:
    """The ``media_info`` of a playback descriptor; ``None`` for a title another app plays.

    ``video_plan`` is the web VOD plan (``copy`` or ``transcode``, ``None`` without one),
    ``live_transcode`` a channel whose source asks for transcoding, ``max_height`` the quality
    cap in force (``capped_height``, or the quality a TV chose) and ``max_bitrate_kbps`` the video
    rate a TV held it to. Whatever is unknown is ``None`` and is left out of the answer by the schema.
    """
    if mode == "handoff":
        return None
    raw_video = probe.get("video") if probe else None
    video = raw_video if isinstance(raw_video, dict) else {}
    raw_audio = probe.get("audio") if probe else None
    tracks = [t for t in raw_audio if isinstance(t, dict)] if isinstance(raw_audio, list) else []
    index = audio_track if audio_track is not None else next((i for i, t in enumerate(tracks) if t.get("default")), 0)
    track = tracks[index] if 0 <= index < len(tracks) else {}
    if video_plan in ("transcode", "canvas") or (mode == "hls" and live_transcode):
        delivery = "transcode"
    else:
        # HLS made by this server without encoding the video is a remux; anything else is the file or feed itself.
        delivery = "remux" if mode == "hls" else "direct"
    width, height = _positive(video.get("width")), _positive(video.get("height"))
    if video_plan == "canvas":
        size = None  # Output is a scaled JPEG tile. The source pixel aspect is not always known.
    elif video_plan == "transcode":
        size = output_size(width, height, max_height)
    else:
        size = (width, height) if width and height else None
    fps = video.get("fps")
    language = str(track.get("language") or "")
    bit_rate = _positive(probe.get("bit_rate")) if probe else None
    return {
        "source_name": (source_name or "")[:80] or None,
        # ffprobe names a family ("matroska,webm"); the first name is the one a viewer recognises.
        "container": str(probe.get("container") or "").split(",")[0][:24] or None if probe else None,
        "bitrate_kbps": bit_rate // 1000 or None if bit_rate else None,
        "video": {
            "codec": str(video.get("codec") or "")[:24] or None,
            "width": width,
            "height": height,
            "frame_rate": fps if isinstance(fps, (int, float)) and not isinstance(fps, bool) and fps > 0 else None,
            "dynamic_range": dynamic_range(video.get("transfer")),
        }
        if video
        else None,
        "audio": {
            "codec": str(track.get("codec") or "")[:24] or None,
            "channels": _positive(track.get("channels")),
            "language": language if language and language != "und" else None,
        }
        if track
        else None,
        "delivery": delivery,
        "encoder": encoder_kind(delivery, "none" if video_plan == "canvas" else hw),
        "output_width": size[0] if size else None,
        "output_height": size[1] if size else None,
        "max_height": max_height if video_plan in ("transcode", "canvas") else None,
        "max_bitrate_kbps": max_bitrate_kbps if video_plan == "transcode" else None,
    }


def tv_quality(
    *,
    asked: int | None,
    kbps: int | None,
    decodes: str | None,
    hw: str,
    height: int | None,
    hdr: bool,
    deep: bool,
    dolby_only: bool,
    screen_hdr: bool | None = None,
) -> tuple[int | None, int | None, str | None]:
    """The converted form of a file for a TV: ``(max_height, max_kbps, hevc)``.

    ``asked`` and ``kbps`` are the quality the viewer chose (``None``: the decoder rejected the file,
    or no ceiling was named) and ``decodes`` what the TV says of its HEVC decoder at 2160p: ``main``
    (8-bit), ``main10`` (10-bit too) or nothing. ``hdr`` is a source with a PQ or HLG transfer,
    ``deep`` one of more than 8 bits, ``dolby_only`` a Dolby Vision file without such a transfer,
    whose picture means nothing to an ordinary decoder.

    H.264 is what every TV decodes, so it is the answer wherever it does the job: 8-bit sources at
    1080p and below. HEVC (``hevc`` names its profile) is for what H.264 cannot carry on a TV: a
    picture above 1080p, and a source of more than 8 bits, which is then sent with its own colours
    (HDR stays HDR) instead of being tone-mapped on this server. It needs an NVENC encoder here and
    a TV that said it decodes the profile; without either the stream is H.264 at 1080p at most.

    An HDR film that cannot reach the screen as HDR is tone-mapped here, and its 4K form is sent as
    8-bit HEVC Main: for a TV whose decoder is 8-bit only, a screen that shows no HDR (``screen_hdr``
    False; ``None`` is a TV that did not say) and a Dolby Vision-only picture. The plan's
    ``color_convert`` does the mapping (``vod_ffmpeg_attempts``: "hevc-sdr").
    """
    top = asked or 1080
    profile = "main10" if deep or hdr else "main"
    keeps_hdr = decodes == "main10" and not dolby_only and screen_hdr is not False
    if profile == "main10" and not keeps_hdr and decodes in ("main", "main10") and top == 2160:
        profile = "main"  # tone-mapped to SDR here, as the 1080p H.264 form already is
    able = hw == "nvenc" and (
        (profile == "main" and decodes in ("main", "main10")) or (profile == "main10" and keeps_hdr)
    )
    hevc = profile if able and (top == 2160 or profile == "main10") else None
    if hevc is None:
        top = min(top, 1080)
    if asked is None:
        # The decoder's fallback: the cap is in force only on a taller file, at the rate of an uncapped transcode.
        return capped_height(height, top), None, hevc
    if kbps is None and hevc is None and capped_height(height, top) is None:
        # No ceiling named and nothing to scale down: as the fallback sends it.
        return None, None, None
    return top, kbps or QUALITY_KBPS[top], hevc
