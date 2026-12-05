"""The picture and sound a library copy offers, for the badges on a title page (4K, Dolby Vision, Atmos).

Three places can say it, best first:

- the media probe (``Title.extra["probe"]``): what ffprobe read from the file itself;
- the library server's own description, kept at sync as ``Title.extra["av"]`` (and, for Plex, the
  stream details only a detail request returns, as ``Title.extra["av_streams"]``);
- the provider's quality mark (``Title.quality``, "4K" from an Xtream category or name).

Everything is normalised here into one small dict, so a client never parses a display string:
``resolution`` (``4k``, ``1080p``, ``720p``, ``sd``), ``width``/``height`` when known,
``dynamic_range`` (``dolby_vision``, ``hdr10_plus``, ``hdr10``, ``hlg``, ``sdr``),
``audio_channels`` and ``atmos``, ``video_codec`` (``hevc``) and ``video_profile`` (``Main 10``), and
``subtitles`` (``language``, ``codec``, ``forced``). Unknown facts are left out; ``subtitles`` is an
empty list only when a source listed the file's streams and found none.
"""

from __future__ import annotations

from collections.abc import Iterable
from typing import Any

from app.adapters.language.inferrer import normalise_code
from app.services.media_info import dynamic_range as transfer_range

RESOLUTIONS = ("sd", "720p", "1080p", "4k")
# Higher is better. HLG and HDR10 are both plain HDR; Dolby Vision and HDR10+ carry dynamic metadata.
RANGE_RANK = {"sdr": 0, "hlg": 1, "hdr10": 2, "hdr10_plus": 3, "dolby_vision": 4}


def _positive(value: Any) -> int | None:
    try:
        number = int(value)
    except (TypeError, ValueError):
        return None
    return number if number > 0 and not isinstance(value, bool) else None


def resolution_class(width: Any, height: Any) -> str | None:
    """The class a picture size belongs to, by whichever side says more.

    Films are often cropped to a wider shape than 16:9, so a 4K scope film is 3840x1600 and a 1080p
    one 1920x800: the height alone would call them 1080p and 720p. A 4:3 or 1440x1080 anamorphic
    picture is the other way round, narrow for its height. Either side reaching its class's mark is
    enough, with some room under the nominal size for encodes trimmed of a few black lines.
    """
    w, h = _positive(width), _positive(height)
    if w is None and h is None:
        return None
    w, h = w or 0, h or 0
    if w >= 3200 or h >= 1800:
        return "4k"
    if w >= 1600 or h >= 900:
        return "1080p"
    if w >= 1200 or h >= 700:
        return "720p"
    return "sd"


def resolution_label(label: Any) -> str | None:
    """A provider's resolution word ("4k", "2160", "1080", "720p", "480", "sd", "UHD") as a class."""
    text = str(label or "").strip().lower().removesuffix("p")
    if not text:
        return None
    if text in ("4k", "uhd", "2160", "8k", "4320"):
        return "4k"
    if text in ("1080", "fhd", "1080i"):
        return "1080p"
    if text in ("720", "hd"):
        return "720p"
    if text in ("sd", "480", "576", "360", "240"):
        return "sd"
    return None


def jellyfin_range(range_type: Any, video_range: Any = None) -> str | None:
    """Jellyfin's ``VideoRangeType`` (``DOVIWithHDR10``, ``HDR10Plus``, ``HLG``, ``SDR``…), else ``VideoRange``."""
    text = str(range_type or "").lower()
    if text.startswith("dovi"):
        return "dolby_vision"
    if text == "hdr10plus":
        return "hdr10_plus"
    if text == "hdr10":
        return "hdr10"
    if text == "hlg":
        return "hlg"
    if text == "sdr":
        return "sdr"
    # Older servers only say HDR or SDR.
    plain = str(video_range or "").lower()
    return "hdr10" if plain == "hdr" else "sdr" if plain == "sdr" else None


def says_atmos(*texts: Any) -> bool:
    """Whether an audio stream's codec profile or title names Dolby Atmos."""
    return any("atmos" in str(text or "").lower() for text in texts)


def codec_name(value: Any) -> str | None:
    """A video codec as ffprobe names it (``hevc``, ``h264``), whoever reported it."""
    text = str(value or "").strip().lower()
    if not text:
        return None
    return {"h265": "hevc", "x265": "hevc", "avc": "h264", "avc1": "h264", "x264": "h264", "mpeg2": "mpeg2video"}.get(
        text, text
    )[:24]


def profile_name(value: Any) -> str | None:
    """A codec profile as a file names it: Plex's lower-case ``main 10`` becomes ``Main 10``."""
    text = " ".join(str(value or "").split())[:32]
    if not text:
        return None
    return text.title() if text.islower() else text


def subtitle_track(
    language: Any, codec: Any, forced: Any, *, title: Any = None, external: Any = None
) -> dict[str, Any]:
    """One subtitle track in the shape the title page reads (see ``MediaQuality.subtitles``)."""
    track: dict[str, Any] = {
        "language": normalise_code(str(language or "")) or "und",
        "codec": str(codec).strip().lower()[:24] if codec else None,
        "forced": forced in (True, 1, "1", "true"),
        "title": str(title).strip()[:80] if title else None,
    }
    if external is not None:
        track["external"] = bool(external)
    return {k: v for k, v in track.items() if v is not None}


def plex_av(media: dict[str, Any]) -> dict[str, Any]:
    """What a Plex ``Media`` element says of its picture and sound (the library listing's attributes)."""
    av: dict[str, Any] = {}
    for key in ("width", "height"):
        if (value := _positive(media.get(key))) is not None:
            av[key] = value
    if resolution := resolution_label(media.get("videoResolution")):
        av["resolution"] = resolution
    if (channels := _positive(media.get("audioChannels"))) is not None:
        av["channels"] = channels
    if says_atmos(media.get("audioProfile")):
        av["atmos"] = True
    if codec := codec_name(media.get("videoCodec")):
        av["codec"] = codec
    if profile := profile_name(media.get("videoProfile")):
        av["profile"] = profile
    if media.get("id") is not None:
        av["media_id"] = str(media.get("id"))
    return av


def plex_av_streams(media: dict[str, Any], streams: list[Any]) -> dict[str, Any] | None:
    """The stream details of a Plex ``Part`` (only a detail request lists them): HDR, Dolby Vision, Atmos.

    The audio is the track that plays: the selected one, else the default, else the first.
    ``media_id`` ties the details to the file they describe, so a replaced file does not inherit them.
    """
    rows = [s for s in streams if isinstance(s, dict)]
    video = next((s for s in rows if str(s.get("streamType")) == "1"), None)
    audios = [s for s in rows if str(s.get("streamType")) == "2"]
    audio = next((s for s in audios if s.get("selected") in (True, 1, "1")), None)
    audio = audio or next((s for s in audios if s.get("default") in (True, 1, "1")), None)
    audio = audio or (audios[0] if audios else None)
    if video is None and audio is None:
        return None
    found: dict[str, Any] = {"media_id": str(media.get("id")) if media.get("id") is not None else None}
    found["subtitles"] = [
        subtitle_track(
            s.get("languageCode") or s.get("language"),
            s.get("codec"),
            s.get("forced"),
            title=s.get("title"),
            external=bool(s.get("key")),  # a sidecar file is served under its own key
        )
        for s in rows
        if str(s.get("streamType")) == "3"
    ]
    if video is not None:
        title = str(video.get("displayTitle") or video.get("extendedDisplayTitle") or "").lower()
        if video.get("DOVIPresent") in (True, 1, "1"):
            found["range"] = "dolby_vision"
        elif "hdr10+" in title:
            found["range"] = "hdr10_plus"
        else:
            found["range"] = transfer_range(video.get("colorTrc")) or ("hdr10" if "hdr" in title else None)
        for key in ("width", "height"):
            if (value := _positive(video.get(key))) is not None:
                found[key] = value
        found["codec"] = codec_name(video.get("codec"))
        found["profile"] = profile_name(video.get("profile"))
    if audio is not None:
        if (channels := _positive(audio.get("channels"))) is not None:
            found["channels"] = channels
        if says_atmos(
            audio.get("extendedDisplayTitle"), audio.get("displayTitle"), audio.get("title"), audio.get("profile")
        ):
            found["atmos"] = True
    return {k: v for k, v in found.items() if v is not None}


def jellyfin_av(source: dict[str, Any]) -> dict[str, Any]:
    """What a Jellyfin ``MediaSource`` says of its picture and sound; its default audio track is the one that plays."""
    streams = [s for s in source.get("MediaStreams") or [] if isinstance(s, dict)]
    video = next((s for s in streams if s.get("Type") == "Video"), None)
    audios = [s for s in streams if s.get("Type") == "Audio"]
    index = source.get("DefaultAudioStreamIndex")
    audio = next((s for s in audios if index is not None and s.get("Index") == index), None)
    audio = audio or next((s for s in audios if s.get("IsDefault")), None) or (audios[0] if audios else None)
    av: dict[str, Any] = {}
    if video is not None:
        for key, name in (("width", "Width"), ("height", "Height")):
            if (value := _positive(video.get(name))) is not None:
                av[key] = value
        if dr := jellyfin_range(video.get("VideoRangeType"), video.get("VideoRange")):
            av["range"] = dr
        if codec := codec_name(video.get("Codec")):
            av["codec"] = codec
        if profile := profile_name(video.get("Profile")):
            av["profile"] = profile
    if streams:
        av["subtitles"] = [
            subtitle_track(
                s.get("Language"), s.get("Codec"), s.get("IsForced"), title=s.get("Title"), external=s.get("IsExternal")
            )
            for s in streams
            if s.get("Type") == "Subtitle"
        ]
    if audio is not None:
        if (channels := _positive(audio.get("Channels"))) is not None:
            av["channels"] = channels
        if says_atmos(audio.get("Profile"), audio.get("DisplayTitle"), audio.get("Title")):
            av["atmos"] = True
    return av


def _probe_facts(probe: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(probe, dict):
        return {}
    raw_video = probe.get("video")
    video = raw_video if isinstance(raw_video, dict) else {}
    raw_audio = probe.get("audio")
    tracks = [t for t in raw_audio if isinstance(t, dict)] if isinstance(raw_audio, list) else []
    track = next((t for t in tracks if t.get("default")), tracks[0] if tracks else None)
    facts: dict[str, Any] = {}
    if video:
        facts["width"], facts["height"] = _positive(video.get("width")), _positive(video.get("height"))
        facts["range"] = "dolby_vision" if video.get("dolby_vision") else transfer_range(video.get("transfer"))
        facts["codec"], facts["profile"] = codec_name(video.get("codec")), profile_name(video.get("profile"))
    raw_subs = probe.get("subtitles")
    if isinstance(raw_subs, list):  # a probe from before subtitles were kept says nothing of them
        facts["subtitles"] = [
            subtitle_track(t.get("language"), t.get("codec"), t.get("forced"), title=t.get("title"))
            for t in raw_subs
            if isinstance(t, dict)
        ]
    if track is not None:
        facts["channels"] = _positive(track.get("channels"))
        if says_atmos(track.get("profile"), track.get("title")):
            facts["atmos"] = True
    return {k: v for k, v in facts.items() if v is not None}


def quality_of(extra: dict[str, Any] | None, mark: str | None = None) -> dict[str, Any] | None:
    """The normalised quality of one library copy; ``None`` when nothing is known.

    The probe is the file itself and leads; the library server fills what it leaves open. Stream
    details from a Plex detail request count only while they describe the same file as the listing.
    Of two dynamic ranges the more specific is kept: a probe sees HDR10 where the server knows the
    file also carries Dolby Vision or HDR10+ metadata.
    """
    extra = extra or {}
    raw_av = extra.get("av")
    av = raw_av if isinstance(raw_av, dict) else {}
    raw_streams = extra.get("av_streams")
    streams = raw_streams if isinstance(raw_streams, dict) else {}
    if streams and av.get("media_id") and streams.get("media_id") != av.get("media_id"):
        streams = {}
    probe = _probe_facts(extra.get("probe"))
    merged: dict[str, Any] = {}
    for layer in (av, streams, probe):  # later layers win
        merged.update({k: v for k, v in layer.items() if k != "range"})
    ranges: list[str] = [r for layer in (av, streams, probe) if (r := layer.get("range")) in RANGE_RANK]
    resolution = resolution_class(merged.get("width"), merged.get("height")) or resolution_label(av.get("resolution"))
    resolution = resolution or resolution_label(mark)
    out: dict[str, Any] = {
        "resolution": resolution,
        "width": merged.get("width"),
        "height": merged.get("height"),
        "dynamic_range": max(ranges, key=RANGE_RANK.__getitem__) if ranges else None,
        "audio_channels": merged.get("channels"),
        "atmos": True if merged.get("atmos") else None,
        "video_codec": merged.get("codec"),
        # A profile belongs to its codec: one layer's profile is not paired with another layer's codec.
        "video_profile": next(
            (
                layer.get("profile")
                for layer in (probe, streams, av)
                if layer.get("codec") == merged.get("codec") and layer.get("profile")
            ),
            None,
        ),
        "subtitles": merged.get("subtitles"),
    }
    out = {k: v for k, v in out.items() if v is not None}
    return out or None


def _rank(quality: dict[str, Any]) -> tuple[int, int, int, int]:
    resolution = quality.get("resolution")
    return (
        RESOLUTIONS.index(resolution) if resolution in RESOLUTIONS else -1,
        RANGE_RANK.get(quality.get("dynamic_range") or "", 0),
        1 if quality.get("atmos") else 0,
        quality.get("audio_channels") or 0,
    )


def best_quality(qualities: Iterable[dict[str, Any] | None]) -> dict[str, Any] | None:
    """The best of several copies: resolution first, then dynamic range, then sound."""
    known = [q for q in qualities if q]
    return max(known, key=_rank) if known else None
