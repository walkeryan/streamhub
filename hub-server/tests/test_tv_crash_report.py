"""``POST /app/tv/crash``: a TV app's own crash report becomes an error on the dashboard's list.

The report is logged, redacted, and never stored. It needs a signed-in device, is limited in size and
in how many one device may send.
"""

from __future__ import annotations

from typing import Any

import pytest

from app.infra.logging import recent_errors
from tests.conftest import ADMIN_PASSWORD, Api

STACK = (
    'java.lang.IllegalArgumentException: Key "tmdb:movie:1" was already used\n'
    "\tat androidx.compose.foundation.lazy.layout.LazyLayoutMeasureScopeImpl.compose(LazyLayout.kt:1)\n"
    "\tat androidx.compose.foundation.lazy.LazyListMeasuredItemProvider.getAndMeasure(Item.kt:2)\n"
    "\tat androidx.compose.foundation.lazy.LazyListMeasureKt.measureLazyList(Measure.kt:3)\n"
    "\tat androidx.compose.foundation.lazy.LazyListKt.rememberLazyListMeasurePolicy(List.kt:4)\n"
)


def report(**over: Any) -> dict[str, Any]:
    return {
        "kind": "crash",
        "app_version": "1.14.1",
        "version_code": 60,
        "at": "2026-12-29T22:18:56Z",
        "thread": "main",
        "exception": "java.lang.IllegalArgumentException",
        "message": 'Key "tmdb:movie:1" was already used',
        "stack": STACK,
        "screen": "native:Title",
        "device": "Maker Model",
        "android": 34,
        **over,
    }


@pytest.fixture(autouse=True)
def _empty_error_list() -> Any:
    recent_errors.clear()
    yield
    recent_errors.clear()


def tv_errors() -> list[dict[str, Any]]:
    return [e for e in recent_errors.snapshot() if e["logger"] == "streamhub.tv_app"]


async def test_a_report_is_on_the_dashboards_error_list(api: Api) -> None:
    r = await api.post("/app/tv/crash", json=report())
    assert r.status_code == 204, r.text
    (entry,) = tv_errors()
    assert entry["level"] == "error"
    assert entry["message"].startswith(
        'TV app crash in 1.14.1: java.lang.IllegalArgumentException: Key "tmdb:movie:1" was already used | at '
    )
    # Where it failed: the first frames, short enough to read in the list.
    assert "LazyLayoutMeasureScopeImpl.compose(LazyLayout.kt:1) < " in entry["message"]
    assert "rememberLazyListMeasurePolicy" not in entry["message"]
    assert entry["context"]["screen"] == "native:Title"
    assert entry["context"]["crash_thread"] == "main"
    # The administrator reads it where every other error is.
    listed = (await api.get("/system/dashboard")).json()["errors"]
    assert any(e["logger"] == "streamhub.tv_app" and "TV app crash in 1.14.1" in e["message"] for e in listed)


async def test_only_the_required_fields_are_needed(api: Api) -> None:
    body = {
        "kind": "exit",
        "app_version": "1.14.1",
        "version_code": 60,
        "at": "2026-12-29T22:18:56Z",
        "exception": "CRASH_NATIVE",
    }
    assert (await api.post("/app/tv/crash", json=body)).status_code == 204
    (entry,) = tv_errors()
    assert entry["message"] == "TV app exit in 1.14.1: CRASH_NATIVE"


async def test_a_report_needs_a_signed_in_device(api: Api) -> None:
    r = await api.client.post("/api/v1/app/tv/crash", json=report())
    assert r.status_code == 401
    assert tv_errors() == []


async def test_secrets_a_client_left_in_are_redacted(api: Api) -> None:
    token = api.headers["Authorization"].split(" ", 1)[1]
    r = await api.post(
        "/app/tv/crash",
        json=report(
            message=f"GET http://bob:hunter2@hub.example/stream/x.m3u8?token={token}&password=opensesame failed",
            stack=f"java.io.IOException: Authorization: Bearer {token}\n\tat a.b.C.d(C.kt:1)\n",
        ),
    )
    assert r.status_code == 204
    (entry,) = tv_errors()
    shown = entry["message"] + " " + " ".join(str(v) for v in entry["context"].values())
    assert token not in shown
    assert "hunter2" not in shown
    assert "opensesame" not in shown


async def test_a_message_cannot_start_a_log_line_of_its_own(api: Api) -> None:
    r = await api.post(
        "/app/tv/crash", json=report(message="boom\n2026-12-29 ERROR streamhub.auth owner password changed", stack=None)
    )
    assert r.status_code == 204
    (entry,) = tv_errors()
    assert "\n" not in entry["message"] and "\r" not in entry["message"]


@pytest.mark.parametrize(
    "over",
    [
        {"kind": "anything"},
        {"exception": ""},
        {"app_version": "v" * 33},
        {"message": "m" * 1001},
        {"stack": "s" * 12_001},
        {"at": "yesterday"},
        {"screen": "x" * 101},
    ],
)
async def test_a_field_that_is_wrong_or_too_long_is_refused(api: Api, over: dict[str, Any]) -> None:
    assert (await api.post("/app/tv/crash", json=report(**over))).status_code == 422
    assert tv_errors() == []


async def test_a_body_over_32_kb_is_refused_before_it_is_read(api: Api) -> None:
    r = await api.post("/app/tv/crash", json=report(padding="p" * 40_000))
    assert r.status_code == 413
    assert r.json()["code"] == "payload_too_large"
    assert tv_errors() == []


async def test_one_device_may_send_ten_an_hour(api: Api) -> None:
    for n in range(10):
        assert (await api.post("/app/tv/crash", json=report(message=f"n{n}"))).status_code == 204
    r = await api.post("/app/tv/crash", json=report(message="one too many"))
    assert r.status_code == 429
    assert int(r.headers["retry-after"]) > 0
    assert len(tv_errors()) == 10
    # The limit is the device's own, not the address's: another signed-in device still reports.
    other = await api.client.post("/api/v1/auth/login", json={"profile_id": api.profile_id, "password": ADMIN_PASSWORD})
    headers = {"Authorization": f"Bearer {other.json()['access_token']}"}
    assert (
        await api.client.post("/api/v1/app/tv/crash", json=report(message="other device"), headers=headers)
    ).status_code == 204
