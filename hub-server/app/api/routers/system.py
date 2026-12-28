"""/themes, /settings, /settings/tmdb_key, /settings/mdblist_key, /settings/fanart_key,
/settings/classification/run, /settings/media_analysis, /system/dashboard, /system/streams/{id}/stop,
/system/users/{id}/streams/stop, /system/messages, /inbox, /app/tv, /connections, /direct/probe,
/health, /ready, /about."""

from __future__ import annotations

import asyncio
import tempfile
from dataclasses import asdict
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Query, Response
from sqlalchemy import text

from app.adapters.fanart.client import FANART_ATTRIBUTION
from app.adapters.mdblist.client import MDBLIST_ATTRIBUTION
from app.adapters.tmdb.client import JUSTWATCH_ATTRIBUTION, TMDB_ATTRIBUTION
from app.api import schemas as S
from app.api.deps import Admin, C, P, limited
from app.infra.settings import APP_VERSION
from app.services.auth import Principal
from app.services.backups import BackupError
from app.services.errors import NotFound, ServiceError
from app.services.tv_release import read_release

router = APIRouter()


@router.get("/themes", response_model=list[S.Theme], tags=["system"])
async def themes(c: C) -> list[dict[str, Any]]:
    return await c.themes.list()


@router.post("/themes", response_model=S.Theme, status_code=201, tags=["system"])
async def create_theme(body: S.Theme, c: C, p: Admin) -> dict[str, Any]:
    return await c.themes.create(p.profile_id, body.model_dump())


async def _settings(c: C, p: Principal, settings: dict[str, Any]) -> dict[str, Any]:
    if not p.can("system.manage"):
        # How the household's network is laid out, and which shelves exist, is the administrator's to know.
        return {
            **settings,
            "home_networks": None,
            "home_public_address": None,
            "home_shelves": None,
            "home_shelves_unknown": None,
            "direct_addresses": None,
            "public_url": None,
        }
    seen = c.public_address.address if settings.get("home_public_address") else None
    return {
        **settings,
        "home_public_address_seen": seen,
        "home_shelves_unknown": await c.catalog.unknown_shelves(settings["home_shelves"]),
    }


@router.get("/settings", response_model=S.Settings, tags=["system"])
async def get_settings(c: C, p: P) -> dict[str, Any]:
    return await _settings(c, p, c.app_settings.public())


@router.patch("/settings", response_model=S.Settings, tags=["system"])
async def patch_settings(body: S.SettingsPatch, c: C, p: Admin) -> dict[str, Any]:
    try:
        settings = await c.app_settings.update(body.model_dump(exclude_unset=True))
    except ValueError as exc:
        raise ServiceError(str(exc)) from exc
    if body.home_public_address:
        # Turned on: look the address up now rather than at the next round, so the answer shows it.
        await c.public_address.refresh()
    return await _settings(c, p, settings)


@router.put("/settings/tmdb_key", status_code=204, tags=["system"])
async def put_tmdb_key(body: S.TmdbKey, c: C, p: Admin) -> Response:
    await c.app_settings.set_tmdb_key(body.api_key)
    return Response(status_code=204)


@router.put("/settings/mdblist_key", status_code=204, tags=["system"])
async def put_mdblist_key(body: S.MdblistKey, c: C, p: Admin) -> Response:
    """The MDBList key behind the title page's ratings; an empty key turns them off."""
    await c.app_settings.set_mdblist_key(body.api_key)
    c.ratings.reset()
    return Response(status_code=204)


@router.put("/settings/fanart_key", status_code=204, tags=["system"])
async def put_fanart_key(body: S.FanartKey, c: C, p: Admin) -> Response:
    """The fanart.tv project key behind the fallback clear logos; an empty key turns them off."""
    await c.app_settings.set_fanart_key(body.api_key)
    return Response(status_code=204)


@router.post("/settings/classification/run", response_model=S.ClassificationRun, tags=["system"])
async def run_classification(c: C, p: Admin) -> dict[str, int]:
    """Run one batch of the rating lookups now instead of waiting for the schedule."""
    return await c.classifier.run_batch()


@router.get("/settings/media_analysis", response_model=S.MediaAnalysisStatus, tags=["system"])
async def media_analysis_status(c: C, p: Admin) -> dict[str, Any]:
    """The background scrub-preview and intro-detection work: what is queued, running, done and failing."""
    return await c.analysis.status()


@router.get("/system/dashboard", response_model=S.AdminDashboard, tags=["system"])
async def dashboard(c: C, p: Admin, response: Response) -> dict[str, Any]:
    """Who is watching what and how, each source's health and the recent warnings and errors."""
    response.headers["Cache-Control"] = "private, no-store"
    return await c.dashboard.snapshot()


@router.post("/system/streams/{stream_id}/stop", response_model=S.StreamStopResult, tags=["system"])
async def stop_stream(stream_id: str, c: C, p: Admin) -> dict[str, int]:
    """Stop one stream and free its source connection. The viewer may start it again: not a ban."""
    return {"stopped": await c.dashboard.stop_stream(stream_id)}


@router.post("/system/users/{user_id}/streams/stop", response_model=S.StreamStopResult, tags=["system"])
async def stop_user_streams(user_id: str, c: C, p: Admin) -> dict[str, int]:
    """Stop every stream one user plays, on every device."""
    return {"stopped": await c.dashboard.stop_user(user_id)}


@router.post("/system/messages", response_model=S.OwnerMessageResult, tags=["system"])
async def send_message(body: S.OwnerMessageRequest, c: C, p: Admin) -> dict[str, Any]:
    """Show a short message on one user's screens, on the screen that plays one stream, or on every screen."""
    return await c.dashboard.send_message(
        p.profile_id, body.text, body.user_id, body.stream_id, sender_session_id=p.session_id
    )


@router.get("/inbox", response_model=S.Inbox, tags=["system"])
async def inbox(c: C, p: P, response: Response) -> dict[str, Any]:
    """What the owner sent to this device since it last asked. Each item is given once."""
    response.headers["Cache-Control"] = "private, no-store"
    return c.inbox.collect(p.user_id, p.session_id)


@router.get("/app/tv", response_model=S.TvAppRelease, tags=["system"])
async def tv_app_release(c: C, response: Response) -> dict[str, Any]:
    """The newest TV build this server hands out. Public: a TV asks before anyone has signed in."""
    release = await asyncio.to_thread(read_release, c.settings.web_dist / "downloads")
    if release is None:
        raise NotFound("no TV app release is published here")
    response.headers["Cache-Control"] = "no-cache"
    return release


@router.get("/connections", response_model=S.Connections, tags=["system"])
async def connections(c: C, p: P, response: Response) -> dict[str, Any]:
    """Where a signed-in player may fetch video from directly, and how to tell such an address is this server.

    A player asks each address ``/direct/probe`` with a nonce of its own and takes the first whose answer
    the probe key confirms; stream addresses (``/stream/...``) are then fetched there instead. An address
    that does not answer, or answers wrongly, is some other machine: the player keeps to this one.

    While the pinned HTTPS home route is up, ``https_port`` and ``cert_sha256`` say where it listens and the
    one certificate to trust there; a native player tries ``https://<host>:<https_port>`` first.
    """
    response.headers["Cache-Control"] = "no-store"
    return {
        "direct": list(c.app_settings.get("direct_addresses") or []),
        "probe_key": c.crypto.probe_key,
        **c.home_https.connection_fields(),
    }


@router.get("/direct/probe", response_model=S.DirectProbe, tags=["system"], dependencies=[limited("direct_probe")])
async def direct_probe(
    c: C, response: Response, nonce: str = Query(..., min_length=16, max_length=64, pattern="^[A-Za-z0-9_-]+$")
) -> dict[str, Any]:
    """Public: proves this is the server that issued the probe key, to a player that already holds it."""
    response.headers["Cache-Control"] = "no-store"
    return {"answer": c.crypto.probe_answer(nonce)}


@router.get("/health", response_model=S.Health, tags=["system"])
async def health(c: C) -> dict[str, Any]:
    ok = True
    try:
        async with c.db.session() as s:
            await s.execute(text("SELECT 1"))
    except Exception:
        ok = False
    return {"status": "ok" if ok else "degraded", "version": APP_VERSION, "db": ok}


READY_DB_TIMEOUT = 3.0


async def _db_ready(c: C) -> bool:
    async def probe() -> None:
        async with c.db.session() as s:
            await s.execute(text("SELECT 1"))

    try:
        await asyncio.wait_for(probe(), READY_DB_TIMEOUT)
    except Exception:
        return False
    return True


def _writable(path: Path) -> bool:
    """True when a file can be made in ``path`` (created if missing), so recordings and conversion can work."""
    try:
        path.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=path, prefix=".ready-"):
            pass
    except OSError:
        return False
    return True


@router.get(
    "/ready",
    response_model=S.Ready,
    responses={503: {"model": S.Ready, "description": "not ready"}},
    tags=["system"],
)
async def ready(c: C, response: Response) -> dict[str, Any]:
    """Readiness for Docker, Unraid and CI: 503 unless the database answers and the data folders take writes.

    ``/health`` stays a 200 that reports state for people; this one is for machines that act on failure.
    """
    checks = {
        "db": await _db_ready(c),
        "config": await asyncio.to_thread(_writable, c.settings.config_dir),
        "transcode": await asyncio.to_thread(_writable, c.settings.transcode_path),
    }
    ok = all(checks.values())
    if not ok:
        response.status_code = 503
    response.headers["Cache-Control"] = "no-store"
    return {"status": "ready" if ok else "not_ready", "version": APP_VERSION, "checks": checks}


@router.get("/qr", tags=["system"], response_class=Response, dependencies=[limited("qr")])
async def qr(data: str = Query(..., min_length=1, max_length=1024)) -> Response:
    """SVG QR code for pairing / Plex link screens (TV shows it next to the 6-char code)."""
    import io

    import qrcode
    import qrcode.image.svg

    img = qrcode.make(data, image_factory=qrcode.image.svg.SvgPathImage, box_size=10, border=2)
    buf = io.BytesIO()
    img.save(buf)
    return Response(buf.getvalue(), media_type="image/svg+xml", headers={"Cache-Control": "public, max-age=600"})


@router.get("/about", tags=["system"])
async def about() -> dict[str, Any]:
    return {
        "version": APP_VERSION,
        "tmdb_attribution": TMDB_ATTRIBUTION,
        "justwatch_attribution": JUSTWATCH_ATTRIBUTION,
        "mdblist_attribution": MDBLIST_ATTRIBUTION,
        "fanart_attribution": FANART_ATTRIBUTION,
    }


@router.get("/system/backups", response_model=S.Backups, tags=["system"])
async def list_backups(c: C, p: Admin) -> dict[str, Any]:
    """Backups of the database and key, newest first, and how the last attempt went."""
    items = await asyncio.to_thread(c.backups.list)
    return {
        "enabled": c.backups.enabled,
        "folder": str(c.backups.backup_dir),
        "last": await asyncio.to_thread(c.backups.last_status),
        "backups": [asdict(b) for b in items],
    }


@router.post("/system/backups", response_model=S.Backup, status_code=201, tags=["system"])
async def create_backup(c: C, p: Admin) -> dict[str, Any]:
    """Make a backup now (database copy, secret.key and manifest)."""
    if not c.backups.enabled:
        raise ServiceError("backups are off, or the database isn't the built-in SQLite one")
    try:
        info = await c.backups.create()
    except BackupError as exc:
        raise ServiceError(f"backup failed: {exc}") from exc
    return asdict(info)
