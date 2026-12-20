"""Plex adapter.

- PIN link flow: POST https://clients.plex.tv/api/v2/pins, poll /pins/{id}
- server discovery via https://clients.plex.tv/api/v2/resources (prefer local connections)
- library: /library/sections, /library/sections/{id}/all, /hubs/search, /library/metadata/{id}[/children]
- direct play: server_url + part.key + ?X-Plex-Token=…
- progress → /:/timeline, continue watching via /hubs/continueWatching (fallback /library/onDeck)
- TMDB/IMDb matching from Guid entries (tmdb://, imdb://)
"""

from __future__ import annotations

import json
import logging
from datetime import UTC, date, datetime
from typing import Any
from urllib.parse import urlencode

import httpx

from app.adapters.plex.guide import GuideSnapshot, read_guide
from app.domain.entities import (
    CatalogItem,
    MediaKind,
    PlaybackChapter,
    PlaybackExtras,
    PlaybackMarker,
    SourceDraft,
    SourceRef,
    SourceType,
    StreamTarget,
    TestResult,
    WatchState,
)
from app.domain.ports import AdapterContext, CatalogSink
from app.infra.http import json_body, request_with_retry
from app.services.audio_selection import provider_audio_extra
from app.services.video_quality import plex_av, plex_av_streams

log = logging.getLogger(__name__)

PLEX_TV = "https://clients.plex.tv"
PLEX_LINK = "https://plex.tv/link"
PAGE = 200
_KIND = {"movie": MediaKind.MOVIE, "show": MediaKind.SHOW, "season": MediaKind.SEASON, "episode": MediaKind.EPISODE}
_MIME = {
    "mp4": "video/mp4",
    "mkv": "video/x-matroska",
    "ts": "video/mp2t",
    "mpegts": "video/mp2t",
    "avi": "video/x-msvideo",
    "mov": "video/mp4",
    "m4v": "video/mp4",
    "webm": "video/webm",
}


def plex_headers(client_id: str, product: str, token: str | None = None) -> dict[str, str]:
    h = {
        "Accept": "application/json",
        "X-Plex-Client-Identifier": client_id,
        "X-Plex-Product": product,
        "X-Plex-Version": "1.0",
        "X-Plex-Platform": "Web",
        "X-Plex-Device-Name": product,
    }
    if token:
        h["X-Plex-Token"] = token
    return h


def parse_guids(meta: dict[str, Any]) -> tuple[int | None, str | None]:
    tmdb: int | None = None
    imdb: str | None = None
    guids = meta.get("Guid") or []
    for g in guids if isinstance(guids, list) else []:
        gid = str(g.get("id") or "")
        if gid.startswith("tmdb://"):
            try:
                tmdb = int(gid[7:])
            except ValueError:
                pass
        elif gid.startswith("imdb://"):
            imdb = gid[7:]
    legacy = str(meta.get("guid") or "")
    if tmdb is None and "themoviedb://" in legacy:
        try:
            tmdb = int(legacy.split("themoviedb://", 1)[1].split("?")[0].split("/")[0])
        except ValueError:
            pass
    if imdb is None and "imdb://" in legacy:
        imdb = legacy.split("imdb://", 1)[1].split("?")[0]
    return tmdb, imdb


def plex_markers(meta: dict[str, Any]) -> list[PlaybackMarker]:
    """Intro and credits ``Marker`` entries of one item, in time order. Anything malformed is left out."""
    out: list[PlaybackMarker] = []
    for m in meta.get("Marker") or []:
        if not isinstance(m, dict) or m.get("type") not in ("intro", "credits"):
            continue
        start, end = m.get("startTimeOffset"), m.get("endTimeOffset")
        if isinstance(start, bool) or isinstance(end, bool) or not isinstance(start, int) or not isinstance(end, int):
            continue
        if 0 <= start < end:
            out.append(PlaybackMarker(type=str(m["type"]), start_ms=start, end_ms=end))
    out.sort(key=lambda m: m.start_ms)
    return out


def plex_chapters(meta: dict[str, Any], server: str) -> list[PlaybackChapter]:
    """``Chapter`` entries of one item (asked for with ``includeChapters=1``), in time order.

    A chapter image is only kept when it is a path on this server (fetched through the hub with the
    token); anything malformed is left out. A missing end is left for the next chapter's start.
    """
    out: list[PlaybackChapter] = []
    for c in meta.get("Chapter") or []:
        if not isinstance(c, dict):
            continue
        start, end = c.get("startTimeOffset"), c.get("endTimeOffset")
        if isinstance(start, bool) or not isinstance(start, int) or start < 0:
            continue
        if isinstance(end, bool) or not isinstance(end, int) or end <= start:
            end = None
        title = str(c.get("tag") or "").strip()[:120] or None
        thumb = c.get("thumb")
        thumb_url = f"{server}{thumb}" if server and isinstance(thumb, str) and thumb.startswith("/") else None
        out.append(PlaybackChapter(start_ms=start, end_ms=end, title=title, thumb_url=thumb_url))
    out.sort(key=lambda c: c.start_ms)
    return out


def pick_connection(resource: dict[str, Any]) -> str | None:
    conns = [c for c in resource.get("connections") or [] if c.get("uri")]
    if not conns:
        return None
    # prefer local, non-relay; then remote; relay last
    conns.sort(key=lambda c: (bool(c.get("relay")), not bool(c.get("local")), c.get("protocol") != "https"))
    return str(conns[0]["uri"]).rstrip("/")


class PlexLinkFlow:
    """Implements LinkFlowProvider for Plex PIN auth."""

    def __init__(self, ctx: AdapterContext) -> None:
        self._ctx = ctx

    def _h(self, token: str | None = None) -> dict[str, str]:
        return plex_headers(self._ctx.client_id, self._ctx.product, token)

    async def start(self) -> dict[str, Any]:
        async with self._ctx.http_factory(headers=self._h()) as client:
            # A plain PIN, not a "strong" one: plex.tv/link takes only the four-character code,
            # and that page is where a person types it (a strong code is long and is refused there).
            resp = await client.post(f"{PLEX_TV}/api/v2/pins")
            resp.raise_for_status()
            data = resp.json()
        return {"pin_id": int(data["id"]), "code": str(data["code"]).upper(), "link_url": PLEX_LINK}

    async def poll(self, pin_id: int) -> list[SourceDraft] | None:
        async with self._ctx.http_factory(headers=self._h()) as client:
            resp = await client.get(f"{PLEX_TV}/api/v2/pins/{pin_id}")
            resp.raise_for_status()
            token = resp.json().get("authToken")
            if not token:
                return None
            resp = await client.get(
                f"{PLEX_TV}/api/v2/resources",
                params={"includeHttps": 1, "includeRelay": 1},
                headers=self._h(token),
            )
            resp.raise_for_status()
            resources = resp.json()
        drafts: list[SourceDraft] = []
        for r in resources if isinstance(resources, list) else []:
            if "server" not in str(r.get("provides") or ""):
                continue
            url = pick_connection(r)
            if not url:
                continue
            drafts.append(
                SourceDraft(
                    type=SourceType.PLEX,
                    name=str(r.get("name") or "Plex"),
                    config={
                        "server_url": url,
                        "token": r.get("accessToken") or token,
                        "account_token": token,
                        "machine_id": r.get("clientIdentifier"),
                        "connections": [c.get("uri") for c in r.get("connections") or [] if c.get("uri")],
                    },
                )
            )
        return drafts


class PlexSource:
    def __init__(self, ref: SourceRef, config: dict[str, Any], ctx: AdapterContext) -> None:
        self.ref = ref
        self._cfg = config
        self._ctx = ctx
        self.server = str(config.get("server_url") or "").rstrip("/")
        self.token = str(config.get("token") or "")

    def _h(self) -> dict[str, str]:
        return plex_headers(self._ctx.client_id, self._ctx.product, self.token)

    def config_summary(self) -> dict[str, Any]:
        return {"server_url": self.server, "machine_id": self._cfg.get("machine_id"), "linked": bool(self.token)}

    def secrets(self) -> list[str]:
        return [self.token, str(self._cfg.get("account_token") or "")]

    async def _get(self, path: str, **params: Any) -> dict[str, Any]:
        async with self._ctx.http_factory(headers=self._h()) as client:
            resp = await request_with_retry(client, "GET", f"{self.server}{path}", params=params or None)
        if resp.status_code == 401:
            raise PermissionError("plex unauthorized")
        resp.raise_for_status()
        data = await json_body(resp)
        return data.get("MediaContainer") or {} if isinstance(data, dict) else {}

    async def test(self) -> TestResult:
        try:
            mc = await self._get("/identity")
            return TestResult(True, f"Plex server {mc.get('version', '')}".strip())
        except PermissionError:
            return TestResult(False, "Plex token rejected")
        except httpx.HTTPError as exc:
            return TestResult(False, f"Plex unreachable: {type(exc).__name__}")

    async def read_guide(self, day: date) -> GuideSnapshot:
        """Explicit metadata-only reader; not wired into playable-channel sync."""
        if not self.server or not self.token:
            raise PermissionError("A linked Plex server is required for guide metadata")

        async def get(path: str, **params: Any) -> dict[str, Any]:
            # No redirects: an advertised provider cannot forward our token elsewhere.
            async with (
                self._ctx.http_factory(headers=self._h(), timeout=10.0) as client,
                client.stream("GET", self.server + path, params=params or None, follow_redirects=False) as resp,
            ):
                if resp.status_code in (401, 403):
                    raise PermissionError("Plex guide access was not granted")
                resp.raise_for_status()
                body = bytearray()
                async for chunk in resp.aiter_bytes():
                    if len(body) + len(chunk) > 2 * 1024 * 1024:
                        raise ValueError("Plex guide response exceeded the metadata limit")
                    body.extend(chunk)
            data = json.loads(body)
            container = data.get("MediaContainer") if isinstance(data, dict) else None
            if not isinstance(container, dict):
                raise ValueError("Plex guide response has no MediaContainer")
            return container

        return await read_guide(self.ref.id, day, get)

    # ---- mapping
    def _img(self, path: str | None) -> str | None:
        if not path:
            return None
        if path.startswith("http"):
            return path
        # No token in the URL: it is persisted and shown to clients. The API serves it through the
        # signed image proxy, which asks image_headers() for auth.
        return f"{self.server}{path}"

    def map_meta(self, m: dict[str, Any]) -> CatalogItem | None:
        kind = _KIND.get(str(m.get("type")))
        rk = m.get("ratingKey")
        if kind is None or rk is None:
            return None
        tmdb, imdb = parse_guids(m)
        added = m.get("addedAt")
        parent = None
        if kind == MediaKind.SEASON or kind == MediaKind.EPISODE:
            parent = m.get("parentRatingKey")
        part_key = None
        part_available: bool | None = None
        original_date = None
        try:
            original_date = date.fromisoformat(str(m.get("originallyAvailableAt"))).isoformat()
        except ValueError:
            pass
        audio_extra: dict[str, Any] = {}
        container = None
        av: dict[str, Any] = {}
        av_streams: dict[str, Any] | None = None
        for media in m.get("Media") or []:
            for part in media.get("Part") or []:
                part_key = part.get("key")
                # The picture and sound of the file that plays (see app/services/video_quality.py). The
                # listing describes the media; only a detail request lists its streams (HDR, Atmos).
                av = plex_av(media)
                streams = part.get("Stream") or []
                av_streams = plex_av_streams(media, streams) if streams else None
                if any(part.get(flag) in (False, 0, "0", "false") for flag in ("exists", "accessible")):
                    part_available = False
                audio_extra = provider_audio_extra(
                    [
                        stream
                        for stream in part.get("Stream") or []
                        if isinstance(stream, dict) and str(stream.get("streamType")) == "2"
                    ]
                )
                container = part.get("container") or media.get("container")
                break
            if part_key:
                break
        return CatalogItem(
            ext_id=str(rk),
            kind=kind,
            title=str(m.get("title") or ""),
            year=m.get("year"),
            overview=m.get("summary") or None,
            poster=self._img(
                m.get("thumb") if kind != MediaKind.EPISODE else (m.get("thumb") or m.get("grandparentThumb"))
            ),
            backdrop=self._img(m.get("art")),
            rating=m.get("audienceRating") or m.get("rating"),
            genres=[g.get("tag") for g in m.get("Genre") or [] if g.get("tag")],
            tmdb_id=tmdb,
            imdb_id=imdb,
            parent_ext_id=str(parent) if parent else None,
            season_number=m.get("index") if kind == MediaKind.SEASON else m.get("parentIndex"),
            episode_number=m.get("index") if kind == MediaKind.EPISODE else None,
            duration_ms=m.get("duration"),
            added_at=datetime.fromtimestamp(int(added), UTC) if added else None,
            extra={
                **audio_extra,
                "av": av or None,
                "av_streams": av_streams or None,
                "edition_title": m.get("editionTitle"),
                "part_key": part_key,
                "part_available": part_available,
                "originally_available_at": original_date,
                "container": container,
                "view_offset": m.get("viewOffset"),
                "grandparent_title": m.get("grandparentTitle"),
                "section_id": m.get("librarySectionID"),
            },
        )

    async def sync(self, sink: CatalogSink) -> None:
        sections = (await self._get("/library/sections")).get("Directory") or []
        for sec in sections:
            stype = sec.get("type")
            if stype not in ("movie", "show"):
                continue
            key = sec.get("key")
            start = 0
            while True:
                mc = await self._get(
                    f"/library/sections/{key}/all",
                    **{"X-Plex-Container-Start": start, "X-Plex-Container-Size": PAGE, "includeGuids": 1},
                )
                rows = mc.get("Metadata") or []
                items = [i for i in (self.map_meta(r) for r in rows) if i]
                for i in items:
                    i.group = sec.get("title")
                if items:
                    await sink.add_items(items)
                start += len(rows)
                total = int(mc.get("totalSize") or mc.get("size") or 0)
                if not rows or start >= total:
                    break

    async def item_detail(self, item: CatalogItem) -> CatalogItem:
        mc = await self._get(f"/library/metadata/{item.ext_id}", includeGuids=1)
        rows = mc.get("Metadata") or []
        if rows:
            fresh = self.map_meta(rows[0])
            if fresh:
                fresh.group = item.group
                return fresh
        return item

    async def children(self, item: CatalogItem) -> list[CatalogItem]:
        if item.kind == MediaKind.SHOW:
            mc = await self._get(f"/library/metadata/{item.ext_id}/allLeaves", includeGuids=1)
            eps = [i for i in (self.map_meta(r) for r in mc.get("Metadata") or []) if i]
            smc = await self._get(f"/library/metadata/{item.ext_id}/children")
            seasons = [i for i in (self.map_meta(r) for r in smc.get("Metadata") or []) if i]
            return seasons + eps
        mc = await self._get(f"/library/metadata/{item.ext_id}/children", includeGuids=1)
        return [i for i in (self.map_meta(r) for r in mc.get("Metadata") or []) if i]

    async def search(self, query: str, limit: int = 20) -> list[CatalogItem]:
        mc = await self._get("/hubs/search", query=query, limit=limit, includeGuids=1)
        out: list[CatalogItem] = []
        for hub in mc.get("Hub") or []:
            for m in hub.get("Metadata") or []:
                it = self.map_meta(m)
                if it and it.kind in (MediaKind.MOVIE, MediaKind.SHOW, MediaKind.EPISODE):
                    out.append(it)
        return out[:limit]

    async def continue_watching(self, limit: int = 20) -> list[tuple[CatalogItem, int]]:
        rows: list[dict[str, Any]] = []
        try:
            mc = await self._get("/hubs/continueWatching", count=limit, includeGuids=1)
            for hub in mc.get("Hub") or []:
                rows.extend(hub.get("Metadata") or [])
            rows.extend(mc.get("Metadata") or [])
        except (httpx.HTTPError, PermissionError):
            rows = []
        if not rows:
            try:
                rows = (await self._get("/library/onDeck", includeGuids=1)).get("Metadata") or []
            except (httpx.HTTPError, PermissionError):
                rows = []
        out: list[tuple[CatalogItem, int]] = []
        for r in rows[:limit]:
            it = self.map_meta(r)
            if it:
                out.append((it, int(r.get("viewOffset") or 0)))
        return out

    async def stream_for_item(self, item: CatalogItem) -> StreamTarget:
        part_key = item.extra.get("part_key")
        if not part_key:
            item = await self.item_detail(item)
            part_key = item.extra.get("part_key")
        if not part_key:
            raise LookupError("no playable part")
        url = f"{self.server}{part_key}?{urlencode({'X-Plex-Token': self.token})}"
        container = str(item.extra.get("container") or "mp4")
        return StreamTarget(
            url=url,
            mime=_MIME.get(container, "video/mp4"),
            duration_ms=item.duration_ms,
            resume_position_ms=int(item.extra.get("view_offset") or 0),
            title=item.title,
            subtitle=item.extra.get("grandparent_title"),
            poster=item.poster,
        )

    async def playback_extras(self, item: CatalogItem) -> PlaybackExtras:
        """PlaybackExtrasProvider: the intro and credits markers Plex detected, the file's chapters,
        and its scrub preview index when Plex generated one (``Part.indexes == "sd"``). One metadata
        request."""
        mc = await self._get(f"/library/metadata/{item.ext_id}", includeMarkers=1, includeChapters=1)
        rows = mc.get("Metadata") or []
        meta = rows[0] if rows and isinstance(rows[0], dict) else {}
        return PlaybackExtras(
            markers=plex_markers(meta),
            preview_index_url=self._preview_index(meta),
            chapters=plex_chapters(meta, self.server),
        )

    def _preview_index(self, meta: dict[str, Any]) -> str | None:
        # The part stream_for_item plays: the first one of the first media.
        for media in meta.get("Media") or []:
            for part in media.get("Part") or []:
                if isinstance(part, dict) and part.get("indexes") == "sd" and str(part.get("id") or "").isdigit():
                    return f"{self.server}/library/parts/{part['id']}/indexes/sd"
                return None
        return None

    def image_headers(self, url: str) -> dict[str, str] | None:
        """ImageAuthProvider: headers needed to fetch one of our image URLs (None = not ours)."""
        if not url.startswith(self.server + "/"):
            return None
        return {"X-Plex-Token": self.token, "Accept": "image/*"}

    async def watch_states(self, item: CatalogItem) -> dict[str, WatchState]:
        """WatchStateProvider: where the account behind the token is in this item, or in each episode of it.

        ``viewOffset`` is the resume point and ``lastViewedAt`` when it was set. An item with a
        view count and no offset was watched to the end.
        """
        path = f"/library/metadata/{item.ext_id}"
        if item.kind == MediaKind.SHOW:
            path += "/allLeaves"
        elif item.kind == MediaKind.SEASON:
            path += "/children"
        states: dict[str, WatchState] = {}
        for m in (await self._get(path)).get("Metadata") or []:
            key, seen = m.get("ratingKey"), m.get("lastViewedAt")
            if key is None or not seen:
                continue
            offset = int(m.get("viewOffset") or 0)
            states[str(key)] = WatchState(
                position_ms=offset,
                viewed_at=datetime.fromtimestamp(int(seen), UTC),
                watched=offset == 0 and int(m.get("viewCount") or 0) > 0,
                duration_ms=m.get("duration"),
            )
        return states

    async def report_progress(self, item: CatalogItem, position_ms: int, duration_ms: int | None, state: str) -> None:
        params = {
            "ratingKey": item.ext_id,
            "key": f"/library/metadata/{item.ext_id}",
            "state": state,
            "time": position_ms,
            "duration": duration_ms or item.duration_ms or 0,
            "identifier": "com.plexapp.plugins.library",
        }
        async with self._ctx.http_factory(headers=self._h()) as client:
            await client.get(f"{self.server}/:/timeline", params=params)


def factory(ref: SourceRef, config: dict[str, Any], ctx: AdapterContext) -> PlexSource:
    return PlexSource(ref, config, ctx)
