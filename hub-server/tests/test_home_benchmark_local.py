"""Opt-in local /home benchmark on a household-sized catalog; no network or provider credentials.

Run with ``STREAMHUB_HOME_BENCHMARK=1 pytest tests/test_home_benchmark_local.py -s``. The fixture is
an IPTV catalog (40k films and series over 40 categories), two library servers, a streaming service,
300 channels with a guide, and a profile with history, favourites and a watchlist. Metadata is a
local stand-in whose watch-provider lookup takes 80 ms, the order of a real TMDB round trip, so a
provider lookup on the request path shows up in the numbers. It reports the first (cold) request
after the seed and repeated (warm) requests separately.
"""

from __future__ import annotations

import asyncio
import os
from datetime import UTC, datetime, timedelta
from time import perf_counter
from typing import Any

import pytest
from sqlalchemy import insert

from app.domain.entities import MetaTitle
from app.infra.models import Channel, ChannelGroup, Favorite, Programme, Progress, Source, Title, Watchlist
from app.services.ids import normalise_title
from tests.conftest import Api

NOW = datetime.now(UTC)
CATEGORIES = ["New Releases"] + [f"Category {i}" for i in range(39)]
PROVIDER_DELAY_S = 0.08


def titles(source: str, kind: str, count: int, *, tmdb_from: int, groups: list[str] | None) -> list[dict[str, Any]]:
    return [
        {
            "source_id": source,
            "ext_id": f"{kind}-{i}",
            "kind": kind,
            "title": f"{source} {kind} {i}",
            "norm_title": normalise_title(f"{source} {kind} {i}"),
            "year": 1990 + i % 35,
            "group_name": groups[i % len(groups)] if groups else None,
            "language": "eng",
            "genres": ["Drama"] if i % 2 else ["Action"],
            "rating": 5.0 + i % 5,
            "tmdb_id": tmdb_from + i if i % 2 else None,
            "poster": f"https://art.example.test/{source}/{kind}-{i}.jpg",
            "backdrop": f"https://art.example.test/{source}/{kind}-{i}-wide.jpg",
            "added_at": NOW - timedelta(minutes=i),
        }
        for i in range(count)
    ]


async def seed(api: Api) -> None:
    enc = api.c.crypto.encrypt_json
    async with api.c.db.session() as s:
        s.add_all(
            [
                Source(id="xt", name="IPTV", type="xtream", config_enc=enc({}), counts={"vod": 30000, "series": 10000}),
                Source(id="plex1", name="Plex", type="plex", config_enc=enc({}), counts={"movie": 3000}),
                Source(id="jf1", name="Jellyfin", type="jellyfin", config_enc=enc({}), counts={"movie": 2000}),
                Source(id="nf", name="Netflix", type="streaming_service", service_key="netflix", config_enc=enc({})),
            ]
        )
        await s.flush()
        rows = (
            titles("xt", "vod", 30000, tmdb_from=100000, groups=CATEGORIES)
            + titles("xt", "series", 10000, tmdb_from=200000, groups=CATEGORIES)
            + titles("plex1", "movie", 3000, tmdb_from=100000, groups=None)
            + titles("jf1", "movie", 2000, tmdb_from=101000, groups=None)
        )
        for start in range(0, len(rows), 2000):
            await s.execute(insert(Title), rows[start : start + 2000])
        s.add(ChannelGroup(id="g", source_id="xt", name="General"))
        await s.flush()
        await s.execute(
            insert(Channel),
            [
                dict(
                    source_id="xt",
                    ext_id=f"c{i}",
                    name=f"Channel {i}",
                    norm_name=f"channel {i}",
                    number=i,
                    group_id="g",
                    group_name="General",
                    language="eng",
                    epg_id=f"epg{i}",
                )
                for i in range(300)
            ],
        )
        await s.execute(
            insert(Programme),
            [
                dict(
                    feed="xt",
                    epg_channel=f"epg{i}",
                    title=f"Show {i}-{j}",
                    start=NOW + timedelta(hours=j - 1),
                    stop=NOW + timedelta(hours=j),
                )
                for i in range(300)
                for j in range(6)
            ],
        )
        for i in range(30):
            s.add(
                Progress(
                    profile_id=api.profile_id, ref_id=f"lib:xt:vod-{i * 7}", position_ms=60_000, duration_ms=5_400_000
                )
            )
        for i in range(40):
            s.add(Favorite(profile_id=api.profile_id, kind="movie", ref_id=f"lib:xt:vod-{i * 11}"))
            s.add(Watchlist(profile_id=api.profile_id, ref_id=f"lib:plex1:movie-{i * 13}"))
        for i in range(10):
            s.add(Favorite(profile_id=api.profile_id, kind="channel", ref_id=f"ch:xt:c{i}"))
        await s.commit()
    await api.patch(f"/profiles/{api.profile_id}", json={"languages": ["eng"]})


def stub_metadata(api: Api, monkeypatch: pytest.MonkeyPatch) -> dict[str, int]:
    calls = {"watch_providers": 0}
    tmdb = api.c.home._meta
    trending = [MetaTitle(100001 + 2 * i, "movie", f"xt vod {1 + 2 * i}", 1991 + (2 * i) % 35) for i in range(20)]

    async def fake_trending(limit: int) -> list[MetaTitle]:
        return trending[:limit]

    async def fake_details(media_type: str, tmdb_id: int) -> MetaTitle | None:
        return None

    async def fake_watch_providers(media_type: str, tmdb_id: int, region: str) -> list[Any]:
        calls["watch_providers"] += 1
        await asyncio.sleep(PROVIDER_DELAY_S)
        return []

    monkeypatch.setattr(type(tmdb), "enabled", property(lambda _self: True))
    monkeypatch.setattr(tmdb, "trending", fake_trending)
    monkeypatch.setattr(tmdb, "details", fake_details)
    monkeypatch.setattr(tmdb, "watch_providers", fake_watch_providers)
    return calls


@pytest.mark.skipif(os.environ.get("STREAMHUB_HOME_BENCHMARK") != "1", reason="opt-in large catalog benchmark")
async def test_home_benchmark(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    started = perf_counter()
    await seed(api)
    calls = stub_metadata(api, monkeypatch)
    print({"seed_seconds": round(perf_counter() - started, 2)}, flush=True)

    timings = []
    first = None
    for _ in range(4):
        start = perf_counter()
        response = await api.get("/home")
        timings.append(round(perf_counter() - start, 3))
        assert response.status_code == 200, response.text
        body = response.json()
        first = first or body
        assert body["rows"] == first["rows"]
    rows = {row["id"]: len(row["tiles"]) for row in first["rows"]}
    print({"rows": rows, "hero": len(first["hero"]), "payload_bytes": len(response.content)}, flush=True)
    print(
        {
            "cold_seconds": timings[0],
            "warm_seconds": timings[1:],
            "provider_lookups": calls["watch_providers"],
        },
        flush=True,
    )
    assert "trending" in rows and "continue_watching" in rows
