"""Continue Watching lists what a profile would watch next: one entry per film and per series."""

from __future__ import annotations

import asyncio
import base64
import json
from datetime import timedelta
from typing import Any

import pytest
from sqlalchemy import select, update

from app.infra.models import Progress, Source, Title, utcnow
from app.services import continue_watching
from tests.conftest import Api

MIN = 60_000
SHOW = "lib:catalog:chosen"


def episode(season: int, number: int, name: str | None = None, *, show: str = "chosen") -> Title:
    return Title(
        source_id="catalog",
        ext_id=f"{show}-s{season}e{number}",
        kind="episode",
        title=name or f"Episode {number}",
        norm_title=f"{show} {season} {number}",
        parent_ext_id=f"{show}-s{season}",
        season_number=season,
        episode_number=number,
        duration_ms=50 * MIN,
        poster=f"https://art.example.test/{show}-s{season}e{number}.jpg",
    )


def season(number: int, *, show: str = "chosen") -> Title:
    return Title(
        source_id="catalog",
        ext_id=f"{show}-s{number}",
        kind="season",
        title=f"Season {number}",
        norm_title=f"season {number}",
        parent_ext_id=show,
        season_number=number,
    )


def series(ext: str, title: str) -> Title:
    return Title(
        source_id="catalog",
        ext_id=ext,
        kind="series",
        title=title,
        norm_title=title.lower(),
        language="eng",
        poster=f"https://art.example.test/{ext}.jpg",
        backdrop=f"https://art.example.test/{ext}-wide.jpg",
    )


def film(ext: str, title: str) -> Title:
    return Title(
        source_id="catalog", ext_id=ext, kind="vod", title=title, norm_title=title.lower(), duration_ms=100 * MIN
    )


def ref(season: int, number: int, show: str = "chosen") -> str:
    return f"lib:catalog:{show}-s{season}e{number}"


@pytest.fixture
async def seeded(api: Api) -> Api:
    """The Chosen: three episodes of season 1, four of season 2 (the third named). And two films."""
    rows = [
        series("chosen", "The Chosen"),
        season(1),
        *(episode(1, n) for n in (1, 2, 3)),
        season(2),
        *(episode(2, n, "Matthew 4:24" if n == 3 else "Thunder" if n == 4 else None) for n in (1, 2, 3, 4)),
        film("tide", "Low Tide"),
        film("harbour", "Harbour Lights"),
    ]
    async with api.c.db.session() as s:
        s.add(Source(id="catalog", name="Catalog", type="xtream", config_enc="unused", counts={"vod": 2}))
        await s.flush()
        s.add_all(rows)
        await s.commit()
    await api.patch(f"/profiles/{api.profile_id}", json={"languages": ["eng"]})
    return api


def art(url: str) -> str:
    """The file behind a signed image address."""
    payload = url.rsplit("/", 1)[-1].split(".")[0]
    return str(json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["u"]).rsplit("/", 1)[-1]


async def report(api: Api, id: str, minutes: float, *, of: int = 50, state: str = "playing") -> None:
    body = {"id": id, "position_ms": int(minutes * MIN), "duration_ms": of * MIN, "state": state}
    assert (await api.post("/playback/progress", json=body)).status_code == 204


async def finish(api: Api, id: str, *, of: int = 50) -> None:
    await report(api, id, of, of=of, state="stopped")


async def watching(api: Api) -> list[dict[str, Any]]:
    home = (await api.get("/home")).json()
    return next((row["tiles"] for row in home["rows"] if row["id"] == "continue_watching"), [])


async def listed(api: Api) -> list[str]:
    return [t["id"] for t in await watching(api)]


async def test_a_finished_episode_puts_the_next_one_in_the_row(seeded: Api) -> None:
    api = seeded
    await finish(api, ref(2, 3))
    (tile,) = await watching(api)
    # The card reads as the series; the episode is what it opens and what stands under the name.
    assert (tile["id"], tile["kind"], tile["title"], tile["subtitle"]) == (
        ref(2, 4),
        "episode",
        "The Chosen",
        "S2 · E4 · Thunder",
    )
    assert tile["progress_pct"] is None
    assert (art(tile["poster"]), art(tile["backdrop"])) == ("chosen.jpg", "chosen-s2e4.jpg")


async def test_an_episode_left_partway_is_there_to_carry_on_with(seeded: Api) -> None:
    api = seeded
    await report(api, ref(1, 2), 25)
    (tile,) = await watching(api)
    assert (tile["id"], tile["title"], tile["subtitle"], tile["progress_pct"]) == (
        ref(1, 2),
        "The Chosen",
        "S1 · E2",  # "Episode 2" is no name of its own
        50.0,
    )


async def test_a_series_has_one_entry_for_what_it_was_last_doing(seeded: Api) -> None:
    api = seeded
    await report(api, ref(1, 1), 20)  # left partway, long ago
    await finish(api, ref(2, 1))
    assert await listed(api) == [ref(2, 2)]
    await report(api, ref(2, 2), 10)
    assert await listed(api) == [ref(2, 2)]
    assert (await watching(api))[0]["progress_pct"] == 20.0
    await finish(api, ref(2, 2))
    assert await listed(api) == [ref(2, 3)]


async def test_the_next_episode_is_the_next_one_not_watched(seeded: Api) -> None:
    api = seeded
    await finish(api, ref(2, 2))
    await finish(api, ref(2, 1))  # went back to one that was missed: the second is already watched
    assert await listed(api) == [ref(2, 3)]


async def test_a_season_ends_into_the_next_and_the_last_episode_into_nothing(seeded: Api) -> None:
    api = seeded
    await finish(api, ref(1, 3))
    assert await listed(api) == [ref(2, 1)]
    await finish(api, ref(2, 4))
    assert await listed(api) == []
    # An episode that arrives later is offered then.
    async with api.c.db.session() as s:
        s.add(episode(2, 5))
        await s.commit()
    assert await listed(api) == [ref(2, 5)]


async def test_films_stay_while_unfinished_and_everything_is_newest_first(seeded: Api) -> None:
    api = seeded
    await report(api, "lib:catalog:tide", 40, of=100)
    await finish(api, ref(1, 1))
    await report(api, "lib:catalog:harbour", 10, of=100)
    assert await listed(api) == ["lib:catalog:harbour", ref(1, 2), "lib:catalog:tide"]
    await finish(api, "lib:catalog:harbour", of=100)
    await report(api, "lib:catalog:tide", 0.2, of=100)  # a few seconds in is a false start
    assert await listed(api) == [ref(1, 2)]


async def test_removing_a_next_episode_hides_the_series_until_it_is_watched_again(seeded: Api) -> None:
    api = seeded
    await finish(api, ref(2, 3))
    hide = {"id": ref(2, 4), "hidden": True}
    assert (await api.put("/history/continue-watching", params=hide)).status_code == 204
    assert await listed(api) == []
    # Nothing of it was watched: History does not list the mark.
    assert [t["id"] for t in (await api.get("/history")).json()] == [ref(2, 3)]
    assert (await api.put("/history/continue-watching", params={**hide, "hidden": False})).status_code == 204
    assert await listed(api) == [ref(2, 4)]
    assert await api.c.progress.get(api.profile_id, ref(2, 4)) is None  # undone: the mark is gone again

    assert (await api.put("/history/continue-watching", params=hide)).status_code == 204
    await report(api, ref(2, 4), 5)  # played from the series' page after all
    assert await listed(api) == [ref(2, 4)]


async def test_removing_is_refused_for_what_has_no_place_in_the_row(seeded: Api) -> None:
    api = seeded
    for id in ("lib:catalog:tide", SHOW, "lib:catalog:missing"):
        response = await api.put("/history/continue-watching", params={"id": id, "hidden": True})
        assert response.status_code == 404, id
    async with api.c.db.session() as s:
        assert (await s.scalars(select(Progress))).all() == []


async def test_a_removed_title_comes_back_when_it_is_watched_again(seeded: Api) -> None:
    api = seeded
    await report(api, "lib:catalog:tide", 40, of=100, state="paused")
    assert (
        await api.put("/history/continue-watching", params={"id": "lib:catalog:tide", "hidden": True})
    ).status_code == 204
    await report(api, "lib:catalog:tide", 40, of=100, state="stopped")  # a late report of the same sitting
    assert await listed(api) == []
    await report(api, "lib:catalog:tide", 41, of=100)
    assert await listed(api) == ["lib:catalog:tide"]


async def test_a_next_episode_from_a_disabled_source_is_not_offered(seeded: Api) -> None:
    api = seeded
    await finish(api, ref(2, 3))
    async with api.c.db.session() as s:
        await s.execute(update(Source).where(Source.id == "catalog").values(enabled=False))
        await s.commit()
    assert await listed(api) == []


async def test_a_caught_up_series_is_asked_for_new_episodes_in_the_background(
    seeded: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    api = seeded
    asked: list[str] = []

    async def refresh(show: Title) -> list[Title]:
        asked.append(show.ext_id)
        async with api.c.db.session() as s:
            s.add(episode(2, 5))
            await s.commit()
            return []

    monkeypatch.setattr(api.c.home._watching, "_refresh", refresh)
    await finish(api, ref(2, 3))
    assert await listed(api) == [ref(2, 4)] and asked == []  # there is a next episode: nothing to ask
    await finish(api, ref(2, 4))
    assert await listed(api) == []
    await asyncio.gather(*api.c.home._watching._refreshing)
    assert asked == ["chosen"]
    assert await listed(api) == [ref(2, 5)]
    # Caught up again: the series is not asked a second time so soon.
    await finish(api, ref(2, 5))
    assert await listed(api) == []
    await asyncio.gather(*api.c.home._watching._refreshing)
    assert asked == ["chosen"]


async def test_a_series_last_watched_long_ago_is_not_asked(seeded: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    api = seeded
    asked: list[str] = []

    async def refresh(show: Title) -> list[Title]:
        asked.append(show.ext_id)
        return []

    monkeypatch.setattr(api.c.home._watching, "_refresh", refresh)
    await finish(api, ref(2, 4))
    async with api.c.db.session() as s:
        long_ago = utcnow() - continue_watching.REFRESH_WITHIN - timedelta(days=1)
        await s.execute(update(Progress).values(updated_at=long_ago))
        await s.commit()
    assert await listed(api) == []
    await asyncio.gather(*api.c.home._watching._refreshing)
    assert asked == []


# ---------------------------------------------------------------- each person's own, and first
async def test_each_person_on_a_shared_tv_sees_only_their_own(seeded: Api) -> None:
    """The owner and Amy take turns on one TV through "Who's watching?": each one's row is theirs alone."""
    from tests.test_shared_devices import bearer, pair, switch, user

    api = seeded
    amy = await user(api, "Amy")
    tv = await pair(api, shared_device=True)

    async def play(tokens: dict[str, Any], id: str, minutes: float, of: int, state: str = "playing") -> None:
        body = {"id": id, "position_ms": int(minutes * MIN), "duration_ms": of * MIN, "state": state}
        sent = await api.client.post("/api/v1/playback/progress", json=body, headers=bearer(tokens))
        assert sent.status_code == 204, sent.text

    await play(tv, "lib:catalog:tide", 20, 100)  # the owner, who paired the TV
    turned = await switch(api, tv, amy["id"])
    assert turned.status_code == 200, turned.text
    amy_tv = turned.json()
    await play(amy_tv, "lib:catalog:harbour", 30, 100)
    await play(amy_tv, ref(1, 1), 50, 50, state="stopped")  # finished: the next episode is hers to watch

    home = await api.client.get("/api/v1/home", headers=bearer(amy_tv))
    assert home.status_code == 200, home.text
    rows = home.json()["rows"]
    assert [t["id"] for t in rows[0]["tiles"]] == [ref(1, 2), "lib:catalog:harbour"]
    assert rows[0]["id"] == "continue_watching"
    # The owner's own Home, signed in elsewhere: their film, nothing of Amy's.
    assert await listed(api) == ["lib:catalog:tide"]


async def test_continue_watching_leads_home_even_after_the_rows_were_reordered(seeded: Api) -> None:
    api = seeded
    await report(api, "lib:catalog:tide", 20, of=100)
    layout = [{"id": "recently_added", "sort": 1}, {"id": "continue_watching", "sort": 500}]
    assert (await api.put(f"/profiles/{api.profile_id}/home_layout", json={"rows": layout})).status_code == 200
    rows = (await api.get("/home")).json()["rows"]
    assert rows[0]["id"] == "continue_watching"
    # Hidden is still hidden.
    layout = [{"id": "continue_watching", "hidden": True}]
    assert (await api.put(f"/profiles/{api.profile_id}/home_layout", json={"rows": layout})).status_code == 200
    assert "continue_watching" not in [r["id"] for r in (await api.get("/home")).json()["rows"]]
