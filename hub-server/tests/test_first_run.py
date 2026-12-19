"""First-run setup (/setup): a fresh server's owner chooses their name and password in the web app,
once, from the home network, instead of digging the generated password out of the log."""

from __future__ import annotations

import asyncio
import logging
import re
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any

import httpx
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select

from app.container import Container, build_container
from app.infra.cache import MemoryCache
from app.infra.models import AuditLog, Setting
from app.infra.settings import AppSettings
from app.main import create_app
from app.services.first_run import SETUP_KEY
from tests.conftest import http_factory
from tests.test_public_address import OURS, Lookup
from tests.test_remote_access import AWAY, HOME

PASSWORD = "maple-kettle-harbour-42"


@pytest.fixture
def settings(settings: AppSettings) -> AppSettings:
    # A fresh install as the README starts it: no ADMIN_PASSWORD, no Google.
    return settings.model_copy(update={"admin_password": None})


@asynccontextmanager
async def running(settings: AppSettings) -> AsyncIterator[tuple[FastAPI, Container]]:
    c = build_container(settings, http_factory=http_factory, cache=MemoryCache())
    app = create_app(settings, container=c, start_background=False)
    async with app.router.lifespan_context(app):
        yield app, c


@asynccontextmanager
async def browser(app: FastAPI, address: str = HOME, **headers: str) -> AsyncIterator[AsyncClient]:
    transport = ASGITransport(app=app, client=(address, 40000))
    async with AsyncClient(transport=transport, base_url="http://hub.test", headers=headers) as client:
        yield client


@pytest.fixture
async def fresh(settings: AppSettings, caplog: pytest.LogCaptureFixture) -> AsyncIterator[tuple[FastAPI, Container]]:
    with caplog.at_level(logging.WARNING, logger="streamhub.bootstrap"):
        async with running(settings) as hub:
            yield hub


def bootstrap_line(caplog: pytest.LogCaptureFixture) -> str:
    # The first boot logs it while the ``fresh`` fixture starts the hub (pytest's setup phase), or, for a
    # hub a test starts itself, during the test.
    records = [*caplog.get_records("setup"), *caplog.records]
    lines = [r.getMessage() for r in records if "Generated admin password" in r.getMessage()]
    assert len(lines) == 1, lines
    return lines[0]


def logged_password(caplog: pytest.LogCaptureFixture) -> str:
    found = re.search(r"\(shown once\): (\S+)$", bootstrap_line(caplog))
    assert found is not None
    return found.group(1)


async def status(client: AsyncClient) -> dict[str, Any]:
    r = await client.get("/api/v1/setup")
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "no-store"
    body: dict[str, Any] = r.json()
    return body


async def claim(client: AsyncClient, name: str = "Ryan", password: str = PASSWORD) -> httpx.Response:
    return await client.post("/api/v1/setup/admin", json={"name": name, "password": password})


async def owner_login(client: AsyncClient, password: str) -> httpx.Response:
    profiles = (await client.get("/api/v1/profiles")).json()
    owner = next(p for p in profiles if p["is_admin"])
    return await client.post("/api/v1/auth/login", json={"profile_id": owner["id"], "password": password})


# ---------------------------------------------------------------- the one claim
async def test_the_first_claim_names_the_owner_signs_them_in_and_closes_setup(
    fresh: tuple[FastAPI, Container], caplog: pytest.LogCaptureFixture
) -> None:
    app, c = fresh
    generated = logged_password(caplog)
    # The log still carries the password for a headless setup, and points at the easier way.
    assert "setup wizard" in bootstrap_line(caplog)
    async with browser(app) as client:
        assert await status(client) == {"required": True, "allowed_here": True}
        r = await claim(client, name="  Ryan   Walker ")
        assert r.status_code == 200, r.text
        assert r.headers["cache-control"] == "no-store"
        body = r.json()
        assert body["profile"]["name"] == "Ryan Walker" and body["profile"]["is_admin"] is True
        # The answer is a session: the wizard goes on to add sources with it.
        auth = {"Authorization": f"Bearer {body['access_token']}"}
        assert (await client.get("/api/v1/sources", headers=auth)).status_code == 200
        me = (await client.get("/api/v1/auth/me", headers=auth)).json()
        assert me["user"]["display_name"] == "Ryan Walker" and "system.manage" in me["permissions"]

        assert await status(client) == {"required": False, "allowed_here": True}
        again = await claim(client, name="Someone Else")
        assert again.status_code == 409 and again.json()["code"] == "setup_closed"
        # The chosen password signs the owner in at home; the logged one no longer does.
        assert (await owner_login(client, PASSWORD)).status_code == 200
        assert (await owner_login(client, generated)).status_code == 401
    async with c.db.session() as s:
        assert await s.get(Setting, SETUP_KEY) is None
        rows = (await s.execute(select(AuditLog).where(AuditLog.action == "setup.owner_claim"))).scalars().all()
    assert [r.target_user_id for r in rows] == [me["user"]["id"]]


async def test_two_claims_at_once_have_one_winner(fresh: tuple[FastAPI, Container]) -> None:
    app, _ = fresh
    async with browser(app) as client:
        first, second = await asyncio.gather(
            claim(client, name="First", password="first-household-pass"),
            claim(client, name="Second", password="second-household-pass"),
        )
        assert sorted([first.status_code, second.status_code]) == [200, 409]
        won, lost = (first, second) if first.status_code == 200 else (second, first)
        assert lost.json()["code"] == "setup_closed"
        # Whoever won owns the server, with their own password and nobody else's.
        mine, theirs = ("first", "second") if won is first else ("second", "first")
        signed_in = await owner_login(client, f"{mine}-household-pass")
        assert signed_in.json()["profile"]["name"] == won.json()["profile"]["name"] == mine.title()
        assert (await owner_login(client, f"{theirs}-household-pass")).status_code == 401


async def test_signing_in_with_the_logged_password_closes_setup(
    fresh: tuple[FastAPI, Container], caplog: pytest.LogCaptureFixture
) -> None:
    app, _ = fresh
    async with browser(app) as client:
        # Headless: the owner used the password from the log. Nobody else on the Wi-Fi may now take over.
        assert (await owner_login(client, logged_password(caplog))).status_code == 200
        assert (await status(client))["required"] is False
        r = await claim(client)
        assert r.status_code == 409 and r.json()["code"] == "setup_closed"


async def test_a_restart_before_the_claim_keeps_setup_open_and_after_it_never_reopens(settings: AppSettings) -> None:
    async with running(settings) as (app, _), browser(app) as client:
        assert (await status(client))["required"] is True
    async with running(settings) as (app, _), browser(app) as client:
        assert (await status(client))["required"] is True
        assert (await claim(client)).status_code == 200
    async with running(settings) as (app, _), browser(app) as client:
        assert (await status(client))["required"] is False
        assert (await claim(client)).status_code == 409


# ---------------------------------------------------------------- only from home
async def test_a_claim_from_away_from_home_is_refused(fresh: tuple[FastAPI, Container]) -> None:
    app, _ = fresh
    async with browser(app, AWAY) as client:
        assert await status(client) == {"required": True, "allowed_here": False}
        r = await claim(client)
        assert r.status_code == 403 and r.json()["code"] == "home_network_only"
    # Behind the trusted proxy (127.0.0.1) the client it forwards for is what counts.
    async with browser(app, "127.0.0.1", **{"X-Forwarded-For": AWAY}) as client:
        assert (await claim(client)).status_code == 403
    # A proxy that is not trusted hides the real client: unknown is not home, however private its own address.
    async with browser(app, "172.18.0.7", **{"X-Forwarded-For": HOME}) as client:
        assert (await status(client))["allowed_here"] is False
        assert (await claim(client)).status_code == 403
    # Still open for the household.
    async with browser(app) as client:
        assert (await status(client))["required"] is True
        assert (await claim(client)).status_code == 200


# ---------------------------------------------------------------- what is accepted
@pytest.mark.parametrize(
    ("name", "password", "code"),
    [
        ("Ryan", "short", "weak_password"),
        ("Ryan", "password123", "weak_password"),
        ("   ", PASSWORD, "invalid_name"),
        ("x" * 41, PASSWORD, "invalid_name"),
    ],
)
async def test_the_password_rules_hold_and_a_refusal_spends_nothing(
    fresh: tuple[FastAPI, Container], name: str, password: str, code: str
) -> None:
    app, _ = fresh
    async with browser(app) as client:
        r = await claim(client, name=name, password=password)
        assert r.status_code == 400 and r.json()["code"] == code, r.text
        assert (await status(client))["required"] is True
        assert (await claim(client)).status_code == 200


async def test_setup_is_never_open_where_the_owner_proves_themselves_another_way(settings: AppSettings) -> None:
    # A preset ADMIN_PASSWORD.
    preset = settings.model_copy(update={"admin_password": "preset-admin-password"})
    async with running(preset) as (app, _), browser(app) as client:
        assert (await status(client))["required"] is False
        assert (await claim(client)).status_code == 409
    # GOOGLE_AUTH_REQUIRED from the first boot.
    google = settings.model_copy(update={"google_auth_required": True, "config_dir": settings.config_dir / "google"})
    async with running(google) as (app, c), browser(app) as client:
        assert (await status(client))["required"] is False
        assert (await claim(client)).status_code == 409
        async with c.db.session() as s:
            assert await s.get(Setting, SETUP_KEY) is None


async def test_google_required_later_shuts_the_window(fresh: tuple[FastAPI, Container]) -> None:
    app, c = fresh
    c.settings.google_auth_required = True
    async with browser(app) as client:
        assert (await status(client))["required"] is False
        assert (await claim(client)).status_code == 409


# ---------------------------------------------------------------- the wizard's public-address step
async def test_the_public_address_step_looks_up_without_switching_anything_on(
    fresh: tuple[FastAPI, Container],
) -> None:
    app, c = fresh
    lookup = Lookup()
    c.public_address._client_factory = lookup.factory
    async with browser(app) as client:
        assert (await client.get("/api/v1/setup/public-address")).status_code == 401
        tokens = (await claim(client)).json()
        auth = {"Authorization": f"Bearer {tokens['access_token']}"}
        r = await client.get("/api/v1/setup/public-address", headers=auth)
        assert r.status_code == 200 and r.json() == {"address": OURS, "counted_as_home": False}
        assert c.app_settings.get("home_public_address") is False
        assert (
            await client.patch("/api/v1/settings", headers=auth, json={"home_public_address": True})
        ).status_code == 200
        assert (await client.get("/api/v1/setup/public-address", headers=auth)).json()["counted_as_home"] is True
