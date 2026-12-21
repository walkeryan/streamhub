"""A title page's episode list carries each episode's short summary, to tell whether it was seen.

Everything here is invented: a fictional series and its episodes.
"""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

import pytest

from app.domain.entities import MetaTitle
from app.infra.models import Source, Title
from app.services.catalog import BRIEF_OVERVIEW_CHARS, brief_overview
from app.services.ids import normalise_title
from tests.conftest import Api

SHOW = "Lantern Point"
LONG = (
    "Mara finds the lighthouse logbook missing and suspects the new keeper. "
    "Theo follows a trail of wet footprints to the old boathouse, where a stranger is waiting. "
    "Meanwhile the town council votes on whether to sell the point to a developer from the city, "
    "and Iris has to choose between her job and her sister. "
    "A storm rolls in before anyone can leave the island, and the radio goes silent."
)


def title(ext: str, name: str, *, kind: str, **kw: Any) -> Title:
    return Title(source_id="lib", ext_id=ext, kind=kind, title=name, norm_title=normalise_title(name), **kw)


def episode(season: int, number: int, name: str, **kw: Any) -> Title:
    return title(
        f"lp-s{season}e{number}",
        f"{SHOW} - S{season:02d}E{number:02d} - {name}",
        kind="episode",
        parent_ext_id=f"lp-s{season}",
        season_number=season,
        episode_number=number,
        **kw,
    )


@pytest.fixture
async def seeded(api: Api) -> Api:
    async with api.c.db.session() as s:
        s.add(Source(id="lib", name="Library", type="xtream", config_enc="unused", counts={"vod": 1}))
        await s.flush()
        s.add_all(
            [
                title("lp", SHOW, kind="series", tmdb_id=4242),
                title("lp-s1", "Season 1", kind="season", parent_ext_id="lp", season_number=1),
                title("lp-s2", "Season 2", kind="season", parent_ext_id="lp", season_number=2),
                episode(1, 1, "First Light", overview="  The library's own   summary of the pilot. "),
                episode(1, 2, "Undertow"),
                episode(2, 1, "Low Water", overview="Library summary of season two's opener."),
                episode(2, 2, "Signal Fire"),
                episode(2, 3, "Fogbound"),
            ]
        )
        await s.commit()
    return api


def tmdb_season(api: Api, seasons: dict[int, dict[int, str]]) -> AsyncMock:
    """A metadata provider whose season answers give these episode overviews."""

    async def answer(tmdb_id: int, number: int) -> dict[str, Any] | None:
        eps = seasons.get(number)
        if eps is None:
            return None
        return {"episodes": [{"episode_number": n, "overview": text} for n, text in eps.items()]}

    asked = AsyncMock(side_effect=answer)
    details = AsyncMock(return_value=MetaTitle(tmdb_id=4242, media_type="tv", title=SHOW))
    api.c.catalog.meta = SimpleNamespace(enabled=True, season=asked, details=details)  # type: ignore[assignment]
    return asked


# ------------------------------------------------------------------ brief_overview
def test_short_text_is_kept_with_its_spaces_tidied() -> None:
    assert brief_overview("  A short   summary.\n") == "A short summary."
    assert brief_overview(None) is None
    assert brief_overview("   ") is None


def test_long_text_is_cut_after_the_last_whole_sentence() -> None:
    out = brief_overview(LONG)
    assert out is not None and len(out) <= BRIEF_OVERVIEW_CHARS
    assert out == (
        "Mara finds the lighthouse logbook missing and suspects the new keeper. "
        "Theo follows a trail of wet footprints to the old boathouse, where a stranger is waiting…"
    )


def test_one_long_sentence_is_cut_at_a_word() -> None:
    out = brief_overview("word " * 100)
    assert out is not None and len(out) <= BRIEF_OVERVIEW_CHARS
    assert out.endswith("word…")


# ------------------------------------------------------------------ title pages
async def test_a_season_page_lists_library_summaries_and_fills_the_rest_from_tmdb(seeded: Api) -> None:
    asked = tmdb_season(seeded, {2: {1: "TMDB's take on the opener.", 2: LONG, 3: ""}})
    d = (await seeded.get("/titles/lib:lib:lp-s2")).json()
    assert [(e["episode_number"], e["overview"]) for e in d["episodes"]] == [
        (1, "Library summary of season two's opener."),  # the library's own wins
        (2, brief_overview(LONG)),  # TMDB's, kept short
        (3, None),  # neither has one
    ]
    asked.assert_awaited_once_with(4242, 2)


async def test_a_series_page_gives_its_first_seasons_episodes_their_summaries(seeded: Api) -> None:
    tmdb_season(seeded, {1: {1: "Ignored: the library has one.", 2: "Mara goes diving."}})
    d = (await seeded.get("/titles/tmdb:tv:4242")).json()
    assert [(e["episode_number"], e["overview"]) for e in d["episodes"]] == [
        (1, "The library's own summary of the pilot."),
        (2, "Mara goes diving."),
    ]
    assert all(s.get("overview") is None for s in d["seasons"])


async def test_without_metadata_only_library_summaries_are_listed(seeded: Api) -> None:
    seeded.c.catalog.meta = SimpleNamespace(enabled=False)  # type: ignore[assignment]
    d = (await seeded.get("/titles/lib:lib:lp-s1")).json()
    assert [e["overview"] for e in d["episodes"]] == ["The library's own summary of the pilot.", None]


async def test_a_failing_tmdb_leaves_the_list_as_it_is(seeded: Api) -> None:
    seeded.c.catalog.meta = SimpleNamespace(  # type: ignore[assignment]
        enabled=True, season=AsyncMock(side_effect=RuntimeError("down"))
    )
    r = await seeded.get("/titles/lib:lib:lp-s2")
    assert r.status_code == 200, r.text
    assert [e["overview"] for e in r.json()["episodes"]] == ["Library summary of season two's opener.", None, None]
