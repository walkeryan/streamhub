"""TMDB artwork URLs keep the shape the web app sizes them by.

The web app offers a TMDB poster or backdrop at TMDB's other published widths, by swapping the size in
``/t/p/{size}/{file}`` (web-app/src/lib/art.ts). It does so only for a width of that kind's ladder, so the
sizes the hub asks for must stay on it. Every TMDB answer here is invented; no network is used.
"""

from __future__ import annotations

import re

from app.adapters.tmdb.client import IMG, image_url, to_meta

# TMDB's published widths (GET /configuration), as web-app/src/lib/art.ts lists them.
POSTER_WIDTHS = {"w185", "w342", "w500", "w780"}
BACKDROP_WIDTHS = {"w300", "w780", "w1280"}
SHAPE = re.compile(r"^https://image\.tmdb\.org/t/p/(w\d+)/[A-Za-z0-9._-]+$")


def test_image_url_puts_the_width_before_the_file() -> None:
    assert IMG == "https://image.tmdb.org/t/p"
    assert image_url("/abc.jpg", "w342") == "https://image.tmdb.org/t/p/w342/abc.jpg"
    assert image_url("/abc.jpg") == "https://image.tmdb.org/t/p/w500/abc.jpg"


def test_image_url_keeps_a_whole_url_and_nothing_for_no_path() -> None:
    assert image_url("https://www.gravatar.com/avatar/x.jpg", "w185") == "https://www.gravatar.com/avatar/x.jpg"
    assert image_url(None) is None
    assert image_url("") is None


def width(url: str | None) -> str:
    match = SHAPE.match(url or "")
    assert match, url
    return match.group(1)


def test_tile_art_is_asked_for_at_a_width_the_web_can_resize() -> None:
    meta = to_meta(
        {"id": 7, "title": "Paper Lanterns", "poster_path": "/poster-7.jpg", "backdrop_path": "/backdrop-7.jpg"},
        "movie",
    )
    assert meta is not None
    assert width(meta.poster) in POSTER_WIDTHS
    assert width(meta.backdrop) in BACKDROP_WIDTHS
