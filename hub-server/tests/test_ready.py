"""/ready is what Docker, Unraid and CI act on, so it must fail when the hub can't do its job."""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import pytest

from tests.conftest import Api


async def test_ready_when_everything_works(api: Api) -> None:
    r = await api.client.get("/api/v1/ready")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["status"] == "ready"
    assert body["checks"] == {"db": True, "config": True, "transcode": True}
    assert r.headers["cache-control"] == "no-store"


async def test_ready_fails_when_the_database_is_down(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    @asynccontextmanager
    async def broken(*_: Any, **__: Any) -> AsyncIterator[Any]:
        raise RuntimeError("database is locked")
        yield  # pragma: no cover

    monkeypatch.setattr(api.c.db, "session", broken)
    r = await api.client.get("/api/v1/ready")
    assert r.status_code == 503
    assert r.json()["status"] == "not_ready" and r.json()["checks"]["db"] is False
    # /health keeps answering 200 for people reading it.
    health = await api.client.get("/api/v1/health")
    assert health.status_code == 200 and health.json()["status"] == "degraded"


async def test_ready_fails_when_conversion_folder_is_unusable(
    api: Api, monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    blocker = tmp_path / "not-a-folder"
    blocker.write_text("x")
    monkeypatch.setattr(api.c.settings, "transcode_dir", blocker)
    r = await api.client.get("/api/v1/ready")
    assert r.status_code == 503
    assert r.json()["checks"] == {"db": True, "config": True, "transcode": False}
