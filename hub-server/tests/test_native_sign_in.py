"""The TV's native credential: its own way back to the server when the web page it shows cannot answer.

It is minted from a valid access token, bound to that session, and rotates on a counter of its own,
so the web app's refresh rotation never notices it. A sign-out, a revoke or a hand-over ends it with
the session; a replayed copy ends only the native credential, never the web app's session."""

from __future__ import annotations

import time
from datetime import timedelta
from typing import Any

import httpx
import jwt
from sqlalchemy import select

from app.infra.models import AuditLog, AuthSession, utcnow
from app.services.auth import ALG, REFRESH_GRACE_S
from tests.conftest import ADMIN_PASSWORD, Api


def claims(token: str) -> dict[str, Any]:
    decoded: dict[str, Any] = jwt.decode(token, options={"verify_signature": False})
    return decoded


def bearer(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


async def login(api: Api) -> dict[str, Any]:
    r = await api.client.post("/api/v1/auth/login", json={"profile_id": api.profile_id, "password": ADMIN_PASSWORD})
    assert r.status_code == 200, r.text
    body: dict[str, Any] = r.json()
    return body


async def mint(api: Api, access: str) -> httpx.Response:
    return await api.client.post("/api/v1/auth/native-token", headers=bearer(access))


async def renew(api: Api, native: str) -> httpx.Response:
    return await api.client.post("/api/v1/auth/native-refresh", json={"native_token": native})


async def me(api: Api, access: str) -> int:
    return (await api.client.get("/api/v1/auth/me", headers=bearer(access))).status_code


async def native_of(api: Api, tokens: dict[str, Any]) -> str:
    r = await mint(api, tokens["access_token"])
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "private, no-store"
    token: str = r.json()["native_token"]
    return token


async def test_a_native_token_renews_into_access_for_the_same_session(api: Api) -> None:
    tokens = await login(api)
    native = await native_of(api, tokens)
    c, original = claims(native), claims(tokens["access_token"])
    assert c["typ"] == "native" and c["ns"] == 1
    for key in ("sub", "sid", "ver", "uid", "uv"):
        assert c.get(key) == original.get(key), key
    r = await renew(api, native)
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "private, no-store"
    body = r.json()
    # An access token and the next native token; never the web app's refresh token.
    assert "refresh_token" not in body and body["profile"]["id"] == api.profile_id
    assert claims(body["access_token"])["sid"] == original["sid"]
    assert claims(body["native_token"])["ns"] == 2
    assert await me(api, body["access_token"]) == 200


async def test_the_web_apps_refresh_rotation_does_not_notice_it(api: Api) -> None:
    tokens = await login(api)
    native = await native_of(api, tokens)
    for _ in range(3):
        native = (await renew(api, native)).json()["native_token"]
    async with api.c.db.session() as s:
        row = await s.get(AuthSession, claims(tokens["refresh_token"])["sid"])
        assert row is not None and row.refresh_seq == 0 and row.native_seq == 4
    r = await api.client.post("/api/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]})
    assert r.status_code == 200, r.text
    # And the other way round: the web app's refresh leaves the native chain where it was.
    assert (await renew(api, native)).status_code == 200


async def test_a_native_token_is_neither_an_access_nor_a_refresh_token(api: Api) -> None:
    tokens = await login(api)
    native = await native_of(api, tokens)
    assert await me(api, native) == 401
    assert (await api.client.post("/api/v1/auth/refresh", json={"refresh_token": native})).status_code == 401
    assert (await mint(api, native)).status_code == 401
    # Nor does anything else renew as one.
    assert (await renew(api, tokens["refresh_token"])).status_code == 401
    assert (await renew(api, tokens["access_token"])).status_code == 401
    assert (await renew(api, "")).status_code == 401


async def test_a_refresh_token_cannot_mint(api: Api) -> None:
    tokens = await login(api)
    assert (await mint(api, tokens["refresh_token"])).status_code == 401


async def test_signing_out_ends_it(api: Api) -> None:
    tokens = await login(api)
    native = await native_of(api, tokens)
    sid = claims(tokens["access_token"])["sid"]
    assert (await api.client.delete(f"/api/v1/auth/sessions/{sid}", headers=api.headers)).status_code == 204
    r = await renew(api, native)
    assert r.status_code == 401 and r.json()["code"] == "session_revoked"


async def test_a_hand_over_ends_it(api: Api) -> None:
    tokens = await login(api)
    native = await native_of(api, tokens)
    async with api.c.db.session() as s:
        row = await s.get(AuthSession, claims(native)["sid"])
        assert row is not None
        row.generation += 1
        await s.commit()
    r = await renew(api, native)
    assert r.status_code == 401 and r.json()["code"] == "session_revoked"


async def test_the_previous_native_token_is_good_for_a_moment(api: Api) -> None:
    tokens = await login(api)
    first = await native_of(api, tokens)
    second = (await renew(api, first)).json()["native_token"]
    late = await renew(api, first)
    assert late.status_code == 200 and claims(late.json()["native_token"])["ns"] == 2
    assert (await renew(api, second)).status_code == 200


async def test_a_replayed_copy_ends_the_native_chain_and_only_that(api: Api) -> None:
    tokens = await login(api)
    first = await native_of(api, tokens)
    second = (await renew(api, first)).json()["native_token"]
    sid = claims(first)["sid"]
    async with api.c.db.session() as s:
        row = await s.get(AuthSession, sid)
        assert row is not None and row.native_rotated_at is not None
        row.native_rotated_at = utcnow() - timedelta(seconds=REFRESH_GRACE_S + 1)
        await s.commit()
    stolen = await renew(api, first)
    assert stolen.status_code == 401 and stolen.json()["code"] == "native_revoked"
    # The newer copy is out too: one of the two is not this TV.
    assert (await renew(api, second)).status_code == 401
    # The session, and the web app holding it, carry on; the TV mints a new chain from them.
    assert await me(api, tokens["access_token"]) == 200
    refreshed = await api.client.post("/api/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]})
    assert refreshed.status_code == 200
    again = await native_of(api, refreshed.json())
    assert (await renew(api, again)).status_code == 200
    async with api.c.db.session() as s:
        logged = [(a.action, a.detail) for a in (await s.execute(select(AuditLog))).scalars()]
        row = await s.get(AuthSession, sid)
        assert row is not None and row.revoked_at is None
    assert ("session.native_reuse", {"kind": "api", "label": None}) in logged
    assert first not in repr(logged)


async def test_minting_again_starts_a_new_chain(api: Api) -> None:
    tokens = await login(api)
    old = await native_of(api, tokens)
    new = await native_of(api, tokens)
    assert claims(new)["ns"] == 2
    assert (await renew(api, new)).status_code == 200
    assert (await renew(api, old)).status_code == 401


async def test_a_forged_counter_matches_nothing(api: Api) -> None:
    tokens = await login(api)
    native = claims(await native_of(api, tokens))
    key = api.c.crypto.jwt_key
    for ns in (True, 0, -1, "1", None, 99):
        forged = jwt.encode({**native, "ns": ns, "exp": int(time.time()) + 600}, key, algorithm=ALG)
        assert (await renew(api, forged)).status_code == 401, ns
