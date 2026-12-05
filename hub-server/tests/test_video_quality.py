"""The picture and sound badges of a title page (4K, Dolby Vision, Atmos): classification, the library
servers' descriptions, and the best copy on the page. Every title and file here is invented."""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest

from app.adapters.jellyfin.provider import JellyfinSource
from app.adapters.plex.provider import PlexSource
from app.domain.entities import SourceRef, SourceType
from app.domain.ports import AdapterContext
from app.infra.cache import MemoryCache
from app.infra.models import Source, Title
from app.services.ids import normalise_title
from app.services.video_quality import (
    best_quality,
    jellyfin_av,
    plex_av,
    plex_av_streams,
    quality_of,
    resolution_class,
    resolution_label,
)
from tests.conftest import Api, http_factory

CTX = AdapterContext(http_factory=http_factory, cache=MemoryCache(), data_dir=Path("/nonexistent"))


@pytest.mark.parametrize(
    ("width", "height", "expected"),
    [
        (3840, 2160, "4k"),
        (3840, 1600, "4k"),  # a scope film is still 4K
        (4096, 1716, "4k"),
        (3996, 2160, "4k"),
        (1920, 1080, "1080p"),
        (1920, 800, "1080p"),  # scope 1080p: the height alone would say 720p
        (1440, 1080, "1080p"),  # anamorphic: the width alone would say 720p
        (1904, 1072, "1080p"),  # trimmed of a few black lines
        (2560, 1440, "1080p"),
        (1280, 720, "720p"),
        (1280, 534, "720p"),
        (960, 720, "720p"),
        (1024, 576, "sd"),
        (720, 480, "sd"),
        (640, 360, "sd"),
        (None, 2160, "4k"),
        (1920, None, "1080p"),
        (None, None, None),
        (0, 0, None),
        ("x", -5, None),
    ],
)
def test_resolution_class_reads_whichever_side_says_more(width: Any, height: Any, expected: str | None) -> None:
    assert resolution_class(width, height) == expected


@pytest.mark.parametrize(
    ("label", "expected"),
    [
        ("4k", "4k"),
        ("2160", "4k"),
        ("UHD", "4k"),
        ("1080", "1080p"),
        ("1080p", "1080p"),
        ("720", "720p"),
        ("480", "sd"),
        ("576", "sd"),
        ("sd", "sd"),
        ("", None),
        (None, None),
        ("weird", None),
    ],
)
def test_resolution_labels(label: Any, expected: str | None) -> None:
    assert resolution_label(label) == expected


# ------------------------------------------------------------------ Plex
PLEX_MEDIA = {
    "id": 9001,
    "width": 3840,
    "height": 1600,
    "videoResolution": "4k",
    "audioChannels": 8,
    "Part": [{"key": "/library/parts/1/file.mkv", "container": "mkv"}],
}
PLEX_STREAMS = [
    {"streamType": 1, "codec": "hevc", "width": 3840, "height": 1600, "DOVIPresent": True, "colorTrc": "smpte2084"},
    {"streamType": 2, "codec": "ac3", "channels": 6, "displayTitle": "English (AC3 5.1)", "default": False},
    {
        "streamType": 2,
        "codec": "truehd",
        "channels": 8,
        "displayTitle": "English (TRUEHD 7.1)",
        "extendedDisplayTitle": "English (Dolby TrueHD Atmos 7.1)",
        "selected": True,
    },
]


def test_plex_listing_and_streams() -> None:
    assert plex_av(PLEX_MEDIA) == {
        "width": 3840,
        "height": 1600,
        "resolution": "4k",
        "channels": 8,
        "media_id": "9001",
    }
    assert plex_av_streams(PLEX_MEDIA, PLEX_STREAMS) == {
        "media_id": "9001",
        "subtitles": [],
        "range": "dolby_vision",
        "width": 3840,
        "height": 1600,
        "codec": "hevc",
        "channels": 8,
        "atmos": True,
    }
    hdr = [{"streamType": 1, "colorTrc": "smpte2084"}, {"streamType": 2, "channels": 2}]
    assert plex_av_streams(PLEX_MEDIA, hdr) == {
        "media_id": "9001",
        "subtitles": [],
        "range": "hdr10",
        "channels": 2,
    }
    assert plex_av_streams(PLEX_MEDIA, [{"streamType": 1, "displayTitle": "4K HDR10+ (HEVC Main 10)"}]) == {
        "media_id": "9001",
        "subtitles": [],
        "range": "hdr10_plus",
    }
    assert plex_av_streams(PLEX_MEDIA, [{"streamType": 3}]) is None


def test_plex_map_meta_keeps_the_av_of_the_file_that_plays() -> None:
    provider = PlexSource(SourceRef("p1", SourceType.PLEX, "Home"), {"server_url": "http://plex.test"}, CTX)
    detail = {
        "type": "movie",
        "ratingKey": "77",
        "title": "Glass Orchard",
        "Media": [{**PLEX_MEDIA, "Part": [{**PLEX_MEDIA["Part"][0], "Stream": PLEX_STREAMS}]}],  # type: ignore[index]
    }
    item = provider.map_meta(detail)
    assert item is not None
    assert item.extra["av"]["resolution"] == "4k"
    assert item.extra["av_streams"]["range"] == "dolby_vision"
    listing = provider.map_meta({**detail, "Media": [PLEX_MEDIA]})
    assert listing is not None and listing.extra["av_streams"] is None
    assert quality_of(item.extra) == {
        "resolution": "4k",
        "width": 3840,
        "height": 1600,
        "dynamic_range": "dolby_vision",
        "audio_channels": 8,
        "atmos": True,
        "video_codec": "hevc",
        "subtitles": [],
    }


# ------------------------------------------------------------------ Jellyfin
def test_jellyfin_media_source() -> None:
    source = {
        "Container": "mkv",
        "DefaultAudioStreamIndex": 2,
        "MediaStreams": [
            {"Type": "Video", "Width": 1920, "Height": 804, "VideoRangeType": "HDR10Plus"},
            {"Type": "Audio", "Index": 1, "Channels": 2, "IsDefault": True},
            {"Type": "Audio", "Index": 2, "Channels": 6, "Profile": "Dolby Digital Plus + Dolby Atmos"},
            {"Type": "Subtitle", "Index": 3},
        ],
    }
    assert jellyfin_av(source) == {
        "width": 1920,
        "height": 804,
        "range": "hdr10_plus",
        "subtitles": [{"language": "und", "forced": False}],
        "channels": 6,
        "atmos": True,
    }
    older = {"MediaStreams": [{"Type": "Video", "Width": 1280, "Height": 720, "VideoRange": "SDR"}]}
    assert jellyfin_av(older) == {"width": 1280, "height": 720, "range": "sdr", "subtitles": []}
    assert jellyfin_av({"MediaStreams": [{"Type": "Video", "VideoRangeType": "DOVIWithHDR10"}]}) == {
        "range": "dolby_vision",
        "subtitles": [],
    }
    provider = JellyfinSource(SourceRef("j1", SourceType.JELLYFIN, "JF"), {"server_url": "http://jf.test"}, CTX)
    item = provider.map_item({"Id": "abc", "Type": "Movie", "Name": "Quiet Field", "MediaSources": [source]})
    assert item is not None and item.extra["av"]["range"] == "hdr10_plus"


# ------------------------------------------------------------------ merging
def test_the_probe_leads_and_the_more_specific_range_is_kept() -> None:
    probe = {
        "video": {"codec": "hevc", "width": 3840, "height": 2160, "transfer": "smpte2084"},
        "audio": [{"channels": 6, "default": True, "profile": "Dolby Digital Plus + Dolby Atmos"}],
        "probed_at": "2026-11-01T00:00:00+00:00",
    }
    extra = {"av": {"width": 1920, "height": 1080, "range": "dolby_vision", "channels": 2}, "probe": probe}
    assert quality_of(extra) == {
        "resolution": "4k",
        "width": 3840,
        "height": 2160,
        "dynamic_range": "dolby_vision",
        "audio_channels": 6,
        "atmos": True,
        "video_codec": "hevc",
    }
    assert quality_of({"probe": {"video": {"width": 720, "height": 576, "dolby_vision": True}}}) == {
        "resolution": "sd",
        "width": 720,
        "height": 576,
        "dynamic_range": "dolby_vision",
    }


def test_stream_details_of_a_replaced_file_do_not_count() -> None:
    extra = {
        "av": {"width": 1920, "height": 1080, "media_id": "2"},
        "av_streams": {"media_id": "1", "range": "dolby_vision", "atmos": True},
    }
    assert quality_of(extra) == {"resolution": "1080p", "width": 1920, "height": 1080}


def test_a_provider_mark_alone_and_nothing_at_all() -> None:
    assert quality_of({}, "4K") == {"resolution": "4k"}
    assert quality_of({"av": {"resolution": "720p"}}) == {"resolution": "720p"}
    assert quality_of(None) is None
    assert quality_of({"av": "nonsense", "probe": ["x"]}) is None


def test_best_quality_ranks_resolution_then_range_then_sound() -> None:
    hd = {"resolution": "1080p", "dynamic_range": "dolby_vision", "atmos": True}
    uhd = {"resolution": "4k"}
    uhd_hdr = {"resolution": "4k", "dynamic_range": "hdr10"}
    uhd_hdr_71 = {"resolution": "4k", "dynamic_range": "hdr10", "audio_channels": 8}
    assert best_quality([hd, uhd]) == uhd
    assert best_quality([uhd, uhd_hdr_71, uhd_hdr]) == uhd_hdr_71
    assert best_quality([None, None]) is None


# ------------------------------------------------------------------ the title page
def _title(ext: str, name: str, **kw: Any) -> Title:
    source = kw.pop("source_id", "box")
    return Title(source_id=source, ext_id=ext, kind="vod", title=name, norm_title=normalise_title(name), **kw)


async def test_the_title_page_shows_the_best_copy_that_plays_here(api: Api) -> None:
    async with api.c.db.session() as s:
        s.add(Source(id="box", name="Box", type="xtream", config_enc="unused"))
        s.add(Source(id="box2", name="Box Two", type="xtream", config_enc="unused"))
        await s.flush()
        s.add_all(
            [
                _title("hd", "Cedar Lane", tmdb_id=4401, extra={"av": {"width": 1920, "height": 1080, "channels": 6}}),
                _title("uhd", "Cedar Lane", tmdb_id=4401, source_id="box2", quality="4K"),
                _title("plain", "Birch Hollow"),
            ]
        )
        await s.commit()
    detail = (await api.get("/titles/tmdb:movie:4401")).json()
    assert detail["media_quality"] == {"resolution": "4k"}
    one = (await api.get("/titles/lib:box:hd")).json()
    # Merged into the TMDB view, so every copy counts: still the 4K one.
    assert one["media_quality"] == {"resolution": "4k"}
    plain = (await api.get("/titles/lib:box:plain")).json()
    assert plain["media_quality"] is None
    options = (await api.get("/playback/options", params={"id": "tmdb:movie:4401"})).json()["options"]
    assert {o["variant_id"]: o["media_quality"] for o in options} == {
        "lib:box:hd": {"resolution": "1080p", "width": 1920, "height": 1080, "audio_channels": 6},
        "lib:box2:uhd": {"resolution": "4k"},
    }


async def test_a_sync_keeps_the_stream_details_a_detail_request_found(api: Api) -> None:
    from app.services.sources import item_row, upsert_titles

    async with api.c.db.session() as s:
        s.add(Source(id="plex", name="Plex", type="plex", config_enc="unused"))
        await s.commit()
    provider = PlexSource(SourceRef("plex", SourceType.PLEX, "Plex"), {"server_url": "http://plex.test"}, CTX)
    listing = {"type": "movie", "ratingKey": "5", "title": "Glass Orchard", "Media": [PLEX_MEDIA]}
    detail = {**listing, "Media": [{**PLEX_MEDIA, "Part": [{**PLEX_MEDIA["Part"][0], "Stream": PLEX_STREAMS}]}]}  # type: ignore[index]
    for meta in (detail, listing):  # the title page's detail request, then the next sync
        item = provider.map_meta(meta)
        assert item is not None
        await upsert_titles(api.c.db, [item_row("plex", item, 1)])
    row = await api.c.catalog.title_row("plex", "5")
    assert row is not None and row.extra["av_streams"]["range"] == "dolby_vision"
    assert (quality_of(row.extra) or {}).get("dynamic_range") == "dolby_vision"


async def test_a_film_opened_by_its_tmdb_id_asks_once_for_stream_details(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    async with api.c.db.session() as s:
        s.add(Source(id="box", name="Box", type="xtream", config_enc="unused"))
        await s.flush()
        s.add(_title("lib", "Glass Orchard", tmdb_id=4501, extra={"av": plex_av(PLEX_MEDIA)}))
        s.add(_title("known", "Quiet Field", tmdb_id=4502, extra={"av": {"width": 1920, "height": 1080}}))
        await s.commit()
    asked: list[str] = []

    async def refresh(row: Title) -> Title:
        asked.append(row.ext_id)
        row.extra = {**row.extra, "av_streams": plex_av_streams(PLEX_MEDIA, PLEX_STREAMS)}
        return row

    monkeypatch.setattr(api.c.catalog, "refresh_detail", refresh)
    detail = (await api.get("/titles/tmdb:movie:4501")).json()
    assert detail["media_quality"]["dynamic_range"] == "dolby_vision" and detail["media_quality"]["atmos"] is True
    # A listing that names no media has nothing more to learn.
    await api.get("/titles/tmdb:movie:4502")
    assert asked == ["lib"]
