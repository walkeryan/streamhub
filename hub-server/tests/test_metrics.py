"""/metrics: off without METRICS_TOKEN, token-only with it, and what it reports."""

from __future__ import annotations

import re
from collections.abc import Iterator
from datetime import timedelta

import pytest

from app.infra.metrics import METRICS, Family, Sample, labels, render
from app.infra.models import SyncRun, utcnow
from app.infra.settings import AppSettings
from app.services.streams import open_failed
from tests.conftest import FIXTURES, Api, add_m3u

TOKEN = "metrics-token-0123456789abcdef"


@pytest.fixture
def settings(settings: AppSettings) -> AppSettings:
    settings.metrics_token = TOKEN
    return settings


@pytest.fixture(autouse=True)
def fresh_counters() -> Iterator[None]:
    METRICS.reset()
    yield
    METRICS.reset()


async def scrape(api: Api) -> dict[str, float]:
    r = await api.client.get("/metrics", headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status_code == 200, r.text
    assert r.headers["content-type"].startswith("text/plain; version=0.0.4")
    assert r.headers["cache-control"] == "no-store"
    found: dict[str, float] = {}
    for line in r.text.splitlines():
        if line and not line.startswith("#"):
            name, value = line.rsplit(" ", 1)
            found[name] = float(value)
    return found


async def test_metrics_are_off_without_a_token(api: Api) -> None:
    api.c.settings.metrics_token = ""
    r = await api.client.get("/metrics", headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status_code == 404 and "METRICS_TOKEN" in r.json()["message"]


async def test_metrics_need_the_token(api: Api) -> None:
    assert (await api.client.get("/metrics")).status_code == 401
    assert (await api.client.get("/metrics", headers={"Authorization": "Bearer wrong"})).status_code == 401
    # A signed-in admin's own token is not the metrics token.
    assert (await api.client.get("/metrics", headers=api.headers)).status_code == 401
    assert (await api.client.get("/metrics", headers={"Authorization": f"bearer {TOKEN}"})).status_code == 200


async def test_metrics_report_syncs_and_their_failures(api: Api) -> None:
    src = await add_m3u(api, FIXTURES / "sample.m3u")
    sid = src["id"]
    got = await scrape(api)
    assert got["streamhub_up"] == 1
    assert got[f'streamhub_source_enabled{{source="{sid}",type="m3u"}}'] == 1
    assert got[f'streamhub_source_error{{source="{sid}",type="m3u"}}'] == 0
    assert got[f'streamhub_sync_last_ok{{job="catalog",source="{sid}"}}'] == 1
    synced = got[f'streamhub_sync_last_success_timestamp_seconds{{job="catalog",source="{sid}"}}']
    assert abs(synced - utcnow().timestamp()) < 120
    assert got["streamhub_sync_running"] == 0

    # Two failures since: the last run is now a failure, and both count; the last success stays.
    async with api.c.db.session() as s:
        for minutes in (10, 5):
            at = utcnow() + timedelta(minutes=minutes)
            s.add(SyncRun(source_id=sid, job="catalog", started_at=at, finished_at=at, status="error", message="x"))
        old = utcnow() - timedelta(days=2)
        s.add(SyncRun(source_id=sid, job="catalog", started_at=old, finished_at=old, status="error", message="x"))
        await s.commit()
    got = await scrape(api)
    assert got[f'streamhub_sync_last_ok{{job="catalog",source="{sid}"}}'] == 0
    assert got[f'streamhub_sync_failures_24h{{job="catalog",source="{sid}"}}'] == 2
    assert got[f'streamhub_sync_last_success_timestamp_seconds{{job="catalog",source="{sid}"}}'] == synced


async def test_metrics_count_streams_that_fail_to_open(api: Api) -> None:
    got = await scrape(api)
    assert not any(k.startswith("streamhub_stream_open_failures_total") for k in got)
    assert got["streamhub_streams_shared_upstreams"] == 0 and got["streamhub_streams_hls_sessions"] == 0
    for _ in range(3):
        await open_failed(api.c, "src1", api.profile_id, ConnectionError("refused"), None, "upstream unavailable")
    got = await scrape(api)
    assert got['streamhub_stream_open_failures_total{reason="upstream",source="src1"}'] == 3


async def test_the_page_lists_nothing_a_viewer_typed(api: Api) -> None:
    await add_m3u(api, FIXTURES / "sample.m3u", name="My Secret Provider")
    r = await api.client.get("/metrics", headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status_code == 200 and "My Secret Provider" not in r.text


def test_render_escapes_label_values_and_writes_numbers_plainly() -> None:
    text = render(
        [
            Family("x_total", "counter", "Things.", (Sample("x_total", 3, labels(a='q"u\\o\nte')),)),
            Family("y", "gauge", "A gauge.", (Sample("y", 1.5), Sample("y", float("nan"), labels(b="c")))),
        ]
    )
    assert text == (
        "# HELP x_total Things.\n# TYPE x_total counter\n"
        'x_total{a="q\\"u\\\\o\\nte"} 3\n'
        "# HELP y A gauge.\n# TYPE y gauge\ny 1.5\n"
        'y{b="c"} NaN\n'
    )
    assert re.fullmatch(r"(?:[^\n]*\n)+", text)
