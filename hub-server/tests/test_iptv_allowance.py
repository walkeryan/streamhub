"""The per-user IPTV allowance: live TV on or off, and a cap on concurrent IPTV streams.

Both are limits (``Limits.iptv``, ``Limits.max_iptv_streams``): a role may set them, a user's own
override wins, and resolve and every request made with a stream grant enforce them.
"""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any

import pytest

from app.services.errors import Conflict, Forbidden, ServiceError
from app.services.permissions import Limits, clean_limits, effective_limits, is_wider
from app.services.streams import VALID_TTL_S, StreamRegistry
from tests.conftest import Api
from tests.people import member, sign_in
from tests.test_source_busy import Process
from tests.test_stream_sessions import Clock, channels, clock, ffmpeg, resolve, segment, token_of  # noqa: F401


def test_limits_algebra() -> None:
    assert Limits().iptv is True and Limits().max_iptv_streams is None
    assert clean_limits({"iptv": False, "max_iptv_streams": 2}) == {"iptv": False, "max_iptv_streams": 2}
    assert clean_limits({"max_iptv_streams": None}) == {"max_iptv_streams": None}
    for bad in ({"iptv": "no"}, {"iptv": None}, {"max_iptv_streams": 0}, {"max_iptv_streams": True}):
        with pytest.raises(ServiceError):
            clean_limits(bad)
    # The user's override wins over the role, and null lifts the role's cap.
    role = {"iptv": False, "max_iptv_streams": 1}
    assert effective_limits(role, {}).iptv is False
    assert effective_limits(role, {"iptv": True}).iptv is True
    assert effective_limits(role, {"max_iptv_streams": None}).max_iptv_streams is None
    assert effective_limits({}, {"max_iptv_streams": 3}).max_iptv_streams == 3
    # Handing out live TV, or more of it, is handing out wider access.
    none = frozenset[str]()
    assert is_wider(none, Limits(), none, Limits(iptv=False))
    assert is_wider(none, Limits(max_iptv_streams=3), none, Limits(max_iptv_streams=2))
    assert not is_wider(none, Limits(max_iptv_streams=1), none, Limits())


def principal(**limits: Any) -> Any:
    return Limits(**limits)


async def test_registry_counts_only_iptv_streams_on_other_devices() -> None:
    streams = StreamRegistry()

    def admit(session: str, ref: str, iptv: bool, cap: int | None = 1) -> None:
        streams.admit(
            "u", "p", session, ref, title=ref, kind="channel", client="web", limit=None, iptv=iptv,
            source_id="iptv" if iptv else "plex", iptv_limit=cap,
        )  # fmt: skip

    admit("tv", "ch:1", True)
    admit("phone", "lib:film", False)  # a library film never counts against the IPTV cap
    await streams.require_iptv("u", "tv", principal(max_iptv_streams=1))  # this device: it takes the place
    with pytest.raises(Conflict) as refused:
        await streams.require_iptv("u", "phone", principal(max_iptv_streams=1))
    assert refused.value.code == "user_iptv_limit" and refused.value.extra is not None
    assert refused.value.extra["limit"] == 1 and [a["title"] for a in refused.value.extra["active"]] == ["ch:1"]
    assert "all 1 of your live TV stream" in refused.value.message and "ch:1" in refused.value.message
    await streams.require_iptv("u", "phone", principal(max_iptv_streams=2))
    await streams.require_iptv("u", "phone", principal())
    with pytest.raises(Forbidden) as off:
        await streams.require_iptv("u", "phone", principal(iptv=False))
    assert off.value.code == "iptv_disabled" and off.value.message == "Live TV isn't enabled for your account."
    # A second channel on the same device replaces the first under the cap.
    admit("tv", "ch:2", True)
    assert [r.ref for r in streams.active("u") if r.iptv] == ["ch:2"]
    # A stream that comes back after its record was forgotten is still known to be IPTV.
    assert streams.is_iptv(SimpleNamespace(source_id="iptv")) and not streams.is_iptv(SimpleNamespace(source_id="plex"))


async def test_iptv_switched_off_refuses_live_tv_with_a_clear_message(api: Api) -> None:
    listed = await channels(api)
    viewer = await member(api, "family", "No Live", limits={"iptv": False})
    detail = (await api.get(f"/users/{viewer.id}")).json()
    assert detail["limit_overrides"] == {"iptv": False}
    assert detail["limits"]["iptv"] is False
    refused = await resolve(viewer, listed[0]["id"])
    assert refused.status_code == 403, refused.text
    assert refused.json()["code"] == "iptv_disabled"
    assert refused.json()["message"] == "Live TV isn't enabled for your account."
    # The owner switches it back on: the same device plays (the override goes, the role's default applies).
    assert (await api.patch(f"/users/{viewer.id}", json={"limits": {}})).status_code == 200
    again = await sign_in(api, {"id": viewer.id, "profile_id": viewer.profile_id})
    assert (await resolve(again, listed[0]["id"])).status_code == 200


async def test_iptv_cap_names_what_is_playing_and_leaves_the_total_alone(api: Api, clock: Clock) -> None:  # noqa: F811
    listed = await channels(api)
    tv = await member(api, "family", "Capped", limits={"max_iptv_streams": 1})
    laptop = await sign_in(api, {"id": tv.id, "profile_id": tv.profile_id})
    assert (await api.get(f"/users/{tv.id}")).json()["limits"]["max_streams"] is None
    assert (await resolve(tv, listed[0]["id"])).status_code == 200
    refused = await resolve(laptop, listed[1]["id"])
    assert refused.status_code == 409, refused.text
    body = refused.json()
    assert (body["code"], body["limit"]) == ("user_iptv_limit", 1)
    assert (
        body["message"].startswith("You're using all 1 of your live TV stream") and listed[0]["name"] in body["message"]
    )
    [active] = body["active"]
    assert (active["profile_name"], active["title"], active["kind"]) == ("Capped", listed[0]["name"], "channel")
    # A role can set the cap too; the user's own null lifts it.
    assert (await api.patch(f"/users/{tv.id}", json={"limits": {"max_iptv_streams": None}})).status_code == 200
    tv2 = await sign_in(api, {"id": tv.id, "profile_id": tv.profile_id})
    laptop2 = await sign_in(api, {"id": tv.id, "profile_id": tv.profile_id})
    assert (await resolve(tv2, listed[0]["id"])).status_code == 200
    assert (await resolve(laptop2, listed[1]["id"])).status_code == 200


async def test_a_running_stream_stops_when_live_tv_is_switched_off(
    api: Api,
    ffmpeg: list[Process],  # noqa: F811
    clock: Clock,  # noqa: F811
) -> None:
    listed = await channels(api)
    viewer = await member(api, "family", "Watcher")
    token = None
    for channel in listed:
        r = await resolve(viewer, channel["id"])
        assert r.status_code == 200, r.text
        if r.json()["mode"] == "hls":
            token = token_of(r.json())
            break
    assert token is not None
    assert (await segment(api, token)).status_code == 200
    assert (await api.patch(f"/users/{viewer.id}", json={"limits": {"iptv": False}})).status_code == 200
    clock.now += VALID_TTL_S
    # The grant is stale (the user's limits moved); the fresh resolve the player then makes is refused.
    assert (await segment(api, token)).status_code == 401
    refreshed = await sign_in(api, {"id": viewer.id, "profile_id": viewer.profile_id})
    assert (await resolve(refreshed, listed[0]["id"])).json()["code"] == "iptv_disabled"
    await api.c.proxy.shutdown()


async def test_role_default_and_invite_width(api: Api) -> None:
    roles = (await api.get("/roles")).json()
    family = next(r for r in roles if r["id"] == "family")
    assert family["limits"]["iptv"] is True and family["limits"]["max_iptv_streams"] is None
    r = await api.post(
        "/roles", json={"name": "No IPTV", "permissions": ["watch.library", "watch.live"], "limits": {"iptv": False}}
    )
    assert r.status_code == 201, r.text
    assert r.json()["limits"]["iptv"] is False
    bad = await api.patch(f"/roles/{r.json()['id']}", json={"limits": {"max_iptv_streams": 0}})
    assert bad.status_code in (400, 422)
