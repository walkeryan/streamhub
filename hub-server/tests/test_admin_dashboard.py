"""GET /system/dashboard: who is watching what and how, source health, recent errors (system.manage)."""

from __future__ import annotations

import json
import logging
from datetime import UTC, datetime, timedelta
from typing import Any

from app.infra.logging import RecentErrors, recent_errors, secret_registry
from app.infra.models import Source, SyncRun
from app.services.dashboard import run_health
from app.services.streams import Delivery
from tests.conftest import FIXTURES, Api, add_m3u
from tests.people import member


async def dashboard(api: Api) -> dict[str, Any]:
    r = await api.get("/system/dashboard")
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "private, no-store"
    body: dict[str, Any] = r.json()
    return body


async def test_only_system_managers_see_the_dashboard(api: Api) -> None:
    assert (await api.client.get("/api/v1/system/dashboard")).status_code == 401
    family = await member(api, "family", name="Robin")
    r = await family.get("/system/dashboard")
    assert r.status_code == 403 and r.json()["missing"] == ["system.manage"]
    # users.manage and sources.manage are not enough either: the dashboard is the system's.
    deputy = await member(api, "family", name="Deputy", grants=["users.manage", "sources.manage"])
    r = await deputy.get("/system/dashboard")
    assert r.status_code == 403 and r.json()["missing"] == ["system.manage"]
    granted = await member(api, "family", name="Operator", grants=["system.manage"])
    assert (await granted.get("/system/dashboard")).status_code == 200


async def test_a_stream_is_listed_with_who_where_and_how(api: Api) -> None:
    family = await member(api, "family", name="Robin")
    identity = await api.session_for(family.profile_id)
    record = api.c.streams.admit(
        identity["user_id"],
        family.profile_id,
        identity["session_id"],
        "lib:shelf:film",
        title="Harbour Lights",
        kind="movie",
        client="web",
        limit=None,
        delivery=Delivery.plan(
            "hls",
            video="transcode",
            source_height=2160,
            max_height=1080,
            max_kbps=8000,
            source_id="shelf",
        ),
    )
    api.c.streams.note_address(record.user_id, record.session_id, record.ref, "203.0.113.9", False)
    body = await dashboard(api)
    assert set(body) == {
        "generated_at",
        "sessions",
        "people",
        "sources",
        "errors",
        "errors_dropped",
        "errors_capacity",
    }
    session = next(s for s in body["sessions"] if s["content_id"] == "lib:shelf:film")
    assert session["user_name"] == "Robin" and session["profile_id"] == family.profile_id
    assert session["title"] == "Harbour Lights" and session["kind"] == "movie" and session["client"] == "web"
    assert session["mode"] == "hls" and session["video"] == "transcode" and session["video_codec"] == "h264"
    assert session["height"] == 1080 and session["source_height"] == 2160 and session["max_bitrate_kbps"] == 8000
    assert session["source_id"] == "shelf" and session["address"] == "203.0.113.9" and session["at_home"] is False
    assert session["started_at"] and session["idle_s"] == 0 and session["handoff_service"] is None
    # The auth session id revokes a device: the row's own id names nothing.
    assert identity["session_id"] not in json.dumps(body)

    # An adult title is listed without its name or its id, as everywhere else it is not asked for.
    api.c.streams.admit(
        identity["user_id"],
        family.profile_id,
        identity["session_id"],
        "lib:shelf:private",
        title=None,
        kind="movie",
        client="web",
        limit=None,
        delivery=Delivery.plan("proxy", source_id="shelf"),
    )
    private = next(s for s in (await dashboard(api))["sessions"] if s["mode"] == "proxy")
    assert private["title"] is None and private["content_id"] is None and private["video"] is None

    # Stopped: gone from the list.
    api.c.streams.release(record.user_id, record.session_id, record.ref)
    assert not [s for s in (await dashboard(api))["sessions"] if s["content_id"] == "lib:shelf:film"]


async def test_resolving_records_the_mode_and_the_address(api: Api) -> None:
    await add_m3u(api, FIXTURES / "sample.m3u")
    chs = (await api.get("/channels", params={"language": "all"})).json()["channels"]
    bbc = next(c for c in chs if c["name"] == "BBC One HD")
    tf1 = next(c for c in chs if c["name"] == "TF1")
    assert (await api.post("/playback/resolve", json={"id": bbc["id"], "client": "web"})).json()["mode"] == "direct"
    assert (await api.post("/playback/resolve", json={"id": tf1["id"]})).json()["mode"] == "hls"
    sessions = {s["content_id"]: s for s in (await dashboard(api))["sessions"]}
    assert sessions[bbc["id"]]["mode"] == "direct" and sessions[bbc["id"]]["video"] is None
    # Raw live TS is remuxed: converted, the video copied.
    assert sessions[tf1["id"]]["mode"] == "hls" and sessions[tf1["id"]]["video"] == "copy"
    for s in sessions.values():
        assert s["source_name"] == "Test M3U" and s["title"]
        # The test client connects from loopback, which is a home network.
        assert s["address"] == "127.0.0.1" and s["at_home"] is True
        assert s["device_kind"] == "api"


async def test_a_handoff_is_listed_for_a_while_and_counts_against_nothing(api: Api) -> None:
    me = api.identity()
    api.c.streams.note_handoff(
        me["user_id"],
        api.profile_id,
        me["session_id"],
        "tmdb:movie:603",
        title="The Matrix",
        service="netflix",
        address="192.168.1.20",
        home=True,
    )
    session = next(s for s in (await dashboard(api))["sessions"] if s["mode"] == "handoff")
    assert session["title"] == "The Matrix" and session["handoff_service"] == "netflix"
    assert session["at_home"] is True and session["idle_s"] is None
    assert api.c.streams.active(me["user_id"]) == []
    # Ten minutes on, it is no longer shown.
    clock = api.c.streams.clock
    api.c.streams.clock = lambda: clock() + 601
    try:
        assert not [s for s in (await dashboard(api))["sessions"] if s["mode"] == "handoff"]
    finally:
        api.c.streams.clock = clock


async def test_source_health_counts_failures_in_a_row(api: Api) -> None:
    now = datetime.now(UTC)
    async with api.c.db.session() as s:
        s.add(
            Source(
                id="panel",
                name="Panel",
                type="xtream",
                status="error",
                last_sync=now - timedelta(hours=30),
                last_error="401 from http://panel.invalid/player_api.php?username=alice&password=s3cr3t",
                config_enc=api.c.crypto.encrypt_json({"max_connections": 2}),
            )
        )
        s.add(Source(id="nf", name="Netflix", type="streaming_service", config_enc=api.c.crypto.encrypt_json({})))
        await s.flush()
        for minutes, status in ((90, "ok"), (60, "error"), (30, "error"), (5, "running")):
            started = now - timedelta(minutes=minutes)
            finished = None if status == "running" else started + timedelta(seconds=20)
            s.add(SyncRun(source_id="panel", job="catalog", started_at=started, finished_at=finished, status=status))
        s.add(SyncRun(source_id="panel", job="epg", started_at=now, finished_at=now, status="ok"))
        await s.commit()
    body = await dashboard(api)
    assert [row["id"] for row in body["sources"]] == ["panel"]  # streaming services are not synced
    panel = body["sources"][0]
    assert panel["status"] == "error" and panel["enabled"] is True and panel["syncing"] is False
    assert panel["catalog"]["status"] == "error" and panel["catalog"]["consecutive_failures"] == 2
    assert panel["epg"]["status"] == "ok" and panel["epg"]["consecutive_failures"] == 0
    assert panel["consecutive_failures"] == 2
    assert panel["max_connections"] == 2 and panel["connections_in_use"] == 0
    assert panel["next_sync"] is not None and panel["last_sync"] is not None
    assert "alice" not in panel["last_error"] and "s3cr3t" not in panel["last_error"]


def test_run_health_with_no_runs() -> None:
    assert run_health([]) == {
        "status": None,
        "started_at": None,
        "finished_at": None,
        "message": None,
        "consecutive_failures": 0,
    }


def logger_into(buffer: RecentErrors) -> logging.Logger:
    log = logging.getLogger("tests.dashboard")
    log.propagate = False
    log.setLevel(logging.DEBUG)
    for handler in list(log.handlers):
        log.removeHandler(handler)
    log.addHandler(buffer)
    return log


def test_the_error_list_redacts_secrets() -> None:
    secret_registry.add("registered-plex-token-0001")
    buffer = RecentErrors()
    log = logger_into(buffer)
    log.info("not a warning")
    log.warning("fetch failed: %s", "http://u:pw@panel.invalid/get.php?username=alice&password=hunter22")
    log.error("upstream refused http://panel.invalid/live/alice/hunter22/1.ts")
    try:
        raise RuntimeError("token=abc123def with registered-plex-token-0001")
    except RuntimeError:
        log.exception(
            "sync failed",
            extra={"source": "panel", "header": "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload"},
        )
    log.warning('provider said {"password": "pw-value-9"} and api_key: K-5678')
    # The first boot's generated password is written to the console on purpose, and never kept here.
    first_boot = ("Generated admin password (shown once): %s", ("first-boot-pw",))
    buffer.handle(logging.LogRecord("streamhub.bootstrap", logging.WARNING, __file__, 1, *first_boot, None))
    entries = buffer.snapshot()
    shown = json.dumps(entries, default=str)
    for secret in (
        "hunter22",
        "alice",
        "abc123def",
        "registered-plex-token-0001",
        "eyJhbGciOiJIUzI1NiJ9",
        "pw-value-9",
        "K-5678",
        "first-boot-pw",
    ):
        assert secret not in shown, secret
    assert [e["level"] for e in entries] == ["warning", "error", "error", "warning"]
    failed = entries[1]
    assert failed["message"] == "sync failed" and failed["exception"].startswith("RuntimeError: token=***")
    assert failed["context"]["source"] == "panel" and failed["logger"] == "tests.dashboard"


def test_the_error_list_stays_bounded() -> None:
    buffer = RecentErrors(capacity=5, message_max=40)
    log = logger_into(buffer)
    for n in range(12):
        log.warning("problem %d %s", n, "x" * 100)
    entries = buffer.snapshot()
    assert len(entries) == 5 and buffer.dropped == 7
    assert entries[0]["message"].startswith("problem 11") and entries[-1]["message"].startswith("problem 7")
    assert all(len(e["message"]) <= 40 for e in entries)
    # A record repeated straight after itself takes one place, counted.
    for _ in range(50):
        log.error("same failure")
    entries = buffer.snapshot()
    assert entries[0]["message"] == "same failure" and entries[0]["count"] == 50 and len(entries) == 5
    assert buffer.snapshot(limit=2) == entries[:2]


async def test_logged_warnings_reach_the_dashboard(api: Api) -> None:
    recent_errors.clear()
    logging.getLogger("app.services.sync").warning(
        "catalog sync failed for %s", "http://panel.invalid/get.php?username=alice&password=hunter22"
    )
    body = await dashboard(api)
    entry = next(e for e in body["errors"] if e["logger"] == "app.services.sync")
    assert entry["message"].startswith("catalog sync failed for http://panel.invalid/get.php?username=***")
    assert "hunter22" not in json.dumps(body) and body["errors_capacity"] == 200
