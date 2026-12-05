"""What the rebuilt title and person pages read: cast ids and crew, studios, a person page, trailers & extras,
reviews, and the video codec and subtitle tracks of the best copy.

Every TMDB answer here is invented and mocked; no network is used.
"""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, patch

import pytest

from app.adapters.tmdb.client import TmdbClient, excerpt, to_meta
from app.domain.entities import MetaTitle
from app.services.media_probe import parse_probe
from app.services.video_quality import jellyfin_av, plex_av, plex_av_streams, quality_of
from tests.conftest import Api
from tests.people import member
from tests.test_title_page import seeded  # noqa: F401  (fixture)
from tests.test_web_vod import FFPROBE_MKV

DETAILS: dict[str, Any] = {
    "id": 601,
    "title": "Paper Lanterns",
    "release_date": "2024-05-01",
    "credits": {
        "cast": [
            {"id": 42, "name": "Ada Fixture", "character": "Mira", "profile_path": "/ada.jpg"},
            {"name": "Nameless Extra", "character": "Crowd"},  # no person id: the entry keeps its old shape
        ],
        "crew": [
            {"id": 7, "name": "Sam Writer", "job": "Screenplay", "department": "Writing", "profile_path": None},
            {"id": 5, "name": "Dee Rector", "job": "Director", "department": "Directing", "profile_path": "/dee.jpg"},
            {"id": 7, "name": "Sam Writer", "job": "Screenplay", "department": "Writing"},  # TMDB repeats people
            {"id": 9, "name": "Pat Producer", "job": "Producer", "department": "Production"},
            {"id": 8, "name": "Nov Elist", "job": "Novel", "department": "Writing"},
        ],
    },
    "production_companies": [
        {"id": 420, "name": "Lantern Works", "logo_path": "/lw.png"},
        {"id": 421, "name": "Small Harbor", "logo_path": None},
        {"name": "No id"},
    ],
}


def client() -> TmdbClient:
    return object.__new__(TmdbClient)


# ------------------------------------------------------------------ cast ids, crew and studios
def test_cast_carries_person_ids_and_crew_names_directors_then_writers() -> None:
    meta = to_meta(DETAILS, "movie")
    assert meta is not None
    assert meta.cast == [
        {
            "name": "Ada Fixture",
            "character": "Mira",
            "photo": "https://image.tmdb.org/t/p/w185/ada.jpg",
            "id": "tmdb:person:42",
        },
        {"name": "Nameless Extra", "character": "Crowd", "photo": None},
    ]
    assert [(c["id"], c["job"], c["department"]) for c in meta.crew] == [
        ("tmdb:person:5", "Director", "Directing"),
        ("tmdb:person:7", "Screenplay", "Writing"),
        ("tmdb:person:8", "Novel", "Writing"),
    ]
    assert meta.crew[0]["photo"] == "https://image.tmdb.org/t/p/w185/dee.jpg"
    assert meta.studios == [
        {
            "id": "tmdb:company:420",
            "tmdb_id": 420,
            "name": "Lantern Works",
            "logo": "https://image.tmdb.org/t/p/w185/lw.png",
        },
        {"id": "tmdb:company:421", "tmdb_id": 421, "name": "Small Harbor", "logo": None},
    ]


def test_a_series_names_its_creators_before_its_writers() -> None:
    show = {
        "id": 501,
        "name": "Harbor Watch",
        "created_by": [{"id": 3, "name": "Cree Ator", "profile_path": "/c.jpg"}],
        "credits": {"crew": [{"id": 4, "name": "Tele Player", "job": "Teleplay"}]},
    }
    meta = to_meta(show, "tv")
    assert meta is not None
    assert [(c["name"], c["job"]) for c in meta.crew] == [("Cree Ator", "Creator"), ("Tele Player", "Teleplay")]


def test_a_cached_title_from_before_crew_still_loads() -> None:
    from app.adapters.tmdb.client import _meta_from_json

    old = {"tmdb_id": 1, "media_type": "movie", "title": "Old", "cast": [{"name": "A", "character": "B"}]}
    meta = _meta_from_json(old)
    assert meta.crew == [] and meta.studios == []


async def test_details_ask_for_logos_in_english_and_without_language() -> None:
    c = client()
    c._evidence_writer = None
    with patch.object(c, "_get", AsyncMock(return_value=DETAILS)) as get:
        await c.details("movie", 601)
    params = get.await_args.kwargs
    assert "images" in params["append_to_response"].split(",")
    assert "credits" in params["append_to_response"].split(",")
    assert params["include_image_language"] == "en,null"


async def test_discover_by_company_asks_tmdb_for_that_studio() -> None:
    c = client()
    with patch.object(c, "_get", AsyncMock(return_value={"results": [], "total_results": 0})) as get:
        await c.discover("movie", company=420)
        await c.discover("movie")
    assert get.await_args_list[0].kwargs["with_companies"] == 420
    assert "with_companies" not in get.await_args_list[1].kwargs


# ------------------------------------------------------------------ the person page (adapter)
PERSON: dict[str, Any] = {
    "id": 42,
    "name": "Ada Fixture",
    "profile_path": "/ada.jpg",
    "known_for_department": "Acting",
    "birthday": "1980-02-03",
    "deathday": None,
    "place_of_birth": "Harbor Town",
    "biography": "An invented performer.",
    "imdb_id": "nm0000042",
    "combined_credits": {
        "cast": [
            {
                "id": 601,
                "media_type": "movie",
                "title": "Paper Lanterns",
                "character": "Mira",
                "release_date": "2024-05-01",
                "vote_count": 900,
                "popularity": 10.0,
            },
            {
                "id": 501,
                "media_type": "tv",
                "name": "Harbor Watch",
                "character": "Dock Hand",
                "first_air_date": "2020-01-01",
                "episode_count": 4,
                "vote_count": 50,
            },
            {"id": 999, "media_type": "movie", "title": "Unreleased Fixture", "character": "Lead"},
            {"id": 805, "media_type": "movie", "title": "Adult Fixture", "adult": True},
        ],
        "crew": [
            {
                "id": 601,
                "media_type": "movie",
                "title": "Paper Lanterns",
                "job": "Producer",
                "department": "Production",
                "release_date": "2024-05-01",
            },
            {
                "id": 777,
                "media_type": "movie",
                "title": "Ada Directs",
                "job": "Director",
                "department": "Directing",
                "release_date": "2022-09-09",
                "vote_count": 2000,
            },
        ],
    },
}


async def test_person_merges_acting_and_crew_credits_one_per_title() -> None:
    c = client()
    with patch.object(c, "_get", AsyncMock(return_value=PERSON)) as get:
        data = await c.person(42)
    # The same cached request as the filmography.
    assert get.await_args.args[0] == "/person/42"
    assert get.await_args.kwargs == {"append_to_response": "combined_credits"}
    assert data is not None
    assert data["id"] == "tmdb:person:42" and data["birthday"] == "1980-02-03" and data["deathday"] is None
    assert data["photo"] == "https://image.tmdb.org/t/p/h632/ada.jpg"
    by_id = {c["id"]: c for c in data["credits"]}
    assert "tmdb:movie:805" not in by_id  # adult
    lanterns = by_id["tmdb:movie:601"]
    assert (lanterns["roles"], lanterns["jobs"], lanterns["departments"]) == (
        ["Mira"],
        ["Producer"],
        ["Acting", "Production"],
    )
    assert by_id["tmdb:movie:777"]["departments"] == ["Directing"]
    assert by_id["tmdb:tv:501"]["episode_count"] == 4
    # Newest first, undated last.
    assert [c["id"] for c in data["credits"]] == [
        "tmdb:movie:601",
        "tmdb:movie:777",
        "tmdb:tv:501",
        "tmdb:movie:999",
    ]
    # Known for: the most voted titles of the main department (acting), not the directing credit.
    assert data["known_for"][:2] == ["tmdb:movie:601", "tmdb:tv:501"]
    assert "tmdb:movie:777" not in data["known_for"]


async def test_an_adult_or_unknown_person_is_none() -> None:
    c = client()
    with patch.object(c, "_get", AsyncMock(return_value={**PERSON, "adult": True})):
        assert await c.person(42) is None
    with patch.object(c, "_get", AsyncMock(return_value={})):
        assert await c.person(42) is None


# ------------------------------------------------------------------ trailers, extras and reviews (adapter)
VIDEOS = {
    "results": [
        {"id": "v1", "key": "feat1", "name": "Making of", "site": "YouTube", "type": "Featurette", "official": True},
        {
            "id": "v2",
            "key": "tr-old",
            "name": "Trailer 1",
            "site": "YouTube",
            "type": "Trailer",
            "official": True,
            "published_at": "2024-01-01T00:00:00.000Z",
        },
        {
            "id": "v3",
            "key": "tr-new",
            "name": "Final Trailer",
            "site": "YouTube",
            "type": "Trailer",
            "official": True,
            "published_at": "2024-04-01T00:00:00.000Z",
        },
        {"id": "v4", "key": "fan", "name": "Fan cut", "site": "YouTube", "type": "Trailer", "official": False},
        {"id": "v5", "key": "123", "name": "Behind", "site": "Vimeo", "type": "Behind the Scenes"},
        {"id": "v6", "key": "x", "name": "Elsewhere", "site": "Dailymotion", "type": "Clip"},
    ]
}


async def test_videos_put_trailers_first_official_and_newest_before_the_rest() -> None:
    c = client()
    with patch.object(c, "_get", AsyncMock(return_value=VIDEOS)) as get:
        videos = await c.videos("movie", 601)
    # The same cached request as the trailer button.
    assert get.await_args.args[0] == "/movie/601/videos" and get.await_args.kwargs == {}
    assert [v["key"] for v in videos] == ["tr-new", "tr-old", "fan", "feat1", "123"]
    assert videos[0]["thumbnail"] == "https://i.ytimg.com/vi/tr-new/hqdefault.jpg"
    assert videos[0]["url"] == "https://www.youtube.com/watch?v=tr-new"
    assert videos[0]["published_at"] == "2024-04-01T00:00:00.000Z"
    assert videos[-1]["thumbnail"] is None and videos[-1]["url"] == "https://vimeo.com/123"


async def test_reviews_read_author_avatar_rating_and_an_excerpt() -> None:
    long = "A careful film. " * 60
    data = {
        "results": [
            {
                "id": "r1",
                "author": "harborfan",
                "author_details": {
                    "name": "",
                    "username": "harborfan",
                    "avatar_path": "/https://www.gravatar.com/avatar/abc.jpg",
                    "rating": 8,
                },
                "content": long,
                "created_at": "2024-06-01T10:00:00.000Z",
                "url": "https://www.themoviedb.org/review/r1",
            },
            {
                "id": "r2",
                "author": "Kai",
                "author_details": {"name": "Kai", "avatar_path": "/kai.jpg", "rating": None},
                "content": "Short and sweet.",
                "created_at": "2024-07-01T10:00:00.000Z",
            },
            {"id": "r3", "author": "Empty", "content": "   "},
        ]
    }
    c = client()
    with patch.object(c, "_get", AsyncMock(return_value=data)):
        reviews = await c.reviews("movie", 601)
    assert [r["id"] for r in reviews] == ["r2", "r1"]
    kai, fan = reviews
    assert kai["avatar"] == "https://image.tmdb.org/t/p/w185/kai.jpg" and kai["rating"] is None
    assert kai["excerpt"] == kai["content"] == "Short and sweet."
    assert fan["author"] == "harborfan" and fan["rating"] == 8.0
    assert fan["avatar"] == "https://www.gravatar.com/avatar/abc.jpg"
    assert fan["excerpt"].endswith("…") and len(fan["excerpt"]) <= 401
    assert fan["content"] == long.strip()


def test_excerpt_cuts_at_a_word() -> None:
    assert excerpt("one two three", 9) == "one two…"
    assert excerpt("short") == "short"


# ------------------------------------------------------------------ over HTTP
def fake_meta(api: Api, **methods: Any) -> SimpleNamespace:
    fake = SimpleNamespace(enabled=True, **methods)
    api.c.catalog.meta = fake  # type: ignore[assignment]
    return fake


async def test_title_detail_sends_cast_ids_crew_and_studios(seeded: Api) -> None:  # noqa: F811
    meta = to_meta(DETAILS, "movie")
    fake_meta(seeded, details=AsyncMock(return_value=meta))
    d = (await seeded.get("/titles/tmdb:movie:601")).json()
    assert d["cast"][0]["id"] == "tmdb:person:42" and d["cast"][1] == {
        "name": "Nameless Extra",
        "character": "Crowd",
        "photo": None,
        "id": None,
    }
    assert [c["name"] for c in d["crew"]] == ["Dee Rector", "Sam Writer", "Nov Elist"]
    assert d["studios"][0]["tmdb_id"] == 420
    # A restricted profile keeps the cast and studios: a person or a studio is not something to watch.
    kid = await member(seeded, "kid", "Robin")
    r = await kid.get("/titles/tmdb:movie:601")
    assert r.status_code == 200, r.text
    assert r.json()["cast"][0]["id"] == "tmdb:person:42" and r.json()["studios"]


def person_payload() -> dict[str, Any]:
    base = {
        "kind": "movie",
        "roles": [],
        "jobs": [],
        "departments": ["Acting"],
        "year": None,
        "release_date": None,
        "poster": None,
        "backdrop": None,
        "rating": None,
        "episode_count": None,
        "popularity": 1.0,
        "vote_count": 1,
    }
    return {
        "id": "tmdb:person:42",
        "tmdb_id": 42,
        "name": "Ada Fixture",
        "photo": None,
        "known_for_department": "Acting",
        "birthday": "1980-02-03",
        "deathday": None,
        "place_of_birth": "Harbor Town",
        "biography": "An invented performer.",
        "imdb_id": None,
        "known_for": ["tmdb:movie:802", "tmdb:movie:601"],
        "credits": [
            {**base, "id": "tmdb:movie:601", "tmdb_id": 601, "title": "Paper Lanterns", "roles": ["Mira"]},
            {**base, "id": "tmdb:movie:802", "tmdb_id": 802, "title": "Night Shift Blues", "jobs": ["Director"]},
            {**base, "id": "tmdb:tv:501", "tmdb_id": 501, "kind": "tv", "title": "Harbor Watch"},
        ],
    }


async def test_person_page_marks_what_the_household_has(seeded: Api) -> None:  # noqa: F811
    asked = AsyncMock(return_value=person_payload())
    fake_meta(seeded, person=asked)
    r = await seeded.get("/people/tmdb:person:42")
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "private, no-store"
    body = r.json()
    asked.assert_awaited_with(42)
    assert body["id"] == "tmdb:person:42" and body["birthday"] == "1980-02-03"
    assert body["place_of_birth"] == "Harbor Town" and body["biography"] == "An invented performer."
    have = {c["id"]: (c["in_library"], [s["source_id"] for s in c["sources"]]) for c in body["credits"]}
    assert have == {
        "tmdb:movie:601": (True, ["catalog"]),
        "tmdb:movie:802": (False, []),
        "tmdb:tv:501": (True, ["catalog"]),
    }
    assert [c["id"] for c in body["known_for"]] == ["tmdb:movie:802", "tmdb:movie:601"]
    assert "popularity" not in body["credits"][0] and "tmdb_id" not in body["credits"][0]
    # The bare TMDB number works too.
    assert (await seeded.get("/people/42")).status_code == 200


async def test_person_page_follows_the_rating_ceiling(seeded: Api) -> None:  # noqa: F811
    fake_meta(seeded, person=AsyncMock(return_value=person_payload()))
    kid = await member(seeded, "kid", "Robin")
    r = await kid.get("/people/tmdb:person:42")
    assert r.status_code == 200, r.text
    ids = [c["id"] for c in r.json()["credits"]]
    assert "tmdb:movie:601" in ids and "tmdb:movie:802" not in ids  # PG stays, R goes
    assert [c["id"] for c in r.json()["known_for"]] == ["tmdb:movie:601"]


async def test_person_page_errors(seeded: Api) -> None:  # noqa: F811
    fake_meta(seeded, person=AsyncMock(return_value=None))
    assert (await seeded.get("/people/tmdb:person:42")).status_code == 404
    assert (await seeded.get("/people/tmdb:movie:42")).status_code == 404
    assert (await seeded.get("/people/0")).status_code == 404
    fake_meta(seeded, person=AsyncMock(side_effect=RuntimeError("down")))
    assert (await seeded.get("/people/42")).status_code == 502
    seeded.c.catalog.meta = SimpleNamespace(enabled=False)  # type: ignore[assignment]
    assert (await seeded.get("/people/42")).status_code == 502


async def test_title_extras_lists_videos_and_reviews_of_the_series(seeded: Api) -> None:  # noqa: F811
    video = {
        "id": "v",
        "name": "Trailer",
        "type": "Trailer",
        "site": "YouTube",
        "key": "abc",
        "official": True,
        "language": "en",
        "published_at": None,
        "thumbnail": "https://i.ytimg.com/vi/abc/hqdefault.jpg",
        "url": "https://www.youtube.com/watch?v=abc",
    }
    review = {"id": "r", "author": "Kai", "excerpt": "Good.", "content": "Good.", "rating": 7.0}
    videos, reviews = AsyncMock(return_value=[video]), AsyncMock(return_value=[review])
    fake_meta(seeded, videos=videos, reviews=reviews)
    r = await seeded.get("/titles/lib:catalog:hw-s2e1/extras")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["videos"] == [video]
    assert body["reviews"][0]["author"] == "Kai" and body["reviews"][0]["rating"] == 7.0
    # An episode asks about its series.
    videos.assert_awaited_with("tv", 501)
    reviews.assert_awaited_with("tv", 501)


async def test_title_extras_survive_a_failing_provider_and_stay_empty_for_adult_titles(
    seeded: Api,  # noqa: F811
) -> None:
    videos = AsyncMock(side_effect=RuntimeError("down"))
    reviews = AsyncMock(return_value=[])
    fake_meta(seeded, videos=videos, reviews=reviews)
    body = (await seeded.get("/titles/tmdb:movie:601/extras")).json()
    assert body == {"id": "tmdb:movie:601", "videos": [], "reviews": []}
    videos.reset_mock()
    from app.services.title_extras import title_videos_reviews

    assert (await title_videos_reviews(seeded.c.catalog, "lib:catalog:velvet"))["videos"] == []
    videos.assert_not_awaited()


async def test_discover_passes_the_studio(seeded: Api) -> None:  # noqa: F811
    discover = AsyncMock(return_value=([MetaTitle(601, "movie", "Paper Lanterns", 2024)], 1))
    fake_meta(seeded, discover=discover)
    r = await seeded.get("/discover/movies", params={"company": 420})
    assert r.status_code == 200, r.text
    assert discover.await_args.kwargs == {"company": 420}
    assert [t["id"] for t in r.json()["tiles"]] == ["tmdb:movie:601"]


# ------------------------------------------------------------------ video codec, profile and subtitles
PLEX_MEDIA = {"id": 9001, "width": 3840, "height": 1600, "videoCodec": "hevc", "videoProfile": "main 10"}
PLEX_STREAMS = [
    {"streamType": 1, "codec": "hevc", "profile": "main 10", "width": 3840, "height": 1600, "colorTrc": "smpte2084"},
    {"streamType": 2, "codec": "ac3", "channels": 6, "selected": True},
    {"streamType": 3, "codec": "srt", "languageCode": "eng", "title": "English"},
    {"streamType": 3, "codec": "pgs", "languageCode": "fre", "forced": True},
    {"streamType": 3, "codec": "srt", "languageCode": "spa", "key": "/library/streams/77"},
]


def test_plex_says_the_codec_profile_and_subtitles() -> None:
    assert plex_av(PLEX_MEDIA)["codec"] == "hevc" and plex_av(PLEX_MEDIA)["profile"] == "Main 10"
    streams = plex_av_streams(PLEX_MEDIA, PLEX_STREAMS)
    assert streams is not None
    assert streams["subtitles"] == [
        {"language": "eng", "codec": "srt", "forced": False, "title": "English", "external": False},
        {"language": "fra", "codec": "pgs", "forced": True, "external": False},
        {"language": "spa", "codec": "srt", "forced": False, "external": True},
    ]
    q = quality_of({"av": plex_av(PLEX_MEDIA), "av_streams": streams})
    assert q is not None
    assert (q["video_codec"], q["video_profile"], q["dynamic_range"]) == ("hevc", "Main 10", "hdr10")
    assert [s["language"] for s in q["subtitles"]] == ["eng", "fra", "spa"]
    # Only the listing: the codec is known, the subtitles are not.
    listing = quality_of({"av": plex_av(PLEX_MEDIA)})
    assert listing is not None and "subtitles" not in listing and listing["video_codec"] == "hevc"


def test_jellyfin_says_the_codec_profile_and_subtitles() -> None:
    source = {
        "MediaStreams": [
            {"Type": "Video", "Codec": "h264", "Profile": "High", "Width": 1920, "Height": 1080},
            {"Type": "Subtitle", "Codec": "subrip", "Language": "eng", "IsForced": True, "IsExternal": True},
        ]
    }
    av = jellyfin_av(source)
    assert (av["codec"], av["profile"]) == ("h264", "High")
    assert av["subtitles"] == [{"language": "eng", "codec": "subrip", "forced": True, "external": True}]
    assert jellyfin_av({"MediaStreams": [{"Type": "Video", "Codec": "hevc"}]})["subtitles"] == []


def test_the_probe_keeps_the_video_profile_and_subtitles() -> None:
    raw = {
        **FFPROBE_MKV,
        "streams": [
            *FFPROBE_MKV["streams"],
            {"codec_name": "subrip", "codec_type": "subtitle", "tags": {"language": "ger"}, "disposition": {}},
            {"codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle", "tags": {"title": "English Forced"}},
        ],
    }
    parsed = parse_probe(raw)
    assert parsed is not None
    assert parsed["video"]["profile"] == "Main 10"
    assert parsed["subtitles"] == [
        {"language": "eng", "codec": "subrip", "forced": False, "title": None},  # the fixture's own track
        {"language": "deu", "codec": "subrip", "forced": False, "title": None},
        {"language": "und", "codec": "hdmv_pgs_subtitle", "forced": True, "title": "English Forced"},
    ]
    q = quality_of({"probe": parsed})
    assert q is not None
    assert (q["video_codec"], q["video_profile"]) == ("hevc", "Main 10")
    assert [s["forced"] for s in q["subtitles"]] == [False, False, True]


@pytest.mark.parametrize(
    ("extra", "codec", "profile"),
    [
        # The probe's codec leads; a library profile of the same codec fills in for an old probe.
        ({"probe": {"video": {"codec": "hevc"}}, "av": {"codec": "hevc", "profile": "Main 10"}}, "hevc", "Main 10"),
        # A profile never pairs with another layer's codec.
        ({"probe": {"video": {"codec": "h264"}}, "av": {"codec": "hevc", "profile": "Main 10"}}, "h264", None),
    ],
)
def test_a_profile_belongs_to_its_codec(extra: dict[str, Any], codec: str, profile: str | None) -> None:
    q = quality_of(extra) or {}
    assert q.get("video_codec") == codec and q.get("video_profile") == profile


def test_an_old_probe_without_subtitles_leaves_them_to_the_library_server() -> None:
    streams = plex_av_streams(PLEX_MEDIA, PLEX_STREAMS)
    q = quality_of({"probe": {"video": {"codec": "hevc"}}, "av_streams": streams}) or {}
    assert len(q["subtitles"]) == 3


# ------------------------------------------------------------------ fanart.tv clear logos
FANART_MOVIE = {
    "name": "Paper Lanterns",
    "hdmovielogo": [
        {"id": "1", "url": "https://assets.fanart.tv/fanart/movies/601/hdmovielogo/de.png", "lang": "de", "likes": "9"},
        {"id": "2", "url": "http://assets.fanart.tv/fanart/movies/601/hdmovielogo/en.png", "lang": "en", "likes": "1"},
        {"id": "3", "url": "https://evil.example/logo.png", "lang": "en", "likes": "99"},
    ],
    "moviebackground": [{"id": "4", "url": "https://assets.fanart.tv/fanart/movies/601/bg.jpg", "lang": ""}],
}


def fanart_client(key: str | None = "fanart-secret") -> Any:
    from pathlib import Path

    from app.adapters.fanart.client import FanartClient
    from app.domain.ports import AdapterContext
    from app.infra.cache import MemoryCache
    from tests.conftest import http_factory

    ctx = AdapterContext(http_factory=http_factory, cache=MemoryCache(), data_dir=Path("/nonexistent"))
    return FanartClient(ctx, lambda: key)


async def test_fanart_picks_english_assets_sends_the_key_in_a_header_and_caches() -> None:
    import httpx
    import respx

    client = fanart_client()
    with respx.mock(assert_all_called=True) as mock:
        route = mock.get("https://webservice.fanart.tv/v3/movies/601").mock(
            return_value=httpx.Response(200, json=FANART_MOVIE)
        )
        art = await client.artwork("movie", 601)
        again = await client.artwork("movie", 601)
    assert (
        art
        == again
        == {
            "logo": "https://assets.fanart.tv/fanart/movies/601/hdmovielogo/en.png",
            "background": "https://assets.fanart.tv/fanart/movies/601/bg.jpg",
        }
    )
    assert route.call_count == 1  # the second answer came from the cache
    request = route.calls[0].request
    assert request.headers["api-key"] == "fanart-secret" and "fanart-secret" not in str(request.url)


async def test_fanart_series_use_the_tvdb_id_and_unknown_titles_are_cached_empty() -> None:
    import httpx
    import respx

    client = fanart_client()
    with respx.mock() as mock:
        tv = mock.get("https://webservice.fanart.tv/v3/tv/81189").mock(
            return_value=httpx.Response(
                200, json={"clearlogo": [{"url": "https://assets.fanart.tv/fanart/tv/81189/clearlogo/a.png"}]}
            )
        )
        gone = mock.get("https://webservice.fanart.tv/v3/movies/9").mock(return_value=httpx.Response(404))
        assert (await client.artwork("tv", 81189))["logo"] == "https://assets.fanart.tv/fanart/tv/81189/clearlogo/a.png"
        assert await client.artwork("movie", 9) == {"logo": None, "background": None}
        assert await client.artwork("movie", 9) == {"logo": None, "background": None}
    assert tv.call_count == 1 and gone.call_count == 1


async def test_fanart_is_not_asked_without_a_key() -> None:
    import respx

    with respx.mock() as mock:
        assert await fanart_client(None).artwork("movie", 601) == {"logo": None, "background": None}
    assert not mock.calls


async def test_title_page_takes_the_fanart_logo_only_when_tmdb_has_none(seeded: Api) -> None:  # noqa: F811
    artwork = AsyncMock(
        return_value={"logo": "https://assets.fanart.tv/l.png", "background": "https://assets.fanart.tv/b.jpg"}
    )
    seeded.c.catalog.fanart = SimpleNamespace(enabled=True, artwork=artwork)
    bare = MetaTitle(601, "movie", "Paper Lanterns", 2024)
    fake_meta(seeded, details=AsyncMock(return_value=bare))
    d = (await seeded.get("/titles/tmdb:movie:601")).json()
    assert d["logo"] == "https://assets.fanart.tv/l.png" and d["backdrop"] == "https://assets.fanart.tv/b.jpg"
    artwork.assert_awaited_with("movie", 601)
    # TMDB's own logo and backdrop win; fanart.tv is not asked.
    artwork.reset_mock()
    full = MetaTitle(
        601,
        "movie",
        "Paper Lanterns",
        2024,
        backdrop="https://image.tmdb.org/b.jpg",
        logo="https://image.tmdb.org/l.png",
    )
    fake_meta(seeded, details=AsyncMock(return_value=full))
    d = (await seeded.get("/titles/tmdb:movie:601")).json()
    assert d["logo"] == "https://image.tmdb.org/l.png"
    artwork.assert_not_awaited()
    # A series without a TVDB id is not asked about; a failing fanart.tv leaves the page as it was.
    fake_meta(seeded, details=AsyncMock(return_value=MetaTitle(501, "tv", "Harbor Watch")))
    assert (await seeded.get("/titles/tmdb:tv:501")).status_code == 200
    artwork.assert_not_awaited()
    seeded.c.catalog.fanart = SimpleNamespace(enabled=True, artwork=AsyncMock(side_effect=RuntimeError("down")))
    fake_meta(seeded, details=AsyncMock(return_value=bare))
    r = await seeded.get("/titles/tmdb:movie:601")
    assert r.status_code == 200 and r.json()["logo"] is None


def test_tmdb_external_ids_give_the_tvdb_id() -> None:
    meta = to_meta({"id": 501, "name": "Harbor Watch", "external_ids": {"tvdb_id": 81189}}, "tv")
    assert meta is not None and meta.tvdb_id == 81189


async def test_the_admin_sets_the_fanart_key_and_it_is_never_returned(api: Api) -> None:
    assert (await api.get("/settings")).json()["fanart_api_key_set"] is False
    assert not api.c.catalog.fanart.enabled
    assert (await api.put("/settings/fanart_key", json={"api_key": " fan-key "})).status_code == 204
    settings = await api.get("/settings")
    assert settings.json()["fanart_api_key_set"] is True and "fan-key" not in settings.text
    assert api.c.catalog.fanart.enabled
    await api.c.app_settings.load()  # stored encrypted, read back at start
    assert api.c.app_settings.fanart_key() == "fan-key"
    assert (await api.put("/settings/fanart_key", json={"api_key": ""})).status_code == 204
    assert not api.c.catalog.fanart.enabled
    assert (await api.get("/about")).json()["fanart_attribution"] == "Artwork from fanart.tv"
