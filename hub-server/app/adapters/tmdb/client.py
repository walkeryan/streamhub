"""TMDB adapter (implements the MetadataProvider port).

- search/multi, movie|tv details (append images, credits, external_ids)
- watch/providers per region (JustWatch data)
- trending/all/week for the hero when the user has no sources
- find/{imdb_id}
- movie|tv recommendations ("More like this" on a title page), videos and reviews
- person details with combined credits (the person page)
- one episode with its external_ids (the recap's Wikidata id) and a title's external_ids
- responses cached in the SQLite cache table with TTL; 429 handled with backoff
"""

from __future__ import annotations

import logging
from collections.abc import Awaitable, Callable
from datetime import UTC, date, datetime, timedelta
from typing import Any

import httpx

from app.domain.entities import MetaTitle, ProviderOffer
from app.domain.ports import AdapterContext
from app.domain.release import release_date, release_year
from app.infra.http import request_with_retry
from app.services.classification import tmdb_age_evidence

log = logging.getLogger(__name__)

API = "https://api.themoviedb.org/3"
IMG = "https://image.tmdb.org/t/p"
TMDB_ATTRIBUTION = "This product uses the TMDB API but is not endorsed or certified by TMDB."
JUSTWATCH_ATTRIBUTION = "Availability data by JustWatch"

TTL_DETAILS = 3 * 24 * 3600
TTL_SEARCH = 6 * 3600
TTL_PROVIDERS = 24 * 3600
TTL_TRENDING = 6 * 3600


def image_url(path: str | None, size: str = "w500") -> str | None:
    """A TMDB image at one of TMDB's published widths: ``{IMG}/{size}{path}``.

    Clients offer the same path at TMDB's other widths so the browser fetches what a tile needs
    (``web-app/src/lib/art.ts``): keep the ``/t/p/{size}/{file}`` shape. A whole URL is kept as it is.
    """
    if not path:
        return None
    if path.startswith("http"):
        return path
    return f"{IMG}/{size}{path}"


KNOWN_FOR_LIMIT = 10
VIDEO_ORDER = {t: i for i, t in enumerate(("Trailer", "Teaser", "Clip", "Featurette", "Behind the Scenes", "Bloopers"))}
EXCERPT_CHARS = 400
REVIEW_MAX_CHARS = 10_000


def excerpt(text: str, limit: int = EXCERPT_CHARS) -> str:
    """The start of a review, cut at a word and marked with an ellipsis when cut."""
    flat = " ".join(text.split())
    if len(flat) <= limit:
        return flat
    cut = flat[:limit].rsplit(" ", 1)[0] or flat[:limit]
    return cut.rstrip(",.;:!?- ") + "…"


def person_id(tmdb_person: Any) -> str | None:
    """The hub id of a TMDB person (``tmdb:person:31``); ``None`` for anything but a positive integer."""
    if isinstance(tmdb_person, bool) or not isinstance(tmdb_person, int) or tmdb_person <= 0:
        return None
    return f"tmdb:person:{tmdb_person}"


# The crew a title page names, in the order it names them. TMDB files writers under several jobs.
CREW_JOBS = {
    "Director": "Directing",
    "Creator": "Writing",
    "Screenplay": "Writing",
    "Writer": "Writing",
    "Teleplay": "Writing",
    "Story": "Writing",
    "Novel": "Writing",
    "Characters": "Writing",
}
CREW_LIMIT = 12


def _crew(d: dict[str, Any]) -> list[dict[str, Any]]:
    """Directors, then a series' creators, then writers: one entry per person and job, at most ``CREW_LIMIT``."""
    rows: list[dict[str, Any]] = []
    for c in d.get("created_by") or []:
        if isinstance(c, dict):
            rows.append({**c, "job": "Creator"})
    rows += [c for c in (d.get("credits") or {}).get("crew") or [] if isinstance(c, dict)]
    order = list(CREW_JOBS)
    seen: set[tuple[Any, str]] = set()
    out: list[dict[str, Any]] = []
    for c in sorted(
        (c for c in rows if c.get("job") in CREW_JOBS and c.get("name")), key=lambda c: order.index(c["job"])
    ):
        key = (c.get("id") or c["name"], c["job"])
        if key in seen:
            continue
        seen.add(key)
        out.append(
            {
                "id": person_id(c.get("id")),
                "name": c["name"],
                "job": c["job"],
                "department": CREW_JOBS[c["job"]],
                "photo": image_url(c.get("profile_path"), "w185"),
            }
        )
    return out[:CREW_LIMIT]


def _studios(d: dict[str, Any]) -> list[dict[str, Any]]:
    """The production companies of a details response, in TMDB's order."""
    out = []
    for c in d.get("production_companies") or []:
        if isinstance(c, dict) and isinstance(c.get("id"), int) and c.get("name"):
            out.append(
                {
                    "id": f"tmdb:company:{c['id']}",
                    "tmdb_id": c["id"],
                    "name": c["name"],
                    "logo": image_url(c.get("logo_path"), "w185"),
                }
            )
    return out[:6]


def to_meta(d: dict[str, Any], media_type: str | None = None) -> MetaTitle | None:
    mt = media_type or d.get("media_type")
    if mt not in ("movie", "tv"):
        return None
    title = d.get("title") or d.get("name") or d.get("original_title") or d.get("original_name") or ""
    genres = [g["name"] for g in d.get("genres") or [] if isinstance(g, dict) and g.get("name")]
    runtime = d.get("runtime")
    if not runtime and d.get("episode_run_time"):
        runtime = (d.get("episode_run_time") or [None])[0]
    ext = d.get("external_ids") or {}
    cast = []
    for c in ((d.get("credits") or {}).get("cast") or [])[:20]:
        member: dict[str, Any] = {
            "name": c.get("name") or "",
            "character": c.get("character") or "",
            "photo": image_url(c.get("profile_path"), "w185"),
        }
        if pid := person_id(c.get("id")):
            member["id"] = pid
        cast.append(member)
    logo = None
    logos = (d.get("images") or {}).get("logos") or []
    if logos:
        en = [x for x in logos if x.get("iso_639_1") in ("en", None)] or logos
        logo = image_url(en[0].get("file_path"), "w500")
    return MetaTitle(
        tmdb_id=int(d["id"]),
        media_type=mt,
        title=title,
        year=release_year(d.get("release_date") or d.get("first_air_date")),
        release_date=release_date(d.get("release_date") or d.get("first_air_date")),
        overview=d.get("overview") or None,
        poster=image_url(d.get("poster_path"), "w342"),
        backdrop=image_url(d.get("backdrop_path"), "w1280"),
        rating=d.get("vote_average"),
        age_evidence=tmdb_age_evidence(d, mt),
        genres=genres,
        runtime_min=runtime,
        imdb_id=ext.get("imdb_id") or d.get("imdb_id"),
        tvdb_id=ext.get("tvdb_id") if isinstance(ext.get("tvdb_id"), int) and ext["tvdb_id"] > 0 else None,
        cast=cast,
        crew=_crew(d),
        studios=_studios(d),
        logo=logo,
        popularity=float(d.get("popularity") or 0.0),
        season_numbers=sorted(
            {
                n
                for x in d.get("seasons") or []
                if isinstance(x, dict) and isinstance(n := x.get("season_number"), int) and n > 0
            }
        ),
    )


def _meta_to_json(m: MetaTitle) -> dict[str, Any]:
    from dataclasses import asdict

    return asdict(m)


def _meta_from_json(d: dict[str, Any]) -> MetaTitle:
    return MetaTitle(**d)


class TmdbClient:
    def __init__(
        self,
        ctx: AdapterContext,
        key_getter: Callable[[], str | None],
        evidence_writer: Callable[[str, dict[str, Any]], Awaitable[None]] | None = None,
        release_writer: Callable[[str, int, str | None], Awaitable[None]] | None = None,
    ) -> None:
        self._ctx = ctx
        self._key_getter = key_getter
        self._evidence_writer = evidence_writer
        self._release_writer = release_writer

    @property
    def enabled(self) -> bool:
        return bool(self._key_getter())

    def image_url(self, path: str | None, size: str = "w500") -> str | None:
        return image_url(path, size)

    async def _get(self, path: str, ttl: int, **params: Any) -> dict[str, Any] | None:
        key = self._key_getter()
        if not key:
            return None
        cache_key = "tmdb:" + path + "?" + "&".join(f"{k}={v}" for k, v in sorted(params.items()))
        cached = await self._ctx.cache.get(cache_key)
        if isinstance(cached, dict):
            return cached
        headers: dict[str, str] = {"Accept": "application/json"}
        q = dict(params)
        if len(key) > 40:  # v4 read access token
            headers["Authorization"] = f"Bearer {key}"
        else:
            q["api_key"] = key
        try:
            async with self._ctx.http_factory(timeout=15.0, headers=headers) as client:
                resp = await request_with_retry(client, "GET", f"{API}{path}", params=q, retries=4)
        except httpx.HTTPError as exc:
            log.warning("tmdb request failed", extra={"path": path, "err": type(exc).__name__})
            return None
        if resp.status_code == 404:
            await self._ctx.cache.set(cache_key, {}, ttl)
            return {}
        if resp.status_code >= 400:
            log.warning("tmdb error", extra={"path": path, "status": resp.status_code})
            return None
        data = resp.json()
        if isinstance(data, dict):
            data["_streamhub_retrieved_at"] = datetime.now(UTC).isoformat()
            # Record the canonical day on a fresh detail response, never one write per cache hit.
            if self._release_writer and "append_to_response" in params:
                parts = path.strip("/").split("/")
                if (
                    len(parts) == 2
                    and parts[0] in ("movie", "tv")
                    and parts[1].isdigit()
                    and data.get("id") == int(parts[1])
                ):
                    field = "release_date" if parts[0] == "movie" else "first_air_date"
                    day = release_date(data.get(field))
                    # A confirmed withdrawal (for example a postponed premiere) also updates the index.
                    if day or (field in data and data[field] in ("", None)):
                        await self._release_writer(parts[0], int(parts[1]), day)
            await self._ctx.cache.set(cache_key, data, ttl)
            return data
        return None

    async def search(self, query: str, limit: int = 20) -> list[MetaTitle]:
        data = await self._get("/search/multi", TTL_SEARCH, query=query, include_adult="false")
        if data is None:
            raise RuntimeError("Metadata search unavailable")
        out: list[MetaTitle] = []
        for r in data.get("results") or []:
            m = to_meta(r)
            if m:
                out.append(m)
            if len(out) >= limit:
                break
        return out

    async def search_actors(self, query: str) -> list[dict[str, str]]:
        data = await self._get("/search/person", TTL_SEARCH, query=query, include_adult="false")
        if data is None:
            raise RuntimeError("Actor search unavailable")
        return [
            {"id": str(row["id"]), "name": row["name"]}
            for row in data.get("results", [])
            if row.get("known_for_department") == "Acting"
            and not row.get("adult")
            and row.get("id")
            and row.get("name")
        ][:12]

    async def actor_filmography(self, actor: int) -> dict[str, Any] | None:
        person = await self._get(f"/person/{actor}", TTL_SEARCH, append_to_response="combined_credits")
        if not person or person.get("adult") or not person.get("name"):
            return None
        credits: dict[str, dict[str, Any]] = {}
        for row in (person.get("combined_credits") or {}).get("cast") or []:
            kind, tid = row.get("media_type"), row.get("id")
            if kind not in ("movie", "tv") or not isinstance(tid, int) or tid <= 0 or row.get("adult"):
                continue
            title = row.get("title") or row.get("name")
            if not isinstance(title, str) or not title.strip():
                continue
            key = f"tmdb:{kind}:{tid}"
            item = credits.setdefault(
                key,
                {
                    "id": key,
                    "title": title,
                    "kind": kind,
                    "year": release_year(row.get("release_date") or row.get("first_air_date")),
                    "poster": image_url(row.get("poster_path"), "w185"),
                    "roles": [],
                },
            )
            role = row.get("character")
            if isinstance(role, str) and role.strip() and role.strip() not in item["roles"]:
                item["roles"].append(role.strip())
        # Known-for titles are supplied by person search. Verify the person id; names are not unique.
        found = await self._get("/search/person", TTL_SEARCH, query=person["name"], include_adult="false")
        match: dict[str, Any] = next(
            (r for r in (found or {}).get("results", []) if r.get("id") == actor and not r.get("adult")), {}
        )
        known = [f"tmdb:{r.get('media_type')}:{r.get('id')}" for r in match.get("known_for", []) if not r.get("adult")]
        return {
            "name": person["name"],
            "photo": image_url(person.get("profile_path"), "w185"),
            "known_for": [credits[key] for key in dict.fromkeys(known) if key in credits],
            "credits": sorted(credits.values(), key=lambda c: (-(c["year"] or 0), c["title"].casefold(), c["id"])),
        }

    async def person(self, person: int) -> dict[str, Any] | None:
        """A person's biography and every credit, acting and crew, one entry per title.

        Shares its cached answer with ``actor_filmography`` (the same request). ``None`` for an
        unknown or adult person. Each credit has the characters played (``roles``), the crew jobs
        held (``jobs``) and the departments of both (``departments``: Acting, Directing, Writing...).
        """
        data = await self._get(f"/person/{person}", TTL_SEARCH, append_to_response="combined_credits")
        if not data or data.get("adult") or not data.get("name"):
            return None
        combined = data.get("combined_credits") or {}
        credits: dict[str, dict[str, Any]] = {}
        for side in ("cast", "crew"):
            for row in combined.get(side) or []:
                if not isinstance(row, dict):
                    continue
                kind, tid = row.get("media_type"), row.get("id")
                if kind not in ("movie", "tv") or not isinstance(tid, int) or tid <= 0 or row.get("adult"):
                    continue
                title = row.get("title") or row.get("name")
                if not isinstance(title, str) or not title.strip():
                    continue
                key = f"tmdb:{kind}:{tid}"
                day = release_date(row.get("release_date") or row.get("first_air_date"))
                item = credits.setdefault(
                    key,
                    {
                        "id": key,
                        "tmdb_id": tid,
                        "title": title,
                        "kind": kind,
                        "year": release_year(day),
                        "release_date": day,
                        "poster": image_url(row.get("poster_path"), "w342"),
                        "backdrop": image_url(row.get("backdrop_path"), "w780"),
                        "rating": row.get("vote_average") or None,
                        "popularity": float(row.get("popularity") or 0.0),
                        "vote_count": int(row.get("vote_count") or 0),
                        "roles": [],
                        "jobs": [],
                        "departments": [],
                        "episode_count": None,
                    },
                )
                value: Any
                dept: Any
                if side == "cast":
                    value, field, dept = row.get("character"), "roles", "Acting"
                else:
                    value, field, dept = row.get("job"), "jobs", row.get("department")
                if isinstance(value, str) and value.strip() and value.strip() not in item[field]:
                    item[field].append(value.strip())
                if isinstance(dept, str) and dept and dept not in item["departments"]:
                    item["departments"].append(dept)
                episodes = row.get("episode_count")
                if isinstance(episodes, int) and episodes > (item["episode_count"] or 0):
                    item["episode_count"] = episodes
        department = data.get("known_for_department") or None
        # TMDB's own "Known for": the person's most voted titles in their main department.
        main = [c for c in credits.values() if not department or department in c["departments"]] or list(
            credits.values()
        )
        known = sorted(main, key=lambda c: (-c["vote_count"], -c["popularity"], c["id"]))[:KNOWN_FOR_LIMIT]
        return {
            "id": person_id(person),
            "tmdb_id": person,
            "name": data["name"],
            "photo": image_url(data.get("profile_path"), "h632"),
            "known_for_department": department,
            "birthday": release_date(data.get("birthday")),
            "deathday": release_date(data.get("deathday")),
            "place_of_birth": data.get("place_of_birth") or None,
            "biography": data.get("biography") or None,
            "imdb_id": data.get("imdb_id") or None,
            "known_for": [c["id"] for c in known],
            "credits": sorted(
                credits.values(),
                key=lambda c: (c["release_date"] is not None, c["release_date"] or "", c["popularity"]),
                reverse=True,
            ),
        }

    async def actor_titles(self, actor: int, media_type: str, page: int) -> tuple[list[MetaTitle], int]:
        data = await self._get(f"/person/{actor}/{media_type}_credits", TTL_SEARCH)
        if data is None:
            raise RuntimeError("Credits unavailable")
        titles = {}
        for row in data.get("cast", []):
            if not row.get("adult") and (meta := to_meta(row, media_type)):
                titles[meta.tmdb_id] = meta
        ranked = sorted(titles.values(), key=lambda m: (-m.popularity, m.title, m.tmdb_id))
        return ranked[(page - 1) * 20 : page * 20], len(ranked)

    async def discover(
        self,
        media_type: str,
        page: int = 1,
        sort: str = "popular",
        year: int | None = None,
        *,
        providers: list[int] | None = None,
        region: str = "US",
        company: int | None = None,
    ) -> tuple[list[MetaTitle], int]:
        if media_type not in ("movie", "tv") or sort not in ("popular", "rating", "newest"):
            raise ValueError("Unsupported discovery type or sort")
        date_field = "primary_release_date" if media_type == "movie" else "first_air_date"
        order = {"popular": "popularity.desc", "rating": "vote_average.desc", "newest": f"{date_field}.desc"}[sort]
        params: dict[str, Any] = {"page": page, "sort_by": order, "include_adult": "false"}
        if providers:
            params.update(with_watch_providers="|".join(map(str, providers)), watch_region=region)
        if company:
            params["with_companies"] = company
        if sort == "rating":
            params["vote_count.gte"] = 100
        if sort == "newest":
            params[f"{date_field}.lte"] = datetime.now(UTC).date().isoformat()
        if year is not None:
            params["primary_release_year" if media_type == "movie" else "first_air_date_year"] = year
        data = await self._get(f"/discover/{media_type}", TTL_TRENDING, **params)
        if data is None:
            raise RuntimeError("Metadata discovery unavailable")
        metas = [meta for row in data.get("results", []) if (meta := to_meta(row, media_type))]
        return metas[:20], max(0, int(data.get("total_results") or 0))

    async def _record_age_evidence(self, subject: str, evidence: dict[str, Any]) -> None:
        if self._evidence_writer is None:
            return
        try:
            await self._evidence_writer(subject, evidence)
        except Exception as exc:
            # Evidence ingestion must not turn an otherwise working metadata or
            # playback request into an outage. Missing durable evidence is unknown.
            log.warning("classification persistence unavailable", extra={"error_type": type(exc).__name__})

    async def _details_raw(self, media_type: str, tmdb_id: int) -> dict[str, Any] | None:
        return await self._get(
            f"/{media_type}/{tmdb_id}",
            TTL_DETAILS,
            append_to_response="images,credits,external_ids,"
            + ("release_dates" if media_type == "movie" else "content_ratings"),
            include_image_language="en,null",
        )

    async def details(self, media_type: str, tmdb_id: int) -> MetaTitle | None:
        if media_type not in ("movie", "tv"):
            return None
        data = await self._details_raw(media_type, tmdb_id)
        if not data:
            if self._evidence_writer:
                evidence = tmdb_age_evidence({"id": tmdb_id}, media_type)
                evidence["reason"] = "fetch_unavailable"
                await self._record_age_evidence(f"tmdb:{media_type}:{tmdb_id}", evidence)
            return None
        meta = to_meta(data, media_type)
        if meta and meta.tmdb_id == tmdb_id and self._evidence_writer:
            await self._record_age_evidence(f"tmdb:{media_type}:{tmdb_id}", meta.age_evidence)
        return meta

    async def trailer_key(self, media_type: str, tmdb_id: int) -> str | None:
        if media_type not in ("movie", "tv"):
            return None
        data = await self._get(f"/{media_type}/{tmdb_id}/videos", TTL_DETAILS)
        vids = [
            v
            for v in (data or {}).get("results") or []
            if isinstance(v, dict) and v.get("type") == "Trailer" and v.get("site") == "YouTube" and v.get("key")
        ]
        if not vids:
            return None
        vids.sort(key=lambda v: (not v.get("official"), (v.get("iso_639_1") or "") != "en"))
        return str(vids[0]["key"])

    async def videos(self, media_type: str, tmdb_id: int) -> list[dict[str, Any]]:
        """Trailers, teasers, clips, featurettes and behind-the-scenes videos, the best first.

        Shares its cached answer with ``trailer_key``. Trailers lead, then teasers, clips,
        featurettes, behind the scenes and bloopers; official videos before fan uploads, then the
        newest. A YouTube video carries its thumbnail and watch page.
        """
        if media_type not in ("movie", "tv"):
            return []
        data = await self._get(f"/{media_type}/{tmdb_id}/videos", TTL_DETAILS)
        out: list[dict[str, Any]] = []
        for v in (data or {}).get("results") or []:
            if not isinstance(v, dict) or not v.get("key") or not v.get("name"):
                continue
            site, key = str(v.get("site") or ""), str(v["key"])
            if site == "YouTube":
                thumb, url = f"https://i.ytimg.com/vi/{key}/hqdefault.jpg", f"https://www.youtube.com/watch?v={key}"
            elif site == "Vimeo":
                thumb, url = None, f"https://vimeo.com/{key}"
            else:
                continue
            out.append(
                {
                    "id": str(v.get("id") or key),
                    "name": str(v["name"]),
                    "type": str(v.get("type") or "Clip"),
                    "site": site,
                    "key": key,
                    "official": bool(v.get("official")),
                    "language": v.get("iso_639_1") or None,
                    "published_at": v.get("published_at") or None,
                    "thumbnail": thumb,
                    "url": url,
                }
            )
        out.sort(key=lambda v: v["published_at"] or "", reverse=True)
        out.sort(key=lambda v: (VIDEO_ORDER.get(v["type"], len(VIDEO_ORDER)), not v["official"]))
        return out

    async def reviews(self, media_type: str, tmdb_id: int) -> list[dict[str, Any]]:
        """TMDB's user reviews of a title (its first page), the newest first."""
        if media_type not in ("movie", "tv"):
            return []
        data = await self._get(f"/{media_type}/{tmdb_id}/reviews", TTL_DETAILS, page=1)
        out: list[dict[str, Any]] = []
        for r in (data or {}).get("results") or []:
            if not isinstance(r, dict) or not isinstance(r.get("content"), str) or not r["content"].strip():
                continue
            raw_details = r.get("author_details")
            details: dict[str, Any] = raw_details if isinstance(raw_details, dict) else {}
            avatar = details.get("avatar_path")
            # An old avatar is a whole URL behind a slash ("/https://www.gravatar.com/...").
            if isinstance(avatar, str) and avatar.startswith("/http"):
                avatar = avatar[1:]
            rating = details.get("rating")
            content = r["content"].strip()
            out.append(
                {
                    "id": str(r.get("id") or len(out)),
                    "author": str(details.get("name") or r.get("author") or details.get("username") or "TMDB user"),
                    "username": details.get("username") or None,
                    "avatar": image_url(avatar, "w185") if isinstance(avatar, str) else None,
                    "rating": float(rating)
                    if isinstance(rating, int | float) and not isinstance(rating, bool)
                    else None,
                    "created_at": r.get("created_at") or None,
                    "updated_at": r.get("updated_at") or None,
                    "excerpt": excerpt(content),
                    "content": content[:REVIEW_MAX_CHARS],
                    "url": r.get("url") or None,
                }
            )
        out.sort(key=lambda r: r["created_at"] or "", reverse=True)
        return out

    async def recommendations(self, media_type: str, tmdb_id: int, limit: int = 20) -> list[MetaTitle]:
        """TMDB's "more like this" for one title, cached like the details. Adult results are dropped here."""
        if media_type not in ("movie", "tv"):
            return []
        data = await self._get(f"/{media_type}/{tmdb_id}/recommendations", TTL_DETAILS, page=1)
        out: list[MetaTitle] = []
        for row in (data or {}).get("results") or []:
            if not isinstance(row, dict) or row.get("adult"):
                continue
            meta = to_meta(row, row.get("media_type") or media_type)
            if meta is not None and meta.media_type == media_type and meta.tmdb_id != tmdb_id:
                out.append(meta)
            if len(out) >= limit:
                break
        return out

    async def upcoming_episodes(self, tmdb_id: int, today: date) -> list[dict[str, Any]]:
        detail = await self._get(f"/tv/{tmdb_id}", TTL_TRENDING)
        next_ep = (detail or {}).get("next_episode_to_air") or {}
        if not next_ep.get("air_date"):
            return []
        end = (today + timedelta(days=7)).isoformat()
        if not today.isoformat() <= next_ep["air_date"] < end:
            return []
        season = next_ep.get("season_number")
        data = await self.season(tmdb_id, season) if isinstance(season, int) else None
        candidates = [next_ep, *((data or {}).get("episodes") or [])]
        return list(
            {
                (e.get("season_number"), e.get("episode_number")): e
                for e in candidates
                if isinstance(e, dict) and today.isoformat() <= str(e.get("air_date") or "") < end
            }.values()
        )

    async def external_ids(self, media_type: str, tmdb_id: int) -> dict[str, Any]:
        """A film's or series' ids elsewhere (``imdb_id``, ``wikidata_id``…), from the cached details answer."""
        if media_type not in ("movie", "tv"):
            return {}
        data = await self._details_raw(media_type, tmdb_id)
        ext = (data or {}).get("external_ids")
        return ext if isinstance(ext, dict) else {}

    async def episode(self, tmdb_id: int, season: int, episode: int) -> dict[str, Any] | None:
        """One episode of a series (name, overview, air date) with its ``external_ids``."""
        return await self._get(
            f"/tv/{tmdb_id}/season/{season}/episode/{episode}", TTL_DETAILS, append_to_response="external_ids"
        )

    async def season(self, tmdb_id: int, season: int) -> dict[str, Any] | None:
        return await self._get(f"/tv/{tmdb_id}/season/{season}", TTL_DETAILS)

    async def watch_providers(self, media_type: str, tmdb_id: int, region: str) -> list[ProviderOffer]:
        data = await self._get(f"/{media_type}/{tmdb_id}/watch/providers", TTL_PROVIDERS)
        reg = ((data or {}).get("results") or {}).get(region.upper()) or {}
        out: list[ProviderOffer] = []
        for kind in ("flatrate", "free", "ads", "rent", "buy"):
            for p in reg.get(kind) or []:
                out.append(
                    ProviderOffer(
                        provider_id=int(p["provider_id"]),
                        provider_name=p.get("provider_name") or "",
                        kind=kind,
                        logo_path=image_url(p.get("logo_path"), "w92"),
                    )
                )
        return out

    async def trending(self, limit: int = 20) -> list[MetaTitle]:
        data = await self._get("/trending/all/week", TTL_TRENDING)
        out = [m for r in (data or {}).get("results") or [] if (m := to_meta(r))]
        return out[:limit]

    async def find_by_imdb(self, imdb_id: str) -> MetaTitle | None:
        data = await self._get(f"/find/{imdb_id}", TTL_DETAILS, external_source="imdb_id")
        if not data:
            return None
        for key, mt in (("movie_results", "movie"), ("tv_results", "tv")):
            for r in data.get(key) or []:
                m = to_meta(r, mt)
                if m:
                    return m
        return None
