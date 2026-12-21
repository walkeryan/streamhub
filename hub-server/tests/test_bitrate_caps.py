"""Home and away bit rate caps: the server holds playback to a cap for where the request comes from,
never above what the client asked for, and Tailscale's range is away for them unless told otherwise.

ffprobe is stubbed as in ``test_web_vod.py``; nothing here opens a stream.
"""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select

from app.infra.models import Source, Title
from app.services.media_info import cap_height, held_to_cap, within_cap
from app.services.network import DEFAULT_HOME_NETWORKS, OVERLAY_NETWORK, from_home, is_home
from tests.conftest import FIXTURES, Api, add_m3u
from tests.test_quality_cap import UHD, film
from tests.test_web_vod import MANAGER, FakeProbe, add_film, grant_of, probe

HOME, AWAY, TAILSCALE = "192.168.1.20", "203.0.113.9", "100.101.12.7"
# A 1080p H.264 film in Matroska at 12 Mbit/s: a browser gets its video copied when nothing caps it.
REMUX = probe("h264", "yuv420p", bit_rate=12_000_000)


# ---------------------------------------------------------------- the rule
def test_a_cap_picks_the_tallest_quality_that_fits() -> None:
    assert [cap_height(kbps) for kbps in (1400, 2000, 2800, 4000, 5000, 8000, 24999, 25000, 80000)] == [
        480,
        480,
        720,
        720,
        1080,
        1080,
        1080,
        2160,
        2160,
    ]


def test_a_cap_lowers_the_request_and_never_raises_it() -> None:
    # No cap: the request as it came.
    assert within_cap(None, None, None) == (None, None) and within_cap(2160, 15000, None) == (2160, 15000)
    # The height comes down to the cap's quality; a rate the client named comes down to the cap.
    assert within_cap(None, None, 4000) == (720, None)
    assert within_cap(2160, 15000, 8000) == (1080, 8000)
    # A lower quality or rate asked for is kept.
    assert within_cap(480, 3000, 8000) == (480, 3000)
    assert within_cap(720, None, 8000) == (720, None)
    # A cap high enough for 4K leaves a request that names no height as it was.
    assert within_cap(None, None, 30000) == (None, None) and within_cap(1080, None, 30000) == (1080, None)


def test_a_transcode_is_held_to_the_cap() -> None:
    # Its rate already fits: unchanged, so nothing else about the stream changes either.
    assert held_to_cap(720, None, 4000) is None and held_to_cap(None, 3000, 8000) == 3000
    # An uncapped transcode (8000 kbit/s) or a quality's own rate above the cap: the cap.
    assert held_to_cap(None, None, 6000) == 6000 and held_to_cap(1080, None, 4000) == 4000
    assert held_to_cap(2160, 25000, 8000) == 8000
    assert held_to_cap(None, None, None) is None and held_to_cap(1080, 12000, None) == 12000


def test_tailscale_can_be_counted_as_away() -> None:
    assert is_home(TAILSCALE, DEFAULT_HOME_NETWORKS)  # who may use the server from where: as it was
    assert not is_home(TAILSCALE, DEFAULT_HOME_NETWORKS, OVERLAY_NETWORK)
    # Every other home range stays home, and an address outside stays away.
    for inside in (HOME, "10.0.0.4", "127.0.0.1", "fd00::5"):
        assert is_home(inside, DEFAULT_HOME_NETWORKS, OVERLAY_NETWORK), inside
    assert not is_home(AWAY, DEFAULT_HOME_NETWORKS, OVERLAY_NETWORK)
    # Also when the owner listed a Tailscale address of their own, and behind a trusted proxy.
    assert not is_home(TAILSCALE, f"{DEFAULT_HOME_NETWORKS},{TAILSCALE}", OVERLAY_NETWORK)
    forwarded = {"x-forwarded-for": TAILSCALE}
    assert from_home("127.0.0.1", forwarded, "127.0.0.1", DEFAULT_HOME_NETWORKS)
    assert not from_home("127.0.0.1", forwarded, "127.0.0.1", DEFAULT_HOME_NETWORKS, away=OVERLAY_NETWORK)


# ---------------------------------------------------------------- settings
async def test_the_caps_and_the_switch_are_settings(api: Api) -> None:
    got = (await api.get("/settings")).json()
    # Nothing is capped by default, and Tailscale is away.
    assert (got["home_max_bitrate_kbps"], got["away_max_bitrate_kbps"], got["tailscale_is_home"]) == (None, None, False)
    changed = await api.patch(
        "/settings", json={"home_max_bitrate_kbps": 40000, "away_max_bitrate_kbps": 8000, "tailscale_is_home": True}
    )
    assert changed.status_code == 200, changed.text
    body = changed.json()
    assert (body["home_max_bitrate_kbps"], body["away_max_bitrate_kbps"], body["tailscale_is_home"]) == (
        40000,
        8000,
        True,
    )
    # Leaving a field out keeps it; null is no cap.
    cleared = (await api.patch("/settings", json={"home_max_bitrate_kbps": None})).json()
    assert (cleared["home_max_bitrate_kbps"], cleared["away_max_bitrate_kbps"]) == (None, 8000)
    for bad in (0, 1399, 80001, "fast", True, 8000.5):
        refused = await api.patch("/settings", json={"away_max_bitrate_kbps": bad})
        assert refused.status_code == 422, (bad, refused.text)
    assert (await api.patch("/settings", json={"tailscale_is_home": "yes"})).status_code == 422
    assert (await api.get("/settings")).json()["away_max_bitrate_kbps"] == 8000


# ---------------------------------------------------------------- resolve
@asynccontextmanager
async def from_address(api: Api, peer: str) -> AsyncIterator[AsyncClient]:
    """A client whose connection comes from ``peer``."""
    app = api.client._transport.app  # type: ignore[attr-defined]
    async with AsyncClient(transport=ASGITransport(app=app, client=(peer, 40000)), base_url="http://hub.test") as c:
        yield c


async def resolve(api: Api, peer: str, **body: Any) -> dict[str, Any]:
    body = {"id": "lib:iptv:7", "recovery_generation": api.c.proxy.recovery_epoch, **body}
    async with from_address(api, peer) as client:
        r = await client.post("/api/v1/playback/resolve", json=body, headers=api.headers)
    assert r.status_code == 200, r.text
    return dict(r.json())


def plan(api: Api, d: dict[str, Any]) -> tuple[Any, ...]:
    grant = grant_of(api, d)
    return grant.vod_video, grant.max_height, grant.max_kbps


async def test_without_caps_home_and_away_play_as_before(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(REMUX)
    for peer in (HOME, AWAY, TAILSCALE):
        d = await resolve(api, peer)
        assert plan(api, d) == ("copy", None, None), peer
        assert d["media_info"]["delivery"] == "remux" and "max_bitrate_kbps" not in d["media_info"]


async def test_home_gets_the_home_cap_and_away_the_away_cap(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(REMUX)
    await api.patch("/settings", json={"home_max_bitrate_kbps": 20000, "away_max_bitrate_kbps": 6000})
    # At home the 12 Mbit/s film fits under 20 Mbit/s: its video is copied as before.
    assert plan(api, await resolve(api, HOME)) == ("copy", None, None)
    # Away it does not fit under 6 Mbit/s: it is transcoded at its own size and held to the cap.
    away = await resolve(api, AWAY)
    assert plan(api, away) == ("transcode", None, 6000)
    info = away["media_info"]
    assert (info["delivery"], info["max_bitrate_kbps"], info["output_height"]) == ("transcode", 6000, 1080)
    # A lower away cap is a lower quality, at that quality's own rate.
    await api.patch("/settings", json={"away_max_bitrate_kbps": 4000})
    lower = await resolve(api, AWAY)
    assert plan(api, lower) == ("transcode", 720, None)
    assert (lower["media_info"]["max_height"], lower["media_info"]["output_height"]) == (720, 720)
    # A home cap applies at home too: a 4K film over it comes down to 1080p.
    api.c.playback._probe_retry.clear()
    async with api.c.db.session() as session:
        row = (await session.execute(select(Title).where(Title.source_id == "iptv"))).scalar_one()
        row.extra = {"ext": "mkv"}
        await session.commit()
    api.c.playback.probe = FakeProbe(film(UHD, bit_rate=40_000_000))
    assert plan(api, await resolve(api, HOME)) == ("transcode", 1080, None)


async def test_a_client_asking_for_less_keeps_its_lower_value(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(REMUX)
    await api.patch("/settings", json={"away_max_bitrate_kbps": 6000})
    assert plan(api, await resolve(api, AWAY, max_height=480)) == ("transcode", 480, None)
    # Asking for more than the cap gets the cap's quality, not more.
    assert plan(api, await resolve(api, AWAY, max_height=1080)) == ("transcode", None, 6000)


async def test_tailscale_is_away_unless_it_is_counted_as_home(api: Api) -> None:
    await add_film(api)
    api.c.playback.probe = FakeProbe(REMUX)
    await api.patch("/settings", json={"away_max_bitrate_kbps": 6000})
    assert plan(api, await resolve(api, TAILSCALE)) == ("transcode", None, 6000)
    await api.patch("/settings", json={"tailscale_is_home": True})
    assert plan(api, await resolve(api, TAILSCALE)) == ("copy", None, None)
    assert plan(api, await resolve(api, AWAY)) == ("transcode", None, 6000)  # only Tailscale moved


async def test_a_tv_s_converted_form_is_held_to_the_cap(api: Api) -> None:
    await api.accept_disclaimer()
    key = "lib:library:7"
    async with api.c.db.session() as session:
        config = api.c.crypto.encrypt_json({"server_url": MANAGER, "token": "fixture"})
        session.add(Source(id="library", type="plex", name="Library", config_enc=config))
        extra = {"part_key": "/library/parts/7/file.mkv", "container": "mkv"}
        session.add(Title(source_id="library", ext_id="7", kind="movie", title="The Mill", extra=extra))
        await session.commit()
    api.c.playback.probe = FakeProbe(film())
    await api.patch("/settings", json={"away_max_bitrate_kbps": 6000})
    tv = {"id": key, "client": "android_tv", "variant_id": key, "source_id": "library", "prefer_hls": True}
    # A rate under the cap is the TV's own; one over it comes down to the cap.
    assert plan(api, await resolve(api, AWAY, **tv, max_height=1080, max_bitrate_kbps=3000)) == (
        "transcode",
        1080,
        3000,
    )
    assert plan(api, await resolve(api, AWAY, **tv, max_height=2160, max_bitrate_kbps=25000)) == (
        "transcode",
        1080,
        6000,
    )
    # At home nothing caps it: the TV's choice stands.
    assert plan(api, await resolve(api, HOME, **tv, max_height=1080, max_bitrate_kbps=12000)) == (
        "transcode",
        1080,
        12000,
    )


@pytest.mark.parametrize("peer", [HOME, AWAY])
async def test_a_channel_is_left_alone(api: Api, peer: str) -> None:
    await api.patch("/settings", json={"home_max_bitrate_kbps": 2000, "away_max_bitrate_kbps": 2000})
    await add_m3u(api, FIXTURES / "sample.m3u")
    channel = (await api.get("/channels")).json()["channels"][0]
    live = await resolve(api, peer, id=channel["id"])
    assert live["live"] is True and "max_height" not in (live["media_info"] or {})
