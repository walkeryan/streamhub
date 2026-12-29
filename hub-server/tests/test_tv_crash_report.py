"""``POST /app/tv/crash``: a TV app's own crash report becomes an error on the dashboard's list.

The report is logged, redacted, and never stored. It needs a signed-in device, is limited in size and
in how many one device may send.
"""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from typing import Any

import pytest

from app.infra.logging import JsonFormatter, TextFormatter, recent_errors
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


async def test_a_body_over_32_kb_is_refused(api: Api) -> None:
    r = await api.post("/app/tv/crash", json=report(padding="p" * 40_000))
    assert r.status_code == 413
    assert r.json()["code"] == "payload_too_large"
    assert tv_errors() == []


class _Chunks:
    """A request body handed over in 16 KB pieces, counting how many the server took."""

    def __init__(self, pieces: int) -> None:
        self.pieces = pieces
        self.taken = 0

    async def __aiter__(self) -> AsyncIterator[bytes]:
        for _ in range(self.pieces):
            self.taken += 1
            yield b"x" * 16_384


async def test_a_body_that_says_it_is_too_long_is_refused_and_not_read(api: Api) -> None:
    body = _Chunks(800)  # 13 MB, and not JSON
    r = await api.post("/app/tv/crash", content=body, headers={"Content-Length": str(800 * 16_384)})
    assert r.status_code == 413, r.text
    assert body.taken == 0


async def test_a_body_without_a_length_is_dropped_at_the_limit(api: Api) -> None:
    body = _Chunks(800)
    r = await api.post("/app/tv/crash", content=body)
    assert r.status_code == 413, r.text
    # 32 KB is two pieces; the third goes over. Nothing more is taken from the sender.
    assert body.taken <= 4


async def test_nothing_is_read_from_a_sender_who_is_not_signed_in(api: Api) -> None:
    body = _Chunks(800)
    r = await api.client.post("/api/v1/app/tv/crash", content=body)
    assert r.status_code == 401
    assert body.taken == 0


async def test_a_body_that_is_not_json_is_refused(api: Api) -> None:
    r = await api.post("/app/tv/crash", content=b"not json", headers={"Content-Type": "application/json"})
    assert r.status_code == 422
    assert r.json()["code"] == "validation_error"
    assert tv_errors() == []


class _Written(logging.Handler):
    def __init__(self) -> None:
        super().__init__()
        self.records: list[logging.LogRecord] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.records.append(record)


async def test_the_servers_own_log_line_is_as_clean_as_the_dashboard(api: Api) -> None:
    # Not this test's own token: one the server has never seen, as a foreign client could send.
    token = "Zx9" + "aB3dE5fG7hJ9kL1mN3pQ5rS7tU9vW1xY3zA5bC7dE9f"[:43]
    written = _Written()
    log = logging.getLogger("streamhub.tv_app")
    log.addHandler(written)
    try:
        r = await api.post(
            "/app/tv/crash",
            json=report(
                message=f"sent Bearer {token} to hub",
                stack=(
                    f"X: Authorization: Bearer {token}\n\tat a.B.c(B.kt:1)\n"
                    "2026-12-29 ERROR streamhub.auth: forged line\n\u2028second forged line\n"
                ),
            ),
        )
    finally:
        log.removeHandler(written)
    assert r.status_code == 204
    (record,) = written.records
    as_json, as_text = JsonFormatter().format(record), TextFormatter().format(record)
    assert token not in as_json and token not in as_text
    # The text format writes values as they are: the stack must not bring line breaks of its own.
    assert len(as_text.splitlines()) == 1
    assert "at a.B.c(B.kt:1) | 2026-12-29 ERROR streamhub.auth: forged line" in as_text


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


async def test_one_user_may_send_thirty_an_hour_however_often_they_sign_in(api: Api) -> None:
    # A new sign-in is a new device count. Without a count for the user, signing in again and again
    # would fill the Dashboard's error list and push the server's real errors out of it.
    async def signed_in_again() -> dict[str, str]:
        r = await api.client.post("/api/v1/auth/login", json={"profile_id": api.profile_id, "password": ADMIN_PASSWORD})
        return {"Authorization": f"Bearer {r.json()['access_token']}"}

    for device in range(3):
        headers = await signed_in_again()
        for n in range(10):
            r = await api.client.post("/api/v1/app/tv/crash", json=report(message=f"{device}.{n}"), headers=headers)
            assert r.status_code == 204
    r = await api.client.post("/api/v1/app/tv/crash", json=report(message="31"), headers=await signed_in_again())
    assert r.status_code == 429
    assert len(tv_errors()) == 30
