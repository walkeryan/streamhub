"""Direct addresses: where a player may fetch video without the tunnel, and proof such an address is this hub."""

from __future__ import annotations

import hashlib
import hmac

import pytest

from app.services.settings_service import clean_direct_addresses
from tests.conftest import Api
from tests.people import member

NONCE = "0123456789abcdef0123456789abcdef"


def test_clean_direct_addresses() -> None:
    assert clean_direct_addresses(None) == []
    assert clean_direct_addresses(["http://192.168.1.10:8787/", " HTTPS://Direct.Example.com:32500 "]) == [
        "http://192.168.1.10:8787",
        "https://direct.example.com:32500",
    ]
    assert clean_direct_addresses(["http://a:1", "http://a:1"]) == ["http://a:1"]
    for bad in (
        "192.168.1.10:8787",
        ["ftp://a"],
        ["http://user:pw@a"],
        ["http://a/path"],
        ["http://a?x=1"],
        ["http://"],
        ["http://a:1", "http://b:1", "http://c:1", "http://d:1", "http://e:1"],
    ):
        with pytest.raises(ValueError):
            clean_direct_addresses(bad)


async def test_direct_addresses_is_the_administrators_setting(api: Api) -> None:
    kid = await member(api, "kid", "Kid")
    assert (await api.get("/settings")).json()["direct_addresses"] == []
    assert (await kid.get("/settings")).json()["direct_addresses"] is None
    changed = await api.patch("/settings", json={"direct_addresses": ["http://192.168.1.10:8787/"]})
    assert changed.status_code == 200 and changed.json()["direct_addresses"] == ["http://192.168.1.10:8787"]
    assert (await api.patch("/settings", json={"direct_addresses": ["http://a/b"]})).status_code == 400
    assert (await kid.req("PATCH", "/settings", json={"direct_addresses": []})).status_code == 403
    # Any signed-in player is told where to try, whoever set it.
    told = (await kid.get("/connections")).json()
    assert told["direct"] == ["http://192.168.1.10:8787"] and len(told["probe_key"]) == 64
    assert (await api.patch("/settings", json={"direct_addresses": None})).json()["direct_addresses"] == []
    assert (await kid.get("/connections")).json()["direct"] == []


async def test_connections_needs_a_session_and_the_probe_does_not(api: Api) -> None:
    assert (await api.client.get("/api/v1/connections")).status_code == 401
    key = (await api.get("/connections")).json()["probe_key"]
    r = await api.client.get("/api/v1/direct/probe", params={"nonce": NONCE})
    assert r.status_code == 200 and r.headers["cache-control"] == "no-store"
    assert r.json()["answer"] == hmac.new(bytes.fromhex(key), NONCE.encode(), hashlib.sha256).hexdigest()
    other = (await api.client.get("/api/v1/direct/probe", params={"nonce": NONCE[::-1]})).json()["answer"]
    assert other != r.json()["answer"]
    for bad in ("short", "has space 0123456789abcdef", "x" * 65):
        assert (await api.client.get("/api/v1/direct/probe", params={"nonce": bad})).status_code == 422


async def test_the_probe_key_is_not_a_key_to_anything_else(api: Api) -> None:
    key = (await api.get("/connections")).json()["probe_key"]
    assert key != api.c.crypto.jwt_key and key.encode() not in api.c.settings.resolved_secret_key.encode()
