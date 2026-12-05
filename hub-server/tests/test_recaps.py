"""The recap: full plots from Wikipedia (an episode's article or its season's table row), else the
metadata overview; the cache, its lifetimes and failing soft. Every title, page and plot here is invented,
and the network is mocked."""

from __future__ import annotations

import asyncio
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import httpx
import pytest
import respx

from app.adapters.wikipedia import client as wiki_module
from app.adapters.wikipedia.client import (
    WIKI_API,
    WIKIDATA_API,
    WikipediaClient,
    WikiUnavailable,
    episode_rows,
    heading_text,
    html_paragraphs,
    main_articles,
    match_episode,
    names_agree,
)
from app.domain.entities import MetaTitle
from app.domain.ports import AdapterContext
from app.infra.cache import MemoryCache
from app.infra.models import Source, Title, TitleRecap
from app.services import recaps as recaps_module
from app.services.ids import normalise_title
from app.services.recaps import FOUND_TTL, MISSING_TTL, RETRY_TTL, RecapService
from tests.conftest import Api, http_factory

NOW = datetime(2026, 12, 1, 12, 0, tzinfo=UTC)

PLOT_HTML = """<div class="mw-parser-output"><div class="mw-heading mw-heading2"><h2 id="Plot">Plot</h2></div>
<style>.x{}</style>
<p>Mara Quill inherits a lighthouse<sup class="reference"><a href="#c1">[1]</a></sup> on Cedar Lane and
finds its keeper&#160;still living in the cellar.</p>
<figure><figcaption>The lighthouse in winter</figcaption></figure>
<table class="infobox"><tr><td>Not plot</td></tr></table>
<p>In the end she lets the light go dark [citation needed], and the keeper walks into the sea.</p>
<p></p></div>"""


def _episode_table(rows: list[tuple[int, int, str, str | None, str | None]], in_season: bool = True) -> str:
    header = (
        '<th scope="col">No.<br />overall</th><th scope="col">No. in<br />season</th>'
        if in_season
        else '<th scope="col">No.</th>'
    )
    body = ""
    for overall, number, title, link, summary in rows:
        cell = f'"<a href="/wiki/{link}">{title}</a>"' if link else f'"{title}"'
        cols = f'<th scope="row">{overall}</th>' + (f"<td>{number}</td>" if in_season else "")
        body += f'<tr class="vevent module-episode-list-row">{cols}<td class="summary">{cell}</td><td>Jan 1</td></tr>'
        if summary:
            body += f'<tr class="expand-child"><td class="description"><div class="shortSummaryText">{summary}<sup class="reference">[3]</sup></div></td></tr>'
    return (
        f'<table class="wikitable plainrowheaders wikiepisodetable"><tbody><tr>{header}'
        f'<th scope="col">Title</th><th scope="col">Original release date</th></tr>{body}</tbody></table>'
    )


# ------------------------------------------------------------------ parsing
def test_html_paragraphs_keeps_prose_only() -> None:
    assert html_paragraphs(PLOT_HTML) == [
        "Mara Quill inherits a lighthouse on Cedar Lane and finds its keeper still living in the cellar.",
        "In the end she lets the light go dark, and the keeper walks into the sea.",
    ]
    assert html_paragraphs("") == []
    assert html_paragraphs("<p>   </p>") == []


def test_long_plots_are_cut_at_a_paragraph(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(wiki_module, "MAX_CHARS", 30)
    assert html_paragraphs("<p>" + "a" * 20 + "</p><p>" + "b" * 20 + "</p>") == ["a" * 20]


def test_episode_rows_read_numbers_titles_links_and_summaries() -> None:
    table = _episode_table(
        [(9, 1, "Low Tide", "Low_Tide_(Cedar_Lane)", "Mara <b>arrives</b>."), (10, 2, "The Keeper", None, None)]
    )
    rows = episode_rows(table)
    assert [(r.overall, r.in_season, r.title, r.link, r.summary) for r in rows] == [
        (9, 1, "Low Tide", "Low Tide (Cedar Lane)", ["Mara arrives."]),
        (10, 2, "The Keeper", None, []),
    ]
    red = episode_rows(
        _episode_table([(1, 1, "Gone", None, None)]).replace('"Gone"', '"<a href="/wiki/Gone" class="new">Gone</a>"')
    )
    assert red[0].link is None  # a red link is no article
    noted = episode_rows(
        _episode_table([(1, 1, "Gone", None, None)]).replace(
            '"Gone"', '"Gone" (<a href="/wiki/Japanese_language">Japanese</a>: x)'
        )
    )
    assert noted[0].title == "Gone" and noted[0].link is None  # a link in a note is not the episode's article


def test_matching_needs_the_season_number_and_no_contradicting_name() -> None:
    rows = episode_rows(_episode_table([(9, 1, "Low Tide", None, "One."), (10, 2, "The Keeper", None, "Two.")]))
    assert match_episode(rows, 2, "The Keeper") is rows[1]
    assert match_episode(rows, 2, None) is rows[1]
    assert match_episode(rows, 2, "Episode 2") is rows[1]  # a generic name says nothing
    assert match_episode(rows, 2, "Something Else Entirely") is None
    assert match_episode(rows, 3, None) is None
    # A table with one "No." column: overall or in season? Only with the name agreeing.
    single = episode_rows(
        _episode_table([(1, 1, "Low Tide", None, "One."), (2, 2, "Keeper", None, "Two.")], in_season=False)
    )
    assert single[1].single == 2 and single[1].in_season is None
    assert match_episode(single, 2, None) is None
    assert match_episode(single, 2, "The Keeper") is single[1]


def test_names_agree_and_headings() -> None:
    assert names_agree("The Keeper", "Keeper") is True
    assert names_agree("Cat's in the Bag...", "Cat's in the Bag…") is True
    assert names_agree("Low Tide", "High Water") is False
    assert names_agree(None, "x") is None and names_agree("Chapter 3", "Anything") is None
    assert heading_text("<i>El Camino</i> (2019)") == "el camino (2019)"
    note = (
        '<div class="hatnote navigation-not-searchable">Main article: <a href="/wiki/Cedar_Lane_season_1">x</a></div>'
    )
    see = '<div class="hatnote">See also: <a href="/wiki/Other">y</a></div>'
    assert main_articles(note + see) == ["Cedar Lane season 1"]


# ------------------------------------------------------------------ a mocked Wikipedia
class FakeWiki:
    """Wikidata and Wikipedia's action API, from dictionaries; counts every request."""

    def __init__(self) -> None:
        self.sitelinks: dict[str, str] = {}
        self.imdb: dict[str, list[str]] = {}
        # page -> (sections [(index, line)], {index: html}); a redirect is {"to": page}
        self.pages: dict[str, Any] = {}
        self.calls: list[dict[str, str]] = []
        self.down = False

    def __call__(self, request: httpx.Request) -> httpx.Response:
        q = dict(request.url.params)
        self.calls.append(q)
        assert "StreamHub" in request.headers["user-agent"] and "https://" in request.headers["user-agent"]
        if self.down:
            return httpx.Response(503)
        if request.url.host == "www.wikidata.org":
            if q.get("action") == "wbgetentities":
                qid = q["ids"]
                links = {"enwiki": {"title": self.sitelinks[qid]}} if qid in self.sitelinks else {}
                return httpx.Response(200, json={"entities": {qid: {"id": qid, "sitelinks": links}}})
            imdb = q["srsearch"].split("=", 1)[1]
            return httpx.Response(200, json={"query": {"search": [{"title": x} for x in self.imdb.get(imdb, [])]}})
        page = q["page"]
        entry = self.pages.get(page)
        if isinstance(entry, dict):
            page, entry = entry["to"], self.pages[entry["to"]]
        if entry is None:
            return httpx.Response(200, json={"error": {"code": "missingtitle", "info": "no such page"}})
        sections, texts = entry
        if q["prop"] == "tocdata":
            toc = [{"index": i, "line": line, "hLevel": 2} for i, line in sections]
            return httpx.Response(200, json={"parse": {"title": page, "tocdata": {"sections": toc}}})
        return httpx.Response(200, json={"parse": {"title": page, "text": texts[q["section"]]}})


def _wiki_client() -> WikipediaClient:
    return WikipediaClient(AdapterContext(http_factory=http_factory, cache=MemoryCache(), data_dir=Path("/tmp")))


def _mock(router: respx.MockRouter, fake: FakeWiki) -> None:
    router.get(WIKI_API).mock(side_effect=fake)
    router.get(WIKIDATA_API).mock(side_effect=fake)


async def test_client_finds_articles_by_wikidata_and_imdb_and_reads_the_plot() -> None:
    fake = FakeWiki()
    fake.sitelinks["Q10"] = "Cedar Lane (film)"
    fake.imdb = {"tt0000441": ["Q10"], "tt0000999": ["Q1", "Q2"]}
    fake.pages["Cedar Lane (film)"] = ([("1", "Cast"), ("2", "Plot"), ("T-1", "Plot")], {"2": PLOT_HTML})
    client = _wiki_client()
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        assert await client.qid_for_imdb("tt0000441") == "Q10"
        assert await client.qid_for_imdb("tt0000999") is None  # two items claim it: not reliable
        assert await client.qid_for_imdb("nm123") is None
        assert await client.enwiki_title("Q10") == "Cedar Lane (film)"
        assert await client.enwiki_title("Q11") is None
        assert await client.enwiki_title("Q10; drop") is None
        plot = await client.plot("Cedar Lane (film)")
        assert plot is not None and plot.url == "https://en.wikipedia.org/wiki/Cedar_Lane_(film)#Plot"
        assert len(plot.paragraphs) == 2
        assert await client.plot("No Such Page") is None
        before = len(fake.calls)
        await client.plot("Cedar Lane (film)")
        assert len(fake.calls) == before  # answers are cached
        fake.down = True
        with pytest.raises(WikiUnavailable):
            await client.enwiki_title("Q12")


def _list_and_season_pages(fake: FakeWiki) -> None:
    hatnote = '<div class="hatnote">Main article: <a href="/wiki/Cedar_Lane_season_1">Cedar Lane season 1</a></div>'
    overview_only = _episode_table([(1, 1, "Low Tide", None, None), (2, 2, "The Keeper", None, None)])
    fake.pages["List of Cedar Lane episodes"] = (
        [("1", "Series overview"), ("2", "Episodes"), ("3", "Season 1 (2020)"), ("4", "Season 2 (2021)")],
        {"3": "<h3>Season 1</h3>" + hatnote + overview_only},
    )
    fake.pages["Cedar Lane season 1"] = (
        [("1", "Cast"), ("2", "Episodes")],
        {
            "2": _episode_table(
                [
                    (1, 1, "Low Tide", "Low_Tide_(Cedar_Lane)", "Mara arrives."),
                    (2, 2, "The Keeper", None, "Mara finds the keeper in the cellar and learns he is her father."),
                ]
            )
        },
    )
    fake.pages["Low Tide (Cedar Lane)"] = ([("1", "Plot summary")], {"1": PLOT_HTML})


async def test_episode_rows_are_found_through_the_list_article_hatnote() -> None:
    fake = FakeWiki()
    _list_and_season_pages(fake)
    client = _wiki_client()
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        hit = await client.episode_summary("Cedar Lane (TV series)", 1, 2, "The Keeper")
        assert hit is not None and hit.page == "Cedar Lane season 1"
        assert hit.url == "https://en.wikipedia.org/wiki/Cedar_Lane_season_1#Episodes"
        assert hit.row.summary == ["Mara finds the keeper in the cellar and learns he is her father."]
        assert await client.episode_summary("Cedar Lane (TV series)", 1, 2, "A Different Name") is None
        assert await client.episode_summary("Cedar Lane (TV series)", 3, 1, None) is None


# ------------------------------------------------------------------ the service and the endpoint
class FakeTmdb:
    def __init__(self) -> None:
        self.enabled = True
        self.movies: dict[int, tuple[MetaTitle, dict[str, Any]]] = {}
        self.shows: dict[int, dict[str, Any]] = {}
        self.episodes: dict[tuple[int, int, int], dict[str, Any]] = {}

    async def details(self, media_type: str, tmdb_id: int) -> MetaTitle | None:
        return self.movies[tmdb_id][0] if media_type == "movie" and tmdb_id in self.movies else None

    async def external_ids(self, media_type: str, tmdb_id: int) -> dict[str, Any]:
        if media_type == "movie":
            return self.movies[tmdb_id][1] if tmdb_id in self.movies else {}
        return self.shows.get(tmdb_id, {})

    async def episode(self, tmdb_id: int, season: int, episode: int) -> dict[str, Any] | None:
        return self.episodes.get((tmdb_id, season, episode))


async def _seed(api: Api) -> None:
    async with api.c.db.session() as s:
        s.add(Source(id="box", name="Box", type="xtream", config_enc="unused"))
        await s.flush()

        def t(ext: str, kind: str, title: str, **kw: Any) -> Title:
            return Title(source_id="box", ext_id=ext, kind=kind, title=title, norm_title=normalise_title(title), **kw)

        s.add(t("cl", "vod", "Cedar Lane", tmdb_id=4401, overview="A woman inherits a lighthouse."))
        s.add(t("show", "series", "Cedar Lane", tmdb_id=88))
        s.add(t("s1", "season", "Season 1", parent_ext_id="show", season_number=1))
        s.add(t("e2", "episode", "S01E02 - The Keeper", parent_ext_id="s1", episode_number=2, overview="Short."))
        s.add(t("x", "vod", "Night Film", tmdb_id=9999, adult=True, overview="Adult."))
        s.add(t("plain", "vod", "Home Video", overview="Line one.\n\nLine two."))
        await s.commit()


def _service(api: Api, tmdb: FakeTmdb) -> RecapService:
    service = RecapService(api.c.db, tmdb, _wiki_client())  # type: ignore[arg-type]
    api.c.recaps = service
    return service


async def _stored(api: Api, key: str) -> TitleRecap | None:
    async with api.c.db.session() as s:
        return await s.get(TitleRecap, key)


async def test_a_film_gets_its_wikipedia_plot_credited_and_cached(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    meta = MetaTitle(tmdb_id=4401, media_type="movie", title="Cedar Lane", overview="A lighthouse, a keeper.")
    tmdb.movies[4401] = (meta, {"wikidata_id": "Q10", "imdb_id": "tt0000441"})
    _service(api, tmdb)
    fake = FakeWiki()
    fake.sitelinks["Q10"] = "Cedar Lane (film)"
    fake.pages["Cedar Lane (film)"] = ([("1", "Plot")], {"1": PLOT_HTML})
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        r = await api.get("/titles/lib:box:cl/recap")
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["available"] and body["source"] == "wikipedia" and body["source_label"] == "Wikipedia"
        assert body["paragraphs"][1].startswith("In the end")
        assert body["source_url"] == "https://en.wikipedia.org/wiki/Cedar_Lane_(film)#Plot"
        assert body["license"] == "CC BY-SA 4.0" and "Cedar Lane (film)" in body["attribution"]
        assert r.headers["cache-control"] == "private, no-store"
        calls = len(fake.calls)
        # The TMDB id is the key: the film's TMDB page shares the answer, and nothing is asked again.
        again = (await api.get("/titles/tmdb:movie:4401/recap")).json()
        assert again["paragraphs"] == body["paragraphs"] and again["id"] == "tmdb:movie:4401"
        assert len(fake.calls) == calls
    row = await _stored(api, "movie:4401")
    assert row is not None and row.expires_at - row.fetched_at == FOUND_TTL


async def test_an_episode_without_an_article_uses_its_season_table_row(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    tmdb.shows[88] = {"wikidata_id": "Q20"}
    tmdb.episodes[(88, 1, 2)] = {"name": "The Keeper", "overview": "Mara meets the keeper.", "external_ids": {}}
    _service(api, tmdb)
    fake = FakeWiki()
    fake.sitelinks["Q20"] = "Cedar Lane (TV series)"
    _list_and_season_pages(fake)
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        body = (await api.get("/titles/lib:box:e2/recap")).json()
    assert body["source"] == "wikipedia"
    assert body["paragraphs"] == ["Mara finds the keeper in the cellar and learns he is her father."]
    assert body["source_title"] == "Cedar Lane season 1"
    assert await _stored(api, "tv:88:s1e2") is not None


async def test_an_episode_article_wins_over_the_table_row(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    tmdb.episodes[(88, 1, 2)] = {"name": "The Keeper", "overview": "", "external_ids": {"wikidata_id": "Q30"}}
    _service(api, tmdb)
    fake = FakeWiki()
    fake.sitelinks["Q30"] = "The Keeper (Cedar Lane)"
    fake.pages["The Keeper (Cedar Lane)"] = ([("1", "Production"), ("2", "Synopsis")], {"2": PLOT_HTML})
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        body = (await api.get("/titles/lib:box:e2/recap")).json()
    assert body["source_url"] == "https://en.wikipedia.org/wiki/The_Keeper_(Cedar_Lane)#Synopsis"


async def test_without_wikipedia_the_longest_overview_is_kept_for_a_shorter_time(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    tmdb.movies[4401] = (MetaTitle(tmdb_id=4401, media_type="movie", title="Cedar Lane", overview="Short."), {})
    service = _service(api, tmdb)
    fake = FakeWiki()
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        body = await service.recap("lib:box:cl", now=NOW)
    # The library's overview is longer than TMDB's here; no article is known at all.
    assert body["source"] == "library" and body["paragraphs"] == ["A woman inherits a lighthouse."]
    assert "license" not in body
    row = await _stored(api, "movie:4401")
    assert row is not None and row.expires_at == NOW + MISSING_TTL
    plain = await service.recap("lib:box:plain", now=NOW)
    assert plain["paragraphs"] == ["Line one.", "Line two."]


async def test_wikipedia_down_is_remembered_briefly_and_never_fails_the_page(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    tmdb.movies[4401] = (
        MetaTitle(tmdb_id=4401, media_type="movie", title="Cedar Lane", overview="A much longer overview from TMDB."),
        {"wikidata_id": "Q10"},
    )
    service = _service(api, tmdb)
    fake = FakeWiki()
    fake.down = True
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        body = await service.recap("lib:box:cl", now=NOW)
    assert body["source"] == "tmdb" and body["source_url"] == "https://www.themoviedb.org/movie/4401"
    row = await _stored(api, "movie:4401")
    assert row is not None and row.expires_at == NOW + RETRY_TTL


async def test_stale_answers_are_served_and_refreshed_behind(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    tmdb.movies[4401] = (MetaTitle(tmdb_id=4401, media_type="movie", title="Cedar Lane"), {"wikidata_id": "Q10"})
    service = _service(api, tmdb)
    fake = FakeWiki()
    fake.down = True
    with respx.mock(assert_all_called=False) as router:
        _mock(router, fake)
        first = await service.recap("lib:box:cl", now=NOW)
        assert first["source"] == "library"
        fake.down = False
        fake.sitelinks["Q10"] = "Cedar Lane (film)"
        fake.pages["Cedar Lane (film)"] = ([("1", "Plot")], {"1": PLOT_HTML})
        later = NOW + timedelta(hours=2)
        assert (await service.recap("lib:box:cl", now=later))["source"] == "library"
        await asyncio.gather(*service._inflight.values())
        assert (await service.recap("lib:box:cl", now=later))["source"] == "wikipedia"


async def test_a_slow_lookup_is_not_waited_for(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    await _seed(api)
    monkeypatch.setattr(recaps_module, "WAIT_S", 0.05)

    class SlowTmdb(FakeTmdb):
        async def external_ids(self, media_type: str, tmdb_id: int) -> dict[str, Any]:
            await asyncio.sleep(0.3)
            return {}

    service = _service(api, SlowTmdb())
    with respx.mock(assert_all_called=False):
        body = await service.recap("lib:box:cl", now=NOW)
        assert body["paragraphs"] == ["A woman inherits a lighthouse."]
        assert await _stored(api, "movie:4401") is None
        await asyncio.gather(*service._inflight.values())
    assert await _stored(api, "movie:4401") is not None


async def test_series_seasons_adult_titles_and_unknown_ids_have_no_recap(api: Api) -> None:
    await _seed(api)
    tmdb = FakeTmdb()
    _service(api, tmdb)
    with respx.mock(assert_all_called=False) as router:
        route = router.route(host__in=["en.wikipedia.org", "www.wikidata.org"]).mock(return_value=httpx.Response(500))
        for hub_id in ("lib:box:show", "lib:box:s1", "tmdb:tv:88"):
            body = (await api.get(f"/titles/{hub_id}/recap")).json()
            assert (body["id"], body["available"], body["paragraphs"], body["source"]) == (hub_id, False, [], None)
        assert (await api.c.recaps.recap("lib:box:x"))["available"] is False
        assert not route.called
    assert (await api.get("/titles/lib:box:nope/recap")).status_code in (200, 404)


async def test_a_lookup_bug_fails_soft_and_backs_off(api: Api) -> None:
    await _seed(api)

    class Broken(FakeTmdb):
        calls = 0

        async def external_ids(self, media_type: str, tmdb_id: int) -> dict[str, Any]:
            Broken.calls += 1
            raise RuntimeError("bug")

    service = _service(api, Broken())
    assert (await service.recap("lib:box:cl", now=NOW))["source"] == "library"
    assert (await service.recap("lib:box:cl", now=NOW + timedelta(minutes=10)))["source"] == "library"
    assert Broken.calls == 1
