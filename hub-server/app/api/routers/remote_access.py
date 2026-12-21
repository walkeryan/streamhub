"""/settings/remote_access/check, and the probe routes it asks itself through the public address."""

from __future__ import annotations

from collections.abc import AsyncIterator
from typing import Any

from fastapi import APIRouter, Path, Request, Response, WebSocket
from fastapi.responses import StreamingResponse

from app.api import schemas as S
from app.api.deps import Admin, C, client_ip, limited
from app.container import Container
from app.services.context import public_base
from app.services.errors import NotFound
from app.services.network import FORWARDING_HEADERS, is_trusted_proxy, vouched_for
from app.services.remote_check import PAYLOAD_BYTES, Arrival, payload_block

router = APIRouter()

# What secrets.token_urlsafe(24) makes, and nothing else: an unknown shape is not worth a lookup.
Nonce = Path(..., min_length=32, max_length=32, pattern="^[A-Za-z0-9_-]+$")
NO_STORE = {"Cache-Control": "no-store, no-transform"}


@router.post(
    "/settings/remote_access/check",
    response_model=S.RemoteAccessReport,
    tags=["system"],
    dependencies=[limited("remote_check")],
)
async def remote_access_check(c: C, p: Admin) -> dict[str, Any]:
    """Ask the hub, through the public address it was given, everything a remote player depends on."""
    # The address this browser reached the hub at, offered as the public address when none is set.
    return await c.remote_check.run(public_base.get() or None)


def _arrival(request: Request, c: Container) -> Arrival:
    peer, port = (request.client.host, request.client.port) if request.client else (None, None)
    return Arrival(
        peer=peer,
        vouched=vouched_for(port),
        trusted=is_trusted_proxy(peer, c.settings.forwarded_allow_ips),
        forwarded={
            name: ",".join(request.headers.getlist(name)) for name in FORWARDING_HEADERS if request.headers.get(name)
        },
        client=client_ip(request, c.settings),
        https=bool(getattr(request.state, "https", False)),
    )


@router.get(
    "/remote_access/probe/{nonce}",
    response_model=S.RemoteAccessProbe,
    tags=["system"],
    dependencies=[limited("remote_probe")],
)
async def remote_access_probe(request: Request, c: C, response: Response, nonce: str = Nonce) -> dict[str, Any]:
    """Public, and answers only while a check runs: notes how its own probe arrived through the proxy."""
    if not c.remote_check.arrived(nonce, _arrival(request, c)):
        raise NotFound("No remote access check is waiting for this probe.")
    response.headers.update(NO_STORE)
    return {"seen": True}


@router.get(
    "/remote_access/probe/{nonce}/payload",
    tags=["system"],
    response_class=StreamingResponse,
    dependencies=[limited("remote_probe")],
)
async def remote_access_payload(c: C, nonce: str = Nonce) -> StreamingResponse:
    """Public, once per check: a few megabytes the check times on their way back through the proxy."""
    if not c.remote_check.take_payload(nonce):
        raise NotFound("No remote access check is waiting for this probe.")
    block = payload_block()

    async def body() -> AsyncIterator[bytes]:
        for _ in range(PAYLOAD_BYTES // len(block)):
            yield block

    headers = {**NO_STORE, "Content-Length": str(PAYLOAD_BYTES)}
    return StreamingResponse(body(), media_type="application/octet-stream", headers=headers)


@router.websocket("/remote_access/probe/{nonce}/ws")
async def remote_access_socket(ws: WebSocket, nonce: str) -> None:
    """Public: the check's WebSocket upgrade, accepted and closed at once when it carries the check's nonce."""
    c: Container = ws.app.state.container
    if not c.remote_check.socket_arrived(nonce):
        await ws.close(code=1008)
        return
    await ws.accept()
    await ws.close(code=1000)
