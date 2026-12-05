"""Play on another device: any signed-in browser can receive, and one call connects and loads.

The receiver resolves the title itself, under its own session; the hub only relays the choice.
"""

from __future__ import annotations

from typing import Any
from uuid import uuid4

import httpx
import pytest
from sqlalchemy import select

from app.infra.models import AuthSession
from tests.conftest import Api
from tests.people import member, sign_in
from tests.test_for_you_cast import library

Headers = dict[str, str]


async def cast(api: Api, headers: Headers, method: str, path: str, **kw: Any) -> httpx.Response:
    return await api.client.request(method, "/api/v1/cast" + path, headers=headers, **kw)


async def devices(api: Api, monkeypatch: pytest.MonkeyPatch, count: int = 2) -> list[Headers]:
    """``count`` browsers signed in to the owner's account (sessions kind ``browser``)."""
    await library(api)

    async def options(profile_id: str, ref: str, source: str | None, probe: bool = True) -> dict[str, Any]:
        return {"options": [{"variant_id": "v1"}]}

    monkeypatch.setattr(api.c.playback, "options", options)
    out: list[Headers] = []
    for _ in range(count):
        await api.login_admin()
        out.append(dict(api.headers))
        async with api.c.db.session() as s:
            row = await s.scalar(select(AuthSession).order_by(AuthSession.created_at.desc()))
            assert row is not None
            row.kind = "browser"
            row.label = "Chrome on Windows"
            await s.commit()
    return out


async def test_a_browser_advertises_itself_with_its_kind_and_name(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    phone, xbox = await devices(api, monkeypatch)
    sync = {"enabled": True, "name": "Xbox", "kind": "xbox", "auto_accept": True}
    assert (await cast(api, xbox, "POST", "/receiver/sync", json=sync)).is_success
    [target] = (await cast(api, phone, "GET", "/targets")).json()["targets"]
    assert (target["name"], target["kind"], target["online"], target["asks_first"]) == ("Xbox", "xbox", True, False)
    # A device never lists itself, and stops being listed once it says it has gone.
    assert (await cast(api, xbox, "GET", "/targets")).json()["targets"] == []
    assert (await cast(api, xbox, "POST", "/receiver/sync", json={"enabled": False})).is_success
    assert (await cast(api, phone, "GET", "/targets")).json()["targets"] == []
    # Unknown kinds are refused rather than guessed.
    bad = await cast(api, xbox, "POST", "/receiver/sync", json={**sync, "kind": "fridge"})
    assert bad.status_code == 422


async def test_play_on_connects_loads_and_the_phone_becomes_the_remote(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    phone, xbox = await devices(api, monkeypatch)
    receiver = {"enabled": True, "name": "Xbox", "kind": "xbox", "auto_accept": True}
    await cast(api, xbox, "POST", "/receiver/sync", json=receiver)
    [target] = (await cast(api, phone, "GET", "/targets")).json()["targets"]
    body = {
        "target_id": target["id"],
        "request_id": str(uuid4()),
        "id": "lib:s:drama",
        "variant_id": "v1",
        "audio_track": 1,
        "position_ms": 65_000,
    }
    started = await cast(api, phone, "POST", "/play", json=body)
    assert started.status_code == 200, started.text
    state = started.json()
    assert state["seq"] == 1 and state["session"]["status"] == "connected"
    assert state["session"]["target_name"] == "Xbox"
    # The same request again is the same load, not a second one.
    assert (await cast(api, phone, "POST", "/play", json=body)).json()["seq"] == 1
    key = state["session"]["id"]
    delivered = (await cast(api, xbox, "POST", "/receiver/sync", json={**receiver, "session_id": key})).json()
    command = delivered["command"]
    assert (
        command["action"],
        command["id"],
        command["variant_id"],
        command["audio_track"],
        command["position_ms"],
    ) == (
        "load",
        "lib:s:drama",
        "v1",
        1,
        65_000,
    )
    playing = {"id": "lib:s:drama", "title": "Drama", "playing": True, "position_ms": 65_000, "duration_ms": 6_000_000}
    acked = {**receiver, "session_id": key, "ack": 1, "playback": playing}
    assert (await cast(api, xbox, "POST", "/receiver/sync", json=acked)).json()["command"] is None
    session = (await cast(api, phone, "GET", "/session")).json()["session"]
    assert session["last_ack"] == 1 and session["playback"]["playing"] is True
    # The remote's transport controls reach the receiver.
    pause = {"session_id": key, "action": "pause", "request_id": str(uuid4())}
    assert (await cast(api, phone, "POST", "/commands", json=pause)).json() == {"seq": 2}
    seek = {"session_id": key, "action": "seek", "request_id": str(uuid4()), "position_ms": 120_000}
    assert (await cast(api, phone, "POST", "/commands", json=seek)).json() == {"seq": 3}
    nxt = (await cast(api, xbox, "POST", "/receiver/sync", json={**receiver, "session_id": key})).json()["command"]
    assert nxt["action"] == "pause" and nxt["id"] == "lib:s:drama"


async def test_a_receiver_that_asks_first_holds_the_load_until_allowed(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    phone, tv = await devices(api, monkeypatch)
    receiver = {"enabled": True, "name": "Lounge", "kind": "desktop"}
    await cast(api, tv, "POST", "/receiver/sync", json=receiver)
    [target] = (await cast(api, phone, "GET", "/targets")).json()["targets"]
    assert target["asks_first"] is True
    body = {"target_id": target["id"], "request_id": str(uuid4()), "id": "lib:s:drama"}
    state = (await cast(api, phone, "POST", "/play", json=body)).json()
    assert state["session"]["status"] == "pending"
    key = state["session"]["id"]
    held = (await cast(api, tv, "POST", "/receiver/sync", json={**receiver, "session_id": key})).json()
    assert held["session"]["status"] == "pending" and held["command"] is None
    assert (
        await cast(api, tv, "POST", "/receiver/decision", json={"session_id": key, "accept": True})
    ).status_code == 204
    after = (await cast(api, tv, "POST", "/receiver/sync", json={**receiver, "session_id": key})).json()
    assert after["command"]["action"] == "load" and after["command"]["id"] == "lib:s:drama"


async def test_play_on_takes_the_receiver_over_and_drops_the_previous_one(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    phone, laptop, xbox, desk = await devices(api, monkeypatch, 4)
    for headers, name in ((xbox, "Xbox"), (desk, "Desk")):
        await cast(api, headers, "POST", "/receiver/sync", json={"enabled": True, "name": name, "auto_accept": True})
    targets = {t["name"]: t["id"] for t in (await cast(api, phone, "GET", "/targets")).json()["targets"]}
    play = lambda target: {"target_id": targets[target], "request_id": str(uuid4()), "id": "lib:s:drama"}  # noqa: E731
    assert (await cast(api, laptop, "POST", "/play", json=play("Xbox"))).status_code == 200
    # Another of the account's devices chooses the same receiver: it changes hands.
    assert (await cast(api, phone, "POST", "/play", json=play("Xbox"))).status_code == 200
    assert (await cast(api, laptop, "GET", "/session")).json()["session"] is None
    assert (await cast(api, phone, "GET", "/session")).json()["session"]["target_name"] == "Xbox"
    # Choosing another receiver lets go of the first.
    assert (await cast(api, phone, "POST", "/play", json=play("Desk"))).status_code == 200
    assert (await cast(api, phone, "GET", "/session")).json()["session"]["target_name"] == "Desk"
    assert {t["name"] for t in (await cast(api, laptop, "GET", "/targets")).json()["targets"]} == {"Xbox", "Desk"}


async def test_play_on_respects_the_sender_s_permissions_and_profile(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    phone, xbox = await devices(api, monkeypatch)
    await cast(api, xbox, "POST", "/receiver/sync", json={"enabled": True, "name": "Xbox", "auto_accept": True})
    [target] = (await cast(api, phone, "GET", "/targets")).json()["targets"]
    # An adult row the sender may not open is refused before anything reaches the receiver.
    refused = await cast(
        api,
        phone,
        "POST",
        "/play",
        json={"target_id": target["id"], "request_id": str(uuid4()), "id": "lib:s:restricted"},
    )
    assert refused.status_code in (403, 404), refused.text
    assert (await cast(api, phone, "GET", "/session")).json()["session"] is None
    # Another person's devices are never offered, nor reachable by id.
    other = await member(api, "family", "Other")
    again = await sign_in(api, {"id": other.id, "profile_id": other.profile_id})
    assert (await again.get("/cast/targets")).json()["targets"] == []
    stranger = await again.post(
        "/cast/play", json={"target_id": target["id"], "request_id": str(uuid4()), "id": "lib:s:drama"}
    )
    assert stranger.status_code in (403, 404)
