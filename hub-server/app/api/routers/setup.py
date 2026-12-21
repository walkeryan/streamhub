"""/setup: the first-run wizard's routes (see services/first_run.py)."""

from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Request, Response

from app.api import schemas as S
from app.api.deps import Admin, C, at_home, limited, session_meta
from app.api.routers.auth import tokens_out
from app.services.errors import Forbidden

router = APIRouter()


@router.get("/setup", response_model=S.SetupStatus, tags=["setup"], dependencies=[limited("setup")])
async def setup_status(request: Request, response: Response, c: C) -> dict[str, Any]:
    """Whether the web app shows the setup wizard instead of the sign-in screen."""
    response.headers["Cache-Control"] = "no-store"
    return {"required": await c.first_run.is_open(), "allowed_here": at_home(request, c)}


@router.post("/setup/admin", response_model=S.AuthTokens, tags=["setup"], dependencies=[limited("setup")])
async def setup_admin(body: S.SetupAdmin, request: Request, response: Response, c: C) -> dict[str, Any]:
    """Choose the owner's name and password, once, from the home network, and be signed in as the owner."""
    response.headers["Cache-Control"] = "no-store"
    if not at_home(request, c):
        # Before anything is looked up: a fresh server on the internet is not anybody's to take.
        raise Forbidden("Finish setting up from a device on the home network", code="home_network_only")
    profile = await c.first_run.claim(body.name, body.password)
    tokens = await c.auth.issue(profile, meta=session_meta(request))
    return await tokens_out(c, profile, tokens)


@router.get("/setup/public-address", response_model=S.SetupPublicAddress, tags=["setup"])
async def setup_public_address(response: Response, c: C, p: Admin) -> dict[str, Any]:
    """The household's internet address, looked up now, for the wizard to show before the owner
    chooses whether it counts as home (``home_public_address``). Looking it up changes nothing."""
    response.headers["Cache-Control"] = "private, no-store"
    return {
        "address": await c.public_address.refresh(),
        "counted_as_home": bool(c.app_settings.get("home_public_address")),
    }
