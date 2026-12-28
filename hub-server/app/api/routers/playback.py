"""/playback/resolve, /playback/progress, /stream/{token}[/index.m3u8], images proxy, scrub previews."""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import logging
import re
from datetime import datetime
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from fastapi import APIRouter, Query, Request, Response
from fastapi.responses import FileResponse, StreamingResponse

from app.api import schemas as S
from app.api.deps import Admin, C, P, at_home, bitrate_cap, client_ip, require_reachable
from app.api.streaming import OwnedStreamingResponse, byte_range, file_range
from app.domain.ports import ImageAuthProvider
from app.infra.image_fit import LIGHT_BYTES, fit
from app.proxy.canvas import packed_audio
from app.proxy.hls_subtitles import SUBTITLE_NAME, subtitle_playlist, subtitle_segment
from app.proxy.stream_proxy import MASTER_PLAYLIST, HlsSourceBusy, Viewer, VodPlan, named_master, subtitle_file
from app.services import ids
from app.services.adult import require_adult
from app.services.context import absolute, is_https, playback_cap_kbps
from app.services.errors import BadGateway, Conflict, Forbidden, Gone, NotFound, ServiceError, Unauthorized
from app.services.media_info import within_cap
from app.services.playback import StreamGrant, play_key
from app.services.sports import feed_alternates
from app.services.streams import OWNER_STOPPED, is_recording, open_failed, panes, source_busy
from app.services.visibility import require_watch

log = logging.getLogger(__name__)
router = APIRouter()


@router.post("/playback/resolve", response_model=S.PlaybackDescriptor, tags=["playback"])
async def resolve(body: S.PlaybackRequest, request: Request, c: C, p: P) -> dict[str, Any]:
    if body.multiview or body.companion_id:
        raise Conflict("Use atomic two-pane admission.", code="multiview_atomic_required")
    if body.client == "web":
        if body.recovery_generation is None:
            raise Forbidden("Reload Streamhub to update playback recovery support.", code="playback_reload_required")
        if body.recovery_generation != c.proxy.recovery_epoch:
            raise Forbidden(
                "This playback attempt was stopped. Start playback again manually.", code="playback_stopped"
            )
    if c.streams.held(p.user_id, p.session_id, body.id):
        # The owner stopped this title here a moment ago: a player's own retry must not start it again.
        raise Forbidden(OWNER_STOPPED, code="stream_stopped")
    tv_compatible = body.client == "android_tv" and body.prefer_hls and bool(body.variant_id)
    if body.replaces == body.id and (
        body.client == "android_tv" or (body.client == "web" and "prefer_canvas" in body.model_fields_set)
    ):
        # The same viewer is switching renderers. Release its old source connection before
        # the new producer starts, including a VOD encode when returning to direct play (a TV
        # going back from a converted or capped stream to the file itself names the title too).
        await c.proxy.release_replaced(p.profile_id, p.session_id, body.id, include_vod=True)
    elif (
        body.replaces
        and body.replaces != body.id
        and body.replaces.startswith("ch:")
        and body.id.startswith("ch:")
        and not (body.catchup_programme_id or body.rewind_at)
    ):
        # A feed switch: the channel left behind gives its source connection back before the new one
        # asks for it. Only this device's own stream is touched, so nothing here needs authorizing.
        await c.proxy.release_replaced(p.profile_id, p.session_id, body.replaces)
    generation = c.proxy.generation
    # The server's bit rate cap for where this request comes from (home or away): it lowers the
    # quality asked for, never raises it, and holds any transcode of a file to it (``within_cap``).
    cap = bitrate_cap(request, c)
    max_height, max_bitrate_kbps = within_cap(body.max_height, body.max_bitrate_kbps, cap)
    held = playback_cap_kbps.set(cap)
    try:
        result = await c.playback.resolve(
            p.profile_id,
            body.id,
            source_id=body.source_id,
            variant_id=body.variant_id,
            allow_unverified_audio=body.allow_unverified_audio,
            client=("web_canvas" if body.prefer_canvas else "web_hls" if body.prefer_hls else "web")
            if body.client == "web"
            else "android_tv_compatible"
            if tv_compatible
            else body.client,
            catchup_programme_id=body.catchup_programme_id,
            rewind_at=body.rewind_at,
            https_site=is_https.get(),
            audio_track=body.audio_track,
            start_position_ms=body.start_position_ms,
            max_height=max_height,
            preview_only=body.preview_only,
            max_bitrate_kbps=max_bitrate_kbps,
            video_hevc=body.video_hevc,
            screen_hdr=None if body.device is None or body.device.hdr is None else bool(body.device.hdr),
            device_audio=body.device.audio_codecs if body.device is not None else None,
            burn_subtitle=body.burn_subtitle,
        )
    finally:
        playback_cap_kbps.reset(held)
    c.proxy.ensure_running(generation)
    if body.client == "android_tv" and not tv_compatible and body.device is not None and result.get("variant_id"):
        # The TV playing the file itself: what it cannot play of it, so it asks for the converted form first.
        result["device_gaps"] = await c.playback.device_gaps(result["variant_id"], body.device.model_dump())
    _note_for_dashboard(request, c, p, body.id, result)
    result["buffer_available"] = False
    if c.proxy.dvr.enabled and result.get("mode") == "hls" and result.get("live") and body.id.startswith("ch:"):
        result["buffer_available"] = not body.preview_only
    return result


def _note_for_dashboard(request: Request, c: Any, p: Any, ref: str, result: dict[str, Any]) -> None:
    """Tell the stream registry where this playback was asked from, for the administrator's dashboard."""
    if not p.user_id:
        return
    address, home = client_ip(request, c.settings), at_home(request, c)
    if result.get("mode") == "handoff":
        handoff = result.get("handoff") or {}
        c.streams.note_handoff(
            p.user_id,
            p.profile_id,
            p.session_id,
            ref,
            title=result.get("title"),
            service=handoff.get("service_key") if isinstance(handoff, dict) else None,
            address=address,
            home=home,
        )
    else:
        c.streams.note_address(p.user_id, p.session_id, ref, address, home)


@router.get("/playback/alternates", response_model=S.PlaybackAlternates, tags=["playback"])
async def alternates(
    c: C, p: P, response: Response, id: str = Query(..., min_length=1, max_length=512)
) -> dict[str, Any]:
    """Other feeds of the game a live channel is showing now, for a player whose channel stalled."""
    response.headers["Cache-Control"] = "private, no-store"
    found = await feed_alternates(c.channels, p.profile_id, id)
    if c.content_policy.applies_to(p):
        # The same final gate the Sports screen's listing passes (``PolicyCatalogRoute``).
        filtered = await c.content_policy.filter_payload(p.profile_id, found)
        found = filtered if filtered is not None else {"event_id": None, "title": None, "alternates": []}
    return found


@router.post("/playback/multiview", response_model=S.MultiviewDescriptor, tags=["playback"])
async def multiview(body: S.MultiviewRequest, c: C, p: P) -> dict[str, Any]:
    generation = c.proxy.generation
    if body.recovery_generation != c.proxy.recovery_epoch:
        raise Forbidden("Start multiview again manually.", code="playback_stopped")
    if any(c.streams.held(p.user_id, p.session_id, pane.id) for pane in body.panes):
        # As in ``resolve``: a pane the owner stopped a moment ago is not started again by a retry.
        raise Forbidden(OWNER_STOPPED, code="stream_stopped")
    await c.streams.require_slot(p.user_id, p.session_id, p.limits.max_streams, slots=len(body.panes))
    if any(not pane.id.startswith("ch:") or pane.catchup_programme_id or pane.rewind_at for pane in body.panes):
        raise ServiceError("Multiview requires two live channels.", code="multiview_live_only")
    if body.panes[0].id == body.panes[1].id:
        raise Conflict("Choose two different channels.", code="multiview_same_channel")
    descriptors = []
    grants = []
    members = {}
    # Resolution performs policy/audio checks only; no playback URL is returned
    # until both producer slots have been reserved in one critical section.
    for pane in body.panes:
        with panes(len(body.panes)):  # two streams on one device: neither takes the other's place
            desc = await c.playback.resolve(
                p.profile_id,
                pane.id,
                source_id=pane.source_id,
                variant_id=pane.variant_id,
                allow_unverified_audio=pane.allow_unverified_audio,
                client="web_hls",
                https_site=is_https.get(),
            )
        if desc.get("mode") != "hls" or not desc.get("live"):
            raise Conflict("Multiview requires server-mediated live HLS.", code="multiview_unsupported")
        token = str(desc["url"]).split("/stream/", 1)[1].split("/", 1)[0]
        grant = c.tokens.verify(token)
        if grant is None or grant.transcode:
            raise Conflict("Multiview requires codec-copy HLS.", code="multiview_unsupported")
        source = await c.sources.get(grant.source_id)
        if not source.enabled:
            raise NotFound("Channel source is disabled.")
        key = f"{grant.source_id}:{grant.url}:none"
        if c.proxy.buffer_state(key).key == key:
            raise Conflict("Release buffered playback before multiview.", code="source_busy")
        members[key] = (grant.source_id, c.sources.max_connections(source))
        grant.audio_variant = pane.variant_id
        grant.audio_consent = bool(pane.variant_id and pane.allow_unverified_audio)
        grant.audio_preferred = desc["preferred_audio_languages"]
        descriptors.append(desc)
        grants.append(grant)
    # A second channel added beside the one being watched: every live stream this device has gives its
    # connection back first. The channel being watched would turn the pair away as source_busy, and
    # one the viewer zapped away from a moment ago (it is cleared only after a minute) would count
    # against the source's limit as multiview_capacity. The pair takes their place on this device.
    # Only this device's own streams are touched, so nothing here needs authorizing. Done here, after
    # both panes resolved, with nothing awaited before the reservation takes the lock: the old
    # player's token still plays, and one playlist request of its in between would bring the channel
    # back and turn the pair away.
    await c.proxy.release_replaced(p.profile_id, p.session_id, None)
    lease_id = await c.proxy.reserve_pair(p.profile_id, p.session_id, members, generation=generation)
    try:
        for desc, grant in zip(descriptors, grants, strict=True):
            # Recheck after all awaits so a policy/session change cannot slip
            # between the first pane's authorization and the atomic response.
            version, session_id, content_ref = _pair_identity(grant)
            if grant.profile_id != p.profile_id or session_id != p.session_id:
                raise Forbidden("Multiview grant belongs to another session.", code="multiview_expired")
            await c.auth.session_valid(grant.profile_id, version, session_id)
            await c.content_policy.require_grant(grant, c.auth)
            await c.playback._check_channel_audio(p.profile_id, content_ref, grant.audio_variant, grant.audio_consent)
            if await c.catalog.audio_languages(p.profile_id) != grant.audio_preferred:
                raise Conflict("Audio preferences changed; select the pair again.", code="audio_selection_required")
            grant.pair_lease_id = lease_id
            desc["url"] = absolute(f"/api/v1/stream/{c.tokens.issue(grant)}/index.m3u8")
            desc["buffer_available"] = False
        c.proxy.ensure_running(generation)
        return {"lease_id": lease_id, "expires_in_seconds": 60, "panes": descriptors}
    except BaseException as exc:
        await asyncio.shield(
            c.proxy.release_pair(lease_id, p.profile_id, p.session_id, reason=_reason(exc, "admission"))
        )
        raise


@router.post("/playback/multiview/release", status_code=204, tags=["playback"])
async def multiview_release(body: S.MultiviewRelease, c: C, p: P) -> Response:
    await c.proxy.release_pair(body.lease_id, p.profile_id, p.session_id)
    return Response(status_code=204)


@router.put("/playback/preference", status_code=204, tags=["playback"])
async def remember_playback(
    c: C, p: P, id: str, variant_id: str | None = None, audio_track: int | None = None
) -> Response:
    await require_watch(c.db, p.permissions, id)
    await require_adult(c.db, p, id)
    await c.playback.remember(p.profile_id, id, variant_id, audio_track)
    return Response(status_code=204)


@router.get("/playback/options", tags=["playback"])
async def playback_options(id: str, c: C, p: P, source_id: str | None = None) -> dict[str, Any]:
    """Source variants and their audio. A VOD file whose source lists no audio tracks is probed here, once."""
    return await c.playback.options(p.profile_id, id, source_id)


@router.get("/playback/rewind", response_model=S.RewindCapability, tags=["playback"])
async def rewind_capability(id: str, c: C, p: P) -> dict[str, Any]:
    return await c.playback.rewind_capability(p.profile_id, id)


async def _buffer_grant(token: str, c: C, p: P) -> tuple[Any, str, Any]:
    g = await _grant(c, token)
    if g.pair_lease_id:
        raise Conflict("Multiview does not support buffered recording.", code="buffer_unsupported")
    # Legacy HLS grants allowed DVR, but Canvas was previously confined to its rolling playlist.
    allowed = g.buffer_allowed if g.buffer_allowed is not None else not g.canvas
    if not allowed or g.profile_id != p.profile_id or g.mode != "hls" or not g.live or not g.channel_key or g.room:
        raise Forbidden("DVR requires this profile's authorized live HLS playback grant.")
    # This shared channel gate is also the integration point for current parental policy.
    channel = await c.playback._authorized_channel(p.profile_id, "ch:" + g.channel_key)
    if channel.source_id != g.source_id:
        raise Forbidden("DVR channel does not belong to this playback source.")
    source = await c.sources.get(g.source_id)
    key, _, _ = _hls_session_key(c, g)
    return g, key, source


@router.post("/playback/buffer/lease", response_model=S.BufferLeaseResponse, tags=["playback"])
async def buffer_lease(body: S.BufferLeaseRequest, c: C, p: P) -> dict[str, Any]:
    g, key, source = await _buffer_grant(body.stream_token, c, p)
    try:
        return await c.proxy.buffer_lease(
            key,
            p.profile_id,
            g.url,
            g.headers,
            source_id=g.source_id,
            max_connections=c.sources.max_connections(source),
            generation=g.recovery_generation,
            viewer=_viewer(g),
            channel_id="ch:" + g.channel_key,
            transcode=_hls_session_key(c, g)[1],
            canvas_height=g.max_height if g.canvas else None,
        )
    except HlsSourceBusy as exc:
        raise await _source_busy(c, g) from exc


@router.post("/playback/buffer/heartbeat", response_model=S.BufferWindow, tags=["playback"])
async def buffer_heartbeat(body: S.BufferViewerRequest, c: C, p: P) -> dict[str, Any]:
    _, key, _ = await _buffer_grant(body.stream_token, c, p)
    c.proxy.buffer_state(key).heartbeat(key, p.profile_id, body.lease_id, body.paused)
    window = await c.proxy.buffer_window(key, body.lease_id)
    if body.position_at is not None and any(
        segment.start <= body.position_at < segment.end for segment in c.proxy.buffer_state(key).segments
    ):
        c.proxy.buffer_state(key).bookmarks[p.profile_id] = body.position_at
    return window


@router.post("/playback/buffer/seek", response_model=S.BufferSeekResponse, tags=["playback"])
async def buffer_seek(body: S.BufferSeekRequest, c: C, p: P) -> dict[str, Any]:
    g, key, _ = await _buffer_grant(body.stream_token, c, p)
    if body.at is not None and g.content_ref:
        await c.content_policy.require(p.profile_id, g.content_ref, at=body.at)
    c.proxy.buffer_state(key).check(key, p.profile_id, body.lease_id)
    await c.proxy.buffer_manifest(key, body.at, body.lease_id)  # Reject expired/gap positions before changing playback.
    query = {"lease_id": body.lease_id}
    if body.at is not None:
        query["at"] = body.at.isoformat()
        c.proxy.buffer_state(key).bookmarks[p.profile_id] = body.at
    return {
        "url": absolute(f"/api/v1/stream/{body.stream_token}/index.m3u8?" + urlencode(query)),
        "window": await c.proxy.buffer_window(key, body.lease_id),
    }


@router.post("/playback/buffer/release", status_code=204, tags=["playback"])
async def buffer_release(body: S.BufferViewerRequest, c: C, p: P) -> Response:
    _, key, _ = await _buffer_grant(body.stream_token, c, p)
    await c.proxy.buffer_release(key, p.profile_id, body.lease_id)
    return Response(status_code=204)


@router.get("/playback/generation", tags=["playback"])
async def playback_generation(c: C, p: P) -> dict[str, str]:
    return {"generation": c.proxy.recovery_epoch}


@router.get("/playback/recovery", tags=["playback"])
async def recovery_status(c: C, p: Admin) -> dict[str, Any]:
    return c.proxy.recovery_status()


@router.post("/playback/recovery/stop", tags=["playback"])
async def recovery_stop(body: S.StreamRecoveryConfirm, c: C, p: Admin) -> dict[str, Any]:
    """Stop all streams: end every current stream and free its source connection and stream slot.

    Nothing is paused: playback can be started again at once. What makes the stop real is that every
    stream token issued before it is dead and every start that was on its way is refused, so a
    stuck stream cannot carry on; a viewer who is still there asks for playback again.
    """
    async with c.proxy.recovery_lock:
        # These three with nothing awaited between them: from the first await on, playback is asked
        # for again, and what is let in then must be neither stopped nor refused.
        c.proxy.interrupt()
        c.tokens.revoke_all()
        # The streams being stopped no longer count against anyone's stream limit either.
        c.streams.clear_served()
        # Stored before stopping: a restart must not let the old tokens play again. The values are
        # the ones already in use, so a token or an epoch handed out meanwhile stays good.
        await c.app_settings.store_playback_epochs(c.tokens.generation, c.proxy.recovery_epoch)
        result = await c.proxy.stop_owned()
        log.info(
            "stop all streams",
            extra={
                "stopped": result["stopped"],
                "failed": result["failed"],
                "cleanup_failed": result["cleanup_failed"],
            },
        )
        return result


@router.post("/playback/recovery/resume", tags=["playback"])
async def recovery_resume(body: S.StreamRecoveryConfirm, c: C, p: Admin) -> dict[str, Any]:
    """Nothing to resume: "Stop all streams" no longer pauses playback. Kept for clients that still call it."""
    return c.proxy.recovery_status()


@router.post("/playback/progress", status_code=204, tags=["playback"])
async def progress(body: S.ProgressReport, c: C, p: P) -> Response:
    if body.expected_profile_id is not None and body.expected_profile_id != p.profile_id:
        raise Forbidden("Playback belongs to another profile.", code="profile_changed")
    await c.content_policy.require(p.profile_id, body.id)
    ref_id = body.id
    source_id = body.source_id
    forward = None
    aliases: list[str] = []
    try:
        h = ids.parse(ref_id)
    except ValueError as exc:
        raise NotFound("unknown id") from exc
    if h.scheme == "lib":
        row = await c.catalog.title_row(h.a, h.b)
        if row is not None:
            source_id = source_id or row.source_id
            forward = row
            hub = c.catalog.item_hub_id(row)
            if hub != ref_id:
                aliases.append(hub)
    elif h.scheme == "tmdb" and h.b.isdigit():
        rows = await c.catalog.rows_for_tmdb(h.a, int(h.b))
        pick = next((r for r in rows if ids.lib_id(r.source_id, r.ext_id) == body.variant_id), None)
        pick = pick or next((r for r in rows if r.source_id == source_id), rows[0] if rows else None)
        if pick is not None:
            source_id = source_id or pick.source_id
            forward = pick
            aliases.append(ids.lib_id(pick.source_id, pick.ext_id))
    elif h.scheme == "ch":
        source_id = source_id or h.a
    written = await c.progress.report(
        p.profile_id,
        ref_id,
        position_ms=body.position_ms,
        duration_ms=body.duration_ms,
        state=body.state,
        source_id=source_id,
        forward_item=forward,
        aliases=aliases,
        watched=body.watched,
        progress_session_id=body.progress_session_id,
    )
    if body.progress_session_id and written is None:
        return Response(status_code=204)
    # The player's own word on its stream: still playing (it counts toward the user's limit even
    # when no bytes pass through this server), or stopped (it no longer does).
    if body.state == "stopped":
        c.streams.release(p.user_id, p.session_id, body.id)
    else:
        c.streams.heartbeat(p.user_id, p.session_id, body.id)
    return Response(status_code=204)


# ---------------------------------------------------------------- streaming
def _pair_identity(grant: StreamGrant) -> tuple[int, str, str]:
    if (
        grant.profile_version is None
        or not grant.session_id
        or not grant.content_ref
        or not grant.content_ref.startswith("ch:")
    ):
        raise Forbidden("Multiview grant is missing its session or channel binding.", code="multiview_expired")
    return grant.profile_version, grant.session_id, grant.content_ref


async def _grant(c: C, token: str, request: Request | None = None) -> Any:
    """The grant behind a stream token, checked. ``request`` is a media request that carries no
    bearer: it is held to the grant's user's ``remote.access`` here, as the API holds a session."""
    # Read before the token is verified: "Stop all streams" moves the generation on and kills the
    # tokens in one step, so a token that verifies here was let in under this generation. Read after
    # the checks below (they await), a request of a token the stop killed meanwhile would pass as new.
    generation = c.proxy.generation
    g = c.tokens.verify(token)
    if g is None:
        if c.tokens.stopped(token):
            # A stream that "Stop all streams" ended. The address stays dead; this answer is the one
            # players act on by asking for playback again (a plain 401 they would retry without end).
            raise Forbidden("Playback was stopped by an administrator. Start it again.", code="playback_paused")
        raise Unauthorized("invalid or expired stream token")
    try:
        viewer = await c.guard.require_grant(g)
        if request is not None:
            require_reachable(request, c, viewer.remote)
        if g.pair_lease_id:
            version, session_id, content_ref = _pair_identity(g)
            await c.auth.session_valid(g.profile_id, version, session_id)
            source = await c.sources.get(g.source_id)
            maximum = c.sources.max_connections(source)
            if not maximum or maximum < 1 or c.proxy._source_use(g.source_id) > maximum:
                raise Conflict("Provider capacity changed.", code="multiview_capacity")
            if not source.enabled or await c.catalog.audio_languages(g.profile_id) != g.audio_preferred:
                raise Forbidden("Multiview source or audio preferences changed.", code="multiview_expired")
            await c.playback._check_channel_audio(g.profile_id, content_ref, g.audio_variant, g.audio_consent)
            await c.proxy.validate_pair(g.pair_lease_id, f"{g.source_id}:{g.url}:none", g.profile_id, g.session_id)
    except BaseException as exc:
        if g.pair_lease_id:
            # The pair's authorization no longer holds (session, policy, capacity, audio): both panes end.
            await asyncio.shield(
                c.proxy.release_pair(g.pair_lease_id, g.profile_id, g.session_id, reason=_reason(exc, "grant"))
            )
        raise
    g.recovery_generation = generation
    return g


def _viewer(g: StreamGrant) -> Viewer:
    return Viewer(
        g.profile_id, g.title, g.kind, g.content_ref, user_id=g.user_id, session_id=g.session_id, client=g.client
    )


async def _source_busy(c: C, g: StreamGrant, message: str = "Source connection limit is occupied.") -> Conflict:
    return await source_busy(c, g.source_id, g.profile_id, message)


async def _open_failed(c: C, g: StreamGrant, exc: Exception, maximum: int | None, message: str) -> ServiceError:
    return await open_failed(c, g.source_id, g.profile_id, exc, maximum, message)


async def _recording_file(c: C, g: StreamGrant, request: Request) -> Response:
    """A recording's file, whole or the range asked for, checked like any stream while it is sent."""
    path = await c.recorder.stored(str(g.content_ref)[4:])
    size = path.stat().st_size
    asked = request.headers.get("range")
    span = byte_range(asked, size)
    if span is None:
        return Response(status_code=416, headers={"Content-Range": f"bytes */{size}", "Accept-Ranges": "bytes"})
    start, end = span
    headers = {
        "Accept-Ranges": "bytes",
        "Content-Length": str(end - start + 1),
        "Cache-Control": "private, no-store",
    }
    if asked:
        headers["Content-Range"] = f"bytes {start}-{end}/{size}"
    return StreamingResponse(
        c.guard.guard_stream(g, file_range(path, start, end)),
        status_code=206 if asked else 200,
        headers=headers,
        media_type="video/x-matroska",
    )


def _lets_go(g: StreamGrant, maximum: int | None) -> bool:
    """A film that is left paused gives its source connection back (``StreamProxy``, ``lets_go``).

    Films only, and only from a source that limits connections. An episode keeps its connection
    through a pause: a panel can refuse to open an episode while anything else is open on the
    account, so one that let go could not come back while someone else watches, where a film can.
    """
    return bool(maximum) and g.kind in ids.MOVIE_KINDS and not g.live and not g.room


def _proxy_url(token: str, upstream: str, c: C) -> str:
    sub = c.crypto.encrypt_json({"u": upstream, "grant": hashlib.sha256(token.encode()).hexdigest()})
    return f"/api/v1/stream/{token}/seg/{sub}"


@router.get("/stream/{token}", tags=["playback"], response_class=StreamingResponse)
async def stream(token: str, request: Request, c: C) -> Response:
    g = await _grant(c, token, request)
    if g.mode == "hls":
        return Response(status_code=307, headers={"Location": f"/api/v1/stream/{token}/index.m3u8"})
    if is_recording(g):
        return await _recording_file(c, g, request)
    source = await c.sources.get(g.source_id)
    maximum = c.sources.max_connections(source)
    is_hls_upstream = ".m3u8" in g.url.split("?", 1)[0].lower()
    try:
        if is_hls_upstream:
            final, text = await c.proxy.fetch_text(
                g.url, g.headers, generation=g.recovery_generation, source_id=g.source_id, max_connections=maximum
            )
            body = c.proxy.rewrite_playlist(text, final, lambda u: _proxy_url(token, u, c))
            return Response(body, media_type="application/vnd.apple.mpegurl", headers={"Cache-Control": "no-cache"})
        if g.live and g.channel_key:
            ctype, gen = await c.proxy.live_shared(
                g.channel_key,
                g.url,
                g.headers,
                g.source_id,
                generation=g.recovery_generation,
                max_connections=maximum,
                viewer=_viewer(g),
            )
            return OwnedStreamingResponse(
                c.guard.guard_stream(g, gen),
                owned_stream=gen,
                media_type=ctype,
                headers={"Cache-Control": "no-cache"},
            )
        status, headers, gen = await c.proxy.passthrough(
            g.url,
            g.headers,
            g.source_id,
            request.headers.get("range"),
            live=g.live,
            generation=g.recovery_generation,
            max_connections=maximum,
            viewer=_viewer(g),
            pin_key=None if g.live else play_key(g.source_id, g.url, g.profile_id, g.session_id),
            lets_go=_lets_go(g, maximum),
        )
    except (ConnectionError, OSError) as exc:
        raise await _open_failed(c, g, exc, maximum, "upstream unavailable") from exc
    except ServiceError as exc:
        if exc.code != "source_busy":
            raise
        raise await _source_busy(c, g, exc.message) from exc
    except Exception as exc:
        log.warning("stream proxy failed", exc_info=True, extra={"err": type(exc).__name__})
        raise BadGateway("upstream unavailable") from exc
    return OwnedStreamingResponse(
        c.guard.guard_stream(g, gen),
        owned_stream=gen,
        status_code=status,
        headers=headers,
        media_type=headers.get("content-type", "application/octet-stream"),
    )


@router.get("/stream/{token}/seg/{sub}", tags=["playback"], include_in_schema=False)
async def stream_segment(token: str, sub: str, request: Request, c: C) -> Response:
    g = await _grant(c, token, request)
    d = c.crypto.try_decrypt_json(sub, ttl=c.tokens.ttl_s)
    if (
        not isinstance(d, dict)
        or not isinstance(d.get("u"), str)
        or not isinstance(d.get("grant"), str)
        or not hmac.compare_digest(d["grant"], hashlib.sha256(token.encode()).hexdigest())
    ):
        raise Unauthorized("invalid segment token")
    source = await c.sources.get(g.source_id)
    maximum = c.sources.max_connections(source)
    url = str(d["u"])
    try:
        if ".m3u8" in url.split("?", 1)[0].lower():
            final, text = await c.proxy.fetch_text(
                url, g.headers, generation=g.recovery_generation, source_id=g.source_id, max_connections=maximum
            )
            body = c.proxy.rewrite_playlist(text, final, lambda u: _proxy_url(token, u, c))
            return Response(body, media_type="application/vnd.apple.mpegurl", headers={"Cache-Control": "no-cache"})
        status, headers, gen = await c.proxy.passthrough(
            url,
            g.headers,
            g.source_id,
            request.headers.get("range"),
            generation=g.recovery_generation,
            max_connections=maximum,
            viewer=_viewer(g),
        )
    except (ConnectionError, OSError) as exc:
        raise await _open_failed(c, g, exc, maximum, "upstream unavailable") from exc
    except ServiceError as exc:
        if exc.code != "source_busy":
            raise
        raise await _source_busy(c, g, exc.message) from exc
    except Exception as exc:
        log.warning("stream segment proxy failed", exc_info=True, extra={"err": type(exc).__name__})
        raise BadGateway("upstream unavailable") from exc
    return OwnedStreamingResponse(
        c.guard.guard_stream(g, gen),
        owned_stream=gen,
        status_code=status,
        headers=headers,
        media_type=headers.get("content-type", "video/mp2t"),
    )


def _hls_session_key(c: C, g: StreamGrant) -> tuple[str, str, VodPlan | None]:
    """Producer key, transcode mode and (for web VOD) plan of the HLS session a grant plays."""
    hw = str(c.app_settings.get("transcode_hw") or "none")
    if g.vod_video:
        # One session per viewer, file, audio track, start offset and quality cap; the codec and the
        # cap decide whether the video is transcoded, so the per-source ``transcode`` flag is not consulted.
        family = play_key(g.source_id, g.url, g.profile_id, g.session_id)
        plan = VodPlan(
            video=g.vod_video,
            hw=hw if g.vod_video == "transcode" else "none",
            codec=g.vod_codec,
            width=g.vod_width,
            height=g.vod_height,
            color_convert=g.color_convert,
            max_height=g.max_height,
            max_kbps=g.max_kbps,
            hevc=g.hevc,
            audio_track=g.audio_track,
            start_s=g.start_s,
            family=family,
            audio_renditions=tuple((lang, name) for lang, name in g.audio_renditions or []),
            subtitle_tracks=tuple(
                (int(index), str(lang), str(name), bool(forced))
                for index, lang, name, forced in g.subtitle_renditions or []
            ),
            audio_out=tuple(g.audio_out or ()),
            burn_subtitle=g.burn_subtitle,
            burn_hdr=g.burn_hdr,
        )
        # The quality is part of the key: output encoded for one is never served as another.
        variant = (
            f"{plan.video}-{plan.hevc}" if plan.hevc else f"{plan.video}-sdr" if plan.color_convert else plan.video
        )
        quality = f"{plan.max_height or 0}" + (f"@{plan.max_kbps}" if plan.max_kbps else "")
        # Every audio track is another output, never mistaken for the single track's.
        tracks = f"all{len(plan.audio_renditions)}" if plan.audio_renditions else f"{plan.audio_track}"
        if any(plan.audio_out):
            # Surround kept or encoded (``converted_sound``) is other output than the stereo of the same tracks.
            tracks += "+" + ".".join(how.replace("/", "c") or "st" for how in plan.audio_out)
        if plan.subtitle_tracks:
            tracks += f"+s{len(plan.subtitle_tracks)}"  # written in the film's own times (``-copyts``)
        if plan.burn_subtitle is not None:
            tracks += f"+b{plan.burn_subtitle}"  # a subtitle drawn into the picture is another picture
        key = f"{family}:vod:{variant}:{plan.hw}:{tracks}:{plan.start_s}:{quality}"
        return key, "none", plan
    if g.canvas:
        # v2: one JPEG per frame. Never share an encoder with segments of the v1 contact-sheet layout.
        return f"{g.source_id}:{g.url}:canvas-v2:{g.max_height or 480}", "canvas", None
    transcode = hw if g.transcode else "none"
    if g.transcode and transcode == "none":
        transcode = "software"
    return f"{g.source_id}:{g.url}:{transcode}", transcode, None


def _reason(exc: BaseException, where: str) -> str:
    """Why a pair was ended, for the log: where it happened and the refusal's code or the error's type."""
    return f"{where}:{exc.code if isinstance(exc, ServiceError) else type(exc).__name__}"


async def _start_hls(c: C, g: Any, *args: Any, **kwargs: Any) -> Any:
    try:
        return await c.proxy.hls_session(*args, **kwargs)
    except (ConnectionError, TimeoutError, OSError) as exc:
        if g.pair_lease_id:
            # The source did not open for this pane. The pair stays: the pane's player asks again and
            # may get through, and the other pane is not taken down by this one's trouble.
            log.info("multiview pane did not start; pair kept", extra={"reason": _reason(exc, "start")})
        raise
    except BaseException as exc:
        if g.pair_lease_id:
            await asyncio.shield(
                c.proxy.release_pair(g.pair_lease_id, g.profile_id, g.session_id, reason=_reason(exc, "start"))
            )
        raise


@router.get("/stream/{token}/index.m3u8", tags=["playback"])
async def stream_hls(
    token: str, request: Request, c: C, at: datetime | None = None, lease_id: str | None = None
) -> Response:
    g = await _grant(c, token, request)
    if at is not None and g.content_ref:
        await c.content_policy.require(g.profile_id, g.content_ref, at=at)
    # A watch room's member reads the room's session; the room decides its key, start and audio.
    key, transcode, vod = ("", "none", None) if g.room else _hls_session_key(c, g)
    if at is not None or lease_id is not None:
        if lease_id is None or g.room or c.proxy.buffer_state(key).key != key:
            raise Gone("Buffered session expired.", code="buffer_expired")
        c.proxy.buffer_state(key).check(key, g.profile_id, lease_id)
    # A recording is a file of this server's: ffmpeg reads it from disk, no source and no limit.
    recording = await c.recorder.stored(str(g.content_ref)[4:]) if is_recording(g) else None
    maximum = None if recording else c.sources.max_connections(await c.sources.get(g.source_id))
    try:
        if g.room:
            sess = await c.room_playback.open(g, generation=g.recovery_generation)
        else:
            sess = await _start_hls(
                c,
                g,
                key,
                str(recording) if recording else g.url,
                g.headers,
                live=g.live,
                transcode=transcode,
                source_id=None if recording else g.source_id,
                max_connections=maximum,
                generation=g.recovery_generation,
                pair_lease_id=g.pair_lease_id,
                vod=vod,
                canvas_height=g.max_height if g.canvas else None,
                viewer=_viewer(g),
                # A file remuxed without a plan is one process for everyone watching it: one upstream viewer.
                pin_key=None if g.live or recording else vod.family if vod is not None else key,
                # Parked, its playlist ends early: only for the web player, which then carries on from
                # there, and only when it was told the film's length and so knows it is not over.
                lets_go=vod is not None and g.client == "web" and g.length_known and _lets_go(g, maximum),
            )
    except HlsSourceBusy as exc:
        raise await _source_busy(c, g, "Another stream is using this source. Stop it and retry.") from exc
    except (ConnectionError, TimeoutError, OSError) as exc:
        # A pane's own place in its pair is counted on the source while it starts: that is not
        # someone else's stream at the limit, so its refusal stays an upstream error.
        limit = None if g.pair_lease_id else maximum
        raise await _open_failed(c, g, exc, limit, "could not start HLS session") from exc
    except ServiceError as exc:
        if exc.code != "source_busy":
            raise
        raise await _source_busy(c, g, exc.message) from exc
    except Exception as exc:
        log.warning("hls session failed", exc_info=True, extra={"err": type(exc).__name__})
        raise BadGateway("could not start HLS session") from exc
    if not g.room and c.proxy.buffer_state(key).key == key:
        if at is not None or lease_id is not None:
            if lease_id is None:
                raise Forbidden("DVR seek requires a viewer lease.")
            c.proxy.buffer_state(key).check(key, g.profile_id, lease_id)
        text = await c.proxy.buffer_manifest(key, at, lease_id)
    elif vod is not None and vod.audio_renditions:
        if at is not None or lease_id is not None:
            raise NotFound("Buffered session expired.")
        # Every audio track: the master playlist, its tracks named as the file names them. Its
        # playlists (picture and each sound) come from ``stream_hls_segment``, which marks their start.
        master = (sess.workdir / MASTER_PLAYLIST).read_text(errors="ignore")
        text = named_master(master, [name for _lang, name in vod.audio_renditions], vod.subtitle_tracks)
        base = f"/api/v1/stream/{token}/hls/{sess.sid}/"
        return Response(
            _rebased_master(text, base),
            media_type="application/vnd.apple.mpegurl",
            headers={"Cache-Control": "no-cache"},
        )
    else:
        if at is not None or lease_id is not None:
            raise NotFound("Buffered session expired.")
        text = (sess.workdir / "index.m3u8").read_text(errors="ignore")
    base = f"/api/v1/stream/{token}/hls/{sess.sid}/"
    lines = []
    for line in text.splitlines():
        if line and not line.startswith("#"):
            line = base + (line.removesuffix(".ts") + ".aac" if g.canvas else line)
        lines.append(line)
    if (vod is not None or g.room) and lines and lines[0].startswith("#EXTM3U"):
        # The playlist grows while ffmpeg runs, which players treat as live and join at its end.
        # It is a film from this session's start offset: begin at its first segment.
        lines.insert(1, "#EXT-X-START:TIME-OFFSET=0")
    return Response(
        "\n".join(lines) + "\n", media_type="application/vnd.apple.mpegurl", headers={"Cache-Control": "no-cache"}
    )


def _rebased_master(text: str, base: str) -> str:
    """A master playlist whose playlists are fetched under ``base``: each URI attribute and plain line."""
    lines = []
    for line in text.splitlines():
        if line and not line.startswith("#"):
            line = base + line
        elif line.startswith("#EXT-X-MEDIA:"):
            line = re.sub(r'URI="([^"/]+)"', lambda m: f'URI="{base}{m.group(1)}"', line)
        lines.append(line)
    return "\n".join(lines) + "\n"


def _started_media_playlist(text: str) -> str:
    """One of a master's playlists, growing while ffmpeg runs: begun at its first segment, as ``stream_hls``
    begins a film's single playlist, instead of at its end as a player would join a live one."""
    lines = text.splitlines()
    if lines and lines[0].startswith("#EXTM3U") and not any(line.startswith("#EXT-X-START") for line in lines):
        lines.insert(1, "#EXT-X-START:TIME-OFFSET=0")
    return "\n".join(lines) + "\n"


async def _subtitle_response(c: C, g: StreamGrant, workdir: Path, vod: VodPlan, match: re.Match[str]) -> Response:
    """A converted stream's subtitle playlist or one of its slices, made from ffmpeg's whole WebVTT file."""
    n, number, kind = int(match.group(1)), match.group(2), match.group(3)
    if n >= len(vod.subtitle_tracks) or (kind == "m3u8") != (number is None):
        raise NotFound("segment not found")
    index = workdir / "index.m3u8"
    await c.guard.require_segment(g, index, index)

    def read() -> tuple[str, str]:
        vtt_path = workdir / subtitle_file(n)
        return index.read_text(errors="ignore"), vtt_path.read_text(errors="ignore") if vtt_path.is_file() else ""

    try:
        playlist, vtt = await asyncio.to_thread(read)
    except FileNotFoundError as exc:
        raise NotFound("segment expired") from exc
    if kind == "m3u8":
        return Response(
            _started_media_playlist(subtitle_playlist(playlist, n)),
            media_type="application/vnd.apple.mpegurl",
            headers={"Cache-Control": "no-cache"},
        )
    assert number is not None
    text = subtitle_segment(vtt, playlist, int(number), vod.start_s)
    if text is None:
        raise NotFound("segment not found")
    return Response(text, media_type="text/vtt", headers={"Cache-Control": "private, no-store"})


@router.get("/stream/{token}/hls/{sid}/{name}", tags=["playback"], include_in_schema=False)
async def stream_hls_segment(token: str, sid: str, name: str, request: Request, c: C) -> Response:
    g = await _grant(c, token, request)
    # After a room seek the room's session has a new id: segments of the old one are not served.
    key, _transcode, vod = ("", "none", None) if g.room else _hls_session_key(c, g)
    expected = c.room_playback.sid(g) if g.room else c.proxy.session_id(key)
    if sid != expected:
        if g.room and c.room_playback.superseded(g, sid):
            # A member who missed the room's ``state`` event: their playlist is of an earlier start.
            raise Forbidden(
                "The room's stream has restarted. Ask for the room's descriptor again.", code="stream_epoch_stale"
            )
        raise Forbidden("Segment does not belong to this playback grant.")
    if g.canvas:
        if not name.endswith(".aac"):
            raise NotFound("segment not found")
        name = name.removesuffix(".aac") + ".ts"
    sess = c.proxy.hls_by_sid(sid)
    subtitle = SUBTITLE_NAME.match(name)
    if sess is not None and subtitle is not None and vod is not None and vod.subtitle_tracks:
        return await _subtitle_response(c, g, sess.workdir, vod, subtitle)
    if sess is None or "/" in name or ".." in name or not name.endswith((".ts", ".m4s", ".mp4", ".m3u8")):
        raise NotFound("segment not found")
    path: Path = sess.workdir / name
    if not path.is_file():
        raise NotFound("segment not found")
    viewer = await c.guard.require_segment(g, path, sess.workdir / "index.m3u8")
    # What the content policy let through for this viewer is not for a cache to hand to the next one.
    private = c.content_policy.enabled or viewer.rated
    if g.canvas:
        try:
            data = await asyncio.to_thread(packed_audio, path)
        except FileNotFoundError as exc:
            raise NotFound("segment expired") from exc
        except ValueError as exc:
            raise BadGateway("Incomplete canvas media segment") from exc
        return Response(data, media_type="audio/aac", headers={"Cache-Control": "private, no-store"})
    if name.endswith(".m3u8") and vod is not None and vod.audio_renditions:
        # A master playlist's picture or sound: it grows while ffmpeg runs, so no cache may keep it.
        try:
            text = await asyncio.to_thread(path.read_text, errors="ignore")
        except FileNotFoundError as exc:
            raise NotFound("segment expired") from exc
        return Response(
            _started_media_playlist(text),
            media_type="application/vnd.apple.mpegurl",
            headers={"Cache-Control": "no-cache"},
        )
    return FileResponse(
        path,
        media_type="video/mp2t" if name.endswith(".ts") else "application/octet-stream",
        headers={"Cache-Control": "private, no-store" if private else "max-age=60"},
    )


@router.get("/images/{token}", tags=["catalog"], include_in_schema=False)
async def image_proxy(token: str, request: Request, c: C) -> Response:
    """Artwork clients cannot fetch themselves, behind a signed grant.

    Either the server needs a credential the client must never see (Plex), or the
    source is ``proxy: "always"`` and its hosts are unreachable from the client, or it is an
    IPTV source whose full-size artwork the hub serves fitted (``proxied_image_headers``).
    """
    d = c.crypto.verify_json(token)
    if not isinstance(d, dict):
        raise NotFound("image not found")
    from app.services.image_grants import WEB_SCHEMES, cache_control, validate_image_grant

    await validate_image_grant(d)
    source_id = str(d.get("s"))
    # The source row comes from memory while the catalog is unchanged: a screen of tiles is dozens
    # of images, and each one used to read it from the database.
    src, prov = await c.sources.provider_for(source_id, artwork=True)
    url = str(d.get("u") or "")
    headers = prov.image_headers(url) if isinstance(prov, ImageAuthProvider) else None
    # Proxied artwork URLs are provider data: fetch only web URLs, and below, serve only images.
    foreign = headers is None
    if foreign and src is not None and url.startswith(WEB_SCHEMES):
        headers = c.sources.proxied_image_headers(src)
    if headers is None:
        raise NotFound("image not found")
    cache = getattr(c, "image_cache", None)
    hit = await cache.get(source_id, url) if cache is not None else None
    if hit is not None:
        body, media_type, was_fitted = hit
        if not was_fitted and len(body) > LIGHT_BYTES and cache is not None:
            # Kept before artwork was fitted: fitted now, once, and marked so no later hit fits it
            # again (a heavy image that does not shrink used to be re-encoded on every visit).
            body, media_type = await asyncio.to_thread(fit, body, media_type)
            await cache.put(source_id, url, body, media_type, fitted=True)
    else:
        try:
            async with c.http_factory(timeout=20.0, headers=headers) as client:
                resp = await client.get(url)
        except Exception as exc:
            raise BadGateway("image unavailable") from exc
        if resp.status_code >= 400:
            raise NotFound("image not found")
        body, media_type = resp.content, resp.headers.get("content-type", "image/jpeg")
        if foreign and not media_type.lower().startswith("image/"):
            raise NotFound("image not found")
        if media_type.lower().startswith("image/"):
            # Fitted before it is kept: the cache and every later viewer get the light copy.
            body, media_type = await asyncio.to_thread(fit, body, media_type)
            if cache is not None:
                await cache.put(source_id, url, body, media_type, fitted=True)
    return Response(
        body,
        media_type=media_type,
        headers={
            # One URL per image for everyone (image_grants): every cache may keep it until it expires.
            "Cache-Control": cache_control(d),
            # Never let a browser reinterpret or run what a provider called an image (SVG included).
            "X-Content-Type-Options": "nosniff",
            "Content-Security-Policy": "default-src 'none'; sandbox",
        },
    )


@router.get("/thumbnails/{token}", tags=["playback"], include_in_schema=False)
async def thumbnail(token: str, c: C, ms: int = Query(0, ge=0, le=7 * 24 * 3600 * 1000)) -> Response:
    """One scrub preview frame: the frame of the granted preview index nearest ``ms`` (``services/thumbnails``).

    Signed and viewer-independent like ``/images/{token}``: the URL came with a descriptor this
    viewer was allowed, and every cache may keep a frame until the grant's week ends.
    """
    from app.services.image_grants import cache_control

    body, grant = await c.thumbnails.frame(token, ms)
    return Response(
        body,
        media_type="image/jpeg",
        headers={
            "Cache-Control": cache_control(grant),
            "X-Content-Type-Options": "nosniff",
            "Content-Security-Policy": "default-src 'none'; sandbox",
        },
    )


@router.get("/chapter-frames/{token}", tags=["playback"], include_in_schema=False)
async def chapter_frame(token: str, c: C) -> Response:
    """One chapter image taken from the file at the chapter's start (``services/chapter_frames``).

    Signed and viewer-independent like ``/thumbnails/{token}``: the URL came with a descriptor this
    viewer was allowed, and every cache may keep the frame until the grant's week ends.
    """
    from app.services.image_grants import cache_control

    body, grant = await c.chapter_frames.frame(token)
    return Response(
        body,
        media_type="image/jpeg",
        headers={
            "Cache-Control": cache_control(grant),
            "X-Content-Type-Options": "nosniff",
            "Content-Security-Policy": "default-src 'none'; sandbox",
        },
    )
