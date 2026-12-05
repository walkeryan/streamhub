"""Wikipedia / Wikidata adapter: plot sections and episode summaries as clean paragraphs.

Plain metadata, nothing generated: the text is the article's own, with its source and licence
(CC BY-SA 4.0) passed on so a page can credit it.

How an article is found, never by a title search:

- **Wikidata id → English article.** TMDB's ``external_ids`` carry the title's Wikidata id
  (``Q83495``); ``wbgetentities`` gives that item's ``enwiki`` sitelink.
- **IMDb id → Wikidata id**, when TMDB has none: ``haswbstatement:P345=tt…`` must find exactly one
  item.

From an article, ``plot`` reads the first section headed Plot, Plot summary, Synopsis, Summary or
Story. For an episode without an article of its own, ``episode_summary`` reads the summary row of
the season's episode table: the season article (``Show season 2`` / ``Show series 2``), the "List of
… episodes" article's "Season 2" section (and the season article its hatnote names), or the show
article's own episode list. A row is taken only when its "No. in season" is the episode's number
(a table with a single "No." column also needs the episode's name to agree), and never when the
row's title plainly disagrees with the episode's name.

Requests use the MediaWiki action API with a descriptive User-Agent (no personal details) and the
answers each lookup needs are kept in the shared cache, so the episodes of one season read their
season's table once. Network failures, 429 and 5xx raise ``WikiUnavailable``; a missing page or an
item without an English article is simply ``None``.
"""

from __future__ import annotations

import html as html_lib
import logging
import re
from dataclasses import dataclass, field
from difflib import SequenceMatcher
from typing import Any
from urllib.parse import quote, unquote

import httpx
from lxml import html as lxml_html

from app.domain.ports import AdapterContext
from app.infra.http import request_with_retry

log = logging.getLogger(__name__)

WIKI_API = "https://en.wikipedia.org/w/api.php"
WIKIDATA_API = "https://www.wikidata.org/w/api.php"
ARTICLE_URL = "https://en.wikipedia.org/wiki/"
# Wikimedia refuses clients whose User-Agent names no URL; this is the hub's generic one (no personal details).
USER_AGENT = "StreamHub/1.0 (+https://github.com/streamhub; self-hosted media hub, plot recaps)"
LICENSE = "CC BY-SA 4.0"
LICENSE_URL = "https://creativecommons.org/licenses/by-sa/4.0/"
TIMEOUT_S = 10.0
# Lookups are kept this long in the shared cache (articles change slowly; the recap itself is
# cached longer, see services/recaps.py).
CACHE_TTL_S = 3 * 24 * 3600
# Pages one episode lookup may read: season article, list article, the hatnote's season article…
MAX_PAGES = 6
# A plot longer than this is cut at a paragraph boundary (some film articles run long).
MAX_CHARS = 20_000

PLOT_HEADINGS = ("plot", "plot summary", "synopsis", "summary", "story", "storyline", "plot synopsis")
EPISODE_HEADINGS = ("episodes", "episode list", "list of episodes")
# Elements whose text is never part of the plot.
JUNK_XPATH = "|".join(
    f".//{x}"
    for x in (
        "sup",
        "style",
        "script",
        "table",
        "figure",
        "h2",
        "h3",
        "h4",
        "h5",
        "h6",
        "*[contains(concat(' ', normalize-space(@class), ' '), ' hatnote ')]",
        "*[contains(@class, 'mw-editsection')]",
        "*[contains(@class, 'reflist')]",
        "*[contains(@class, 'thumb')]",
        "*[contains(@class, 'navbox')]",
        "*[contains(@class, 'metadata')]",
        "*[contains(@class, 'noprint')]",
        "*[contains(@class, 'mw-empty-elt')]",
        "*[contains(@class, 'mw-heading')]",
    )
)
_QID = re.compile(r"^Q[1-9]\d{0,11}$")
_IMDB = re.compile(r"^tt\d{5,10}$")
_CITATION = re.compile(r"\[(?:\d+|[a-z]|note \d+|nb \d+|citation needed|clarification needed|when\?|who\?)\]", re.I)
_SPACE = re.compile(r"\s+")
_TAG = re.compile(r"<[^>]+>")
_GENERIC_NAME = re.compile(r"^(episode|chapter|part|ep\.?)\s*\d+$", re.I)


class WikiUnavailable(Exception):
    """Wikipedia or Wikidata could not answer now (network, rate limit, server error)."""


@dataclass
class WikiText:
    """Paragraphs of an article (or of one episode's summary row) and where they come from."""

    paragraphs: list[str]
    title: str
    url: str

    @property
    def length(self) -> int:
        return sum(len(p) for p in self.paragraphs)


@dataclass
class EpisodeRow:
    """One row of a ``wikiepisodetable``."""

    in_season: int | None = None
    overall: int | None = None
    single: int | None = None  # the only "No." column: overall or in season, the table does not say
    title: str = ""
    link: str | None = None  # the episode's own article, when the title cell links one
    summary: list[str] = field(default_factory=list)


@dataclass
class EpisodeHit:
    row: EpisodeRow
    page: str
    anchor: str | None = None

    @property
    def url(self) -> str:
        return article_url(self.page, self.anchor)


# ------------------------------------------------------------------ parsing (pure)
def article_url(title: str, anchor: str | None = None) -> str:
    url = ARTICLE_URL + quote(title.replace(" ", "_"), safe="()_,'!:-.")
    return url + "#" + quote(anchor.replace(" ", "_"), safe="()_,'!:-.") if anchor else url


def clean_text(text: str) -> str:
    """Whitespace collapsed, citation brackets ([1], [a], [citation needed]) removed."""
    text = _CITATION.sub("", text.replace("\xa0", " "))
    text = _SPACE.sub(" ", text).strip()
    return re.sub(r"\s+([,.;:!?])", r"\1", text)


def heading_text(line: str) -> str:
    """A table-of-contents line (it may carry markup such as ``<i>``) as plain lower-case text."""
    return clean_text(html_lib.unescape(_TAG.sub("", line or ""))).lower()


def _fragment(markup: str) -> Any:
    root = lxml_html.fragment_fromstring(markup or "<div></div>", create_parent="div")
    for br in root.iter("br"):  # "No. in<br>season" reads "No. in season"
        br.tail = " " + (br.tail or "")
    return root


def _drop_junk(root: Any) -> None:
    for el in root.xpath(JUNK_XPATH):
        if el.getparent() is not None:
            el.drop_tree()


def _cap(paragraphs: list[str]) -> list[str]:
    out: list[str] = []
    total = 0
    for p in paragraphs:
        if out and total + len(p) > MAX_CHARS:
            break
        out.append(p)
        total += len(p)
    return out


def html_paragraphs(markup: str) -> list[str]:
    """The prose paragraphs of a section's HTML, without references, tables, pictures or headings."""
    if not markup or not markup.strip():
        return []
    try:
        root = _fragment(markup)
    except Exception:  # lxml raises a few different errors on broken markup
        return []
    _drop_junk(root)
    blocks = root.xpath(".//p|.//li[not(ancestor::li)]")
    paragraphs = [clean_text(b.text_content()) for b in blocks]
    return _cap([p for p in paragraphs if len(p) > 1])


def _wiki_link(a: Any) -> str | None:
    href = a.get("href") or ""
    if not href.startswith("/wiki/") or "new" in (a.get("class") or "").split():
        return None
    name = unquote(href.removeprefix("/wiki/").split("#", 1)[0]).replace("_", " ").strip()
    if not name or ":" in name:  # File:, Help:, Category:…
        return None
    return name


def main_articles(markup: str) -> list[str]:
    """Articles a section's "Main article:" hatnotes point to (a list article's season sections)."""
    try:
        root = _fragment(markup)
    except Exception:
        return []
    out: list[str] = []
    for note in root.xpath(".//*[contains(concat(' ', normalize-space(@class), ' '), ' hatnote ')]"):
        if not clean_text(note.text_content()).lower().startswith(("main article", "main articles")):
            continue
        for a in note.xpath(".//a"):
            link = _wiki_link(a)
            if link and link not in out:
                out.append(link)
    return out


def _number(text: str) -> int | None:
    m = re.match(r"\s*(\d{1,4})", text or "")
    return int(m.group(1)) if m else None


def _row_title(cell: Any) -> tuple[str, str | None]:
    for el in cell.xpath(".//sup"):
        el.drop_tree()
    text = clean_text(cell.text_content())
    # "Pilot" (with quotes), sometimes followed by an alternative title or a note.
    m = re.match(r'^["“]([^"”]+)["”]', text)
    title = m.group(1).strip() if m else text.strip('"“” ')
    # The episode's own article is the link on its title, not one in a note ("Japanese language").
    link = None
    for a in cell.xpath(".//a"):
        found = _wiki_link(a)
        if found and names_agree(title, clean_text(a.text_content())):
            link = found
            break
    return title, link


def episode_rows(markup: str) -> list[EpisodeRow]:
    """Every row of every ``wikiepisodetable`` in a section's HTML, with its summary when it has one."""
    try:
        root = _fragment(markup)
    except Exception:
        return []
    rows: list[EpisodeRow] = []
    for table in root.xpath(".//table[contains(concat(' ', normalize-space(@class), ' '), ' wikiepisodetable ')]"):
        trs = table.xpath("./tr|./tbody/tr")
        if not trs:
            continue
        labels = [clean_text(th.text_content()).lower() for th in trs[0].xpath("./th")]
        in_season = next((i for i, x in enumerate(labels) if "in season" in x or "in series" in x), None)
        overall = next((i for i, x in enumerate(labels) if "overall" in x), None)
        single = 0 if in_season is None and overall is None and labels and labels[0].startswith("no") else None
        for tr in trs[1:]:
            if "vevent" not in (tr.get("class") or "").split():
                continue
            cells = tr.xpath("./th|./td")

            def at(i: int | None, cells: list[Any] = cells) -> int | None:
                return _number(cells[i].text_content()) if i is not None and i < len(cells) else None

            row = EpisodeRow(in_season=at(in_season), overall=at(overall), single=at(single))
            summary_cell = tr.xpath("./td[contains(concat(' ', normalize-space(@class), ' '), ' summary ')]")
            if summary_cell:
                row.title, row.link = _row_title(summary_cell[0])
            nxt = tr.getnext()
            if nxt is not None and "expand-child" in (nxt.get("class") or "").split():
                desc = nxt.xpath(".//td[contains(concat(' ', normalize-space(@class), ' '), ' description ')]")
                if desc:
                    _drop_junk(desc[0])
                    paras = [clean_text(p.text_content()) for p in desc[0].xpath(".//p")]
                    paras = [p for p in paras if p] or [clean_text(desc[0].text_content())]
                    row.summary = _cap([p for p in paras if p])
            rows.append(row)
    return rows


def _norm_name(name: str) -> str:
    text = re.sub(r"[^0-9a-z]+", " ", name.lower()).strip()
    return re.sub(r"^the ", "", text).replace(" ", "")


def names_agree(episode_name: str | None, row_title: str | None) -> bool | None:
    """True when the names match, False when they plainly differ, None when one is unknown or generic."""
    if not episode_name or not row_title or _GENERIC_NAME.match(episode_name.strip()):
        return None
    a, b = _norm_name(episode_name), _norm_name(row_title)
    if not a or not b:
        return None
    if a == b or (min(len(a), len(b)) >= 4 and (a in b or b in a)):
        return True
    return SequenceMatcher(None, a, b).ratio() >= 0.75


def match_episode(rows: list[EpisodeRow], episode: int, name: str | None) -> EpisodeRow | None:
    """The row of episode ``episode`` of the season these rows list; see the module notes for the rules."""
    for row in rows:
        agree = names_agree(name, row.title)
        if agree is False:
            continue
        if row.in_season is not None:
            if row.in_season == episode:
                return row
        elif row.single is not None and row.single == episode and agree is True:
            return row
    return None


def season_heading(line: str, season: int) -> bool:
    return re.match(rf"^(season|series)\s+{season}\b", heading_text(line)) is not None


def any_season_heading(line: str) -> bool:
    return re.match(r"^(season|series)\s+\d+\b", heading_text(line)) is not None


# ------------------------------------------------------------------ client
class WikipediaClient:
    def __init__(self, ctx: AdapterContext) -> None:
        self._ctx = ctx

    async def _get(self, url: str, params: dict[str, Any]) -> dict[str, Any]:
        query = {"format": "json", "formatversion": "2", **params}
        cache_key = "wiki:" + url + "?" + "&".join(f"{k}={v}" for k, v in sorted(query.items()))
        cached = await self._ctx.cache.get(cache_key)
        if isinstance(cached, dict):
            return cached
        try:
            async with self._ctx.http_factory(
                timeout=TIMEOUT_S, headers={"User-Agent": USER_AGENT, "Accept": "application/json"}
            ) as client:
                # One retry with backoff on 429/5xx: a heavy page's parse now and then times out once.
                resp = await request_with_retry(client, "GET", url, params=query, retries=1)
        except httpx.HTTPError as exc:
            raise WikiUnavailable(f"request failed: {type(exc).__name__}") from exc
        if resp.status_code == 429 or resp.status_code >= 500:
            raise WikiUnavailable(f"status {resp.status_code}")
        if resp.status_code >= 400:
            data: Any = {}
        else:
            try:
                data = resp.json()
            except ValueError as exc:
                raise WikiUnavailable("no JSON") from exc
        if not isinstance(data, dict):
            data = {}
        error = data.get("error")
        if isinstance(error, dict) and str(error.get("code") or "") in ("ratelimited", "maxlag", "readonly"):
            raise WikiUnavailable(str(error.get("code")))
        await self._ctx.cache.set(cache_key, data, CACHE_TTL_S)
        return data

    async def enwiki_title(self, qid: str | None) -> str | None:
        """The English Wikipedia article of a Wikidata item, if it has one."""
        if not qid or not _QID.match(qid):
            return None
        data = await self._get(
            WIKIDATA_API, {"action": "wbgetentities", "ids": qid, "props": "sitelinks", "sitefilter": "enwiki"}
        )
        entity = (data.get("entities") or {}).get(qid)
        if not isinstance(entity, dict):
            return None
        site = (entity.get("sitelinks") or {}).get("enwiki")
        title = site.get("title") if isinstance(site, dict) else None
        return title if isinstance(title, str) and title.strip() else None

    async def qid_for_imdb(self, imdb_id: str | None) -> str | None:
        """The one Wikidata item carrying this IMDb id (P345); None when none or several do."""
        if not imdb_id or not _IMDB.match(imdb_id):
            return None
        data = await self._get(
            WIKIDATA_API,
            {"action": "query", "list": "search", "srsearch": f"haswbstatement:P345={imdb_id}", "srlimit": "2"},
        )
        hits = ((data.get("query") or {}).get("search")) or []
        qids = [h.get("title") for h in hits if isinstance(h, dict)]
        return qids[0] if len(qids) == 1 and isinstance(qids[0], str) and _QID.match(qids[0]) else None

    async def sections(self, page: str) -> tuple[str, list[tuple[str, str]]] | None:
        """(the page's title after redirects, [(section index, heading)]); None for a missing page."""
        data = await self._get(WIKI_API, {"action": "parse", "page": page, "prop": "tocdata", "redirects": "1"})
        parsed = data.get("parse")
        if not isinstance(parsed, dict):
            return None
        title = str(parsed.get("title") or page)
        out: list[tuple[str, str]] = []
        for s in (parsed.get("tocdata") or {}).get("sections") or []:
            if not isinstance(s, dict):
                continue
            index = str(s.get("index") or "")
            if index.isdigit():  # "T-1" is a transcluded template's section: not readable by index
                out.append((index, str(s.get("line") or "")))
        return title, out

    async def section_html(self, page: str, index: str) -> str:
        data = await self._get(
            WIKI_API,
            {
                "action": "parse",
                "page": page,
                "prop": "text",
                "section": index,
                "disableeditsection": "1",
                "disablelimitreport": "1",
                "redirects": "1",
            },
        )
        text = (data.get("parse") or {}).get("text")
        return text if isinstance(text, str) else ""

    async def plot(self, page: str | None) -> WikiText | None:
        """An article's plot section as paragraphs; None when the article has none."""
        if not page:
            return None
        found = await self.sections(page)
        if found is None:
            return None
        title, sections = found
        for index, line in sections:
            heading = heading_text(line)
            if heading in PLOT_HEADINGS:
                paragraphs = html_paragraphs(await self.section_html(title, index))
                if paragraphs:
                    return WikiText(paragraphs, title, article_url(title, clean_text(_TAG.sub("", line))))
                return None
        return None

    async def episode_summary(self, show: str, season: int, episode: int, name: str | None) -> EpisodeHit | None:
        """The row of this episode in its season's episode table (see the module notes)."""
        base = re.sub(r"\s*\([^)]*\)$", "", show).strip() or show
        queue = [f"{show} season {season}", f"{show} series {season}", f"List of {base} episodes", show]
        if base != show:  # "Attack on Titan season 1" for "Attack on Titan (TV series)"
            queue.insert(1, f"{base} season {season}")
        seen: set[str] = set()
        linked: EpisodeHit | None = None
        fetched = 0
        while queue and fetched < MAX_PAGES:
            page = queue.pop(0)
            if page.lower() in seen:
                continue
            seen.add(page.lower())
            fetched += 1
            found = await self.sections(page)
            if found is None:
                continue
            title, sections = found
            if title.lower() != page.lower():
                if title.lower() in seen:
                    continue
                seen.add(title.lower())
            pick = next(((i, line) for i, line in sections if season_heading(line, season)), None)
            if pick is None:
                specific = re.search(rf"\b(season|series) {season}\b", title.lower()) is not None
                single = season == 1 and not any(any_season_heading(line) for _, line in sections)
                if specific or single:
                    pick = next(((i, line) for i, line in sections if heading_text(line) in EPISODE_HEADINGS), None)
            if pick is None:
                continue
            markup = await self.section_html(title, pick[0])
            row = match_episode(episode_rows(markup), episode, name)
            if row is not None and row.summary:
                return EpisodeHit(row, title, clean_text(_TAG.sub("", pick[1])))
            if row is not None and row.link and linked is None:
                # The row links the episode's article but has no summary: kept, in case no page has one.
                linked = EpisodeHit(row, title, clean_text(_TAG.sub("", pick[1])))
            # A list article's season section often leaves the summaries to the season's own article.
            queue[:0] = [link for link in main_articles(markup) if link.lower() not in seen]
        return linked
