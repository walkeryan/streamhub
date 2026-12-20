"""Backups must be consistent copies that include the key, fail loudly, and restore."""

from __future__ import annotations

import json
import sqlite3
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

from app.services.backups import (
    PRE_MIGRATE,
    SCHEDULED,
    BackupError,
    BackupService,
    restore,
    sqlite_path,
)
from tests.conftest import Api


class Clock:
    def __init__(self) -> None:
        self.t = datetime(2026, 12, 19, 4, 17, tzinfo=UTC)

    def __call__(self) -> datetime:
        self.t += timedelta(minutes=1)
        return self.t


def make_db(path: Path, revision: str = "rev1", rows: int = 3) -> None:
    with sqlite3.connect(path) as conn:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("CREATE TABLE IF NOT EXISTS alembic_version (version_num TEXT)")
        conn.execute("DELETE FROM alembic_version")
        conn.execute("INSERT INTO alembic_version VALUES (?)", (revision,))
        conn.execute("CREATE TABLE IF NOT EXISTS things (n INTEGER)")
        conn.executemany("INSERT INTO things VALUES (?)", [(i,) for i in range(rows)])


def count(path: Path) -> int:
    with sqlite3.connect(path) as conn:
        return int(conn.execute("SELECT count(*) FROM things").fetchone()[0])


def service(tmp_path: Path, **kw: object) -> tuple[BackupService, Path, list[str]]:
    cfg = tmp_path / "config"
    cfg.mkdir(exist_ok=True)
    db = cfg / "streamhub.db"
    alerts: list[str] = []
    args: dict[str, object] = {
        "db_path": db,
        "config_dir": cfg,
        "backup_dir": cfg / "backups",
        "keep": 7,
        "keep_pre_migrate": 3,
        "app_version": "1.0.0",
        "notify": alerts.append,
        "now": Clock(),
        **kw,
    }
    return BackupService(**args), db, alerts  # type: ignore[arg-type]


def test_sqlite_path() -> None:
    assert sqlite_path("sqlite+aiosqlite:////config/streamhub.db") == Path("/config/streamhub.db")
    assert sqlite_path("sqlite:///:memory:") is None
    assert sqlite_path("postgresql+asyncpg://db/hub") is None


async def test_backup_is_a_checked_copy_with_the_key(tmp_path: Path) -> None:
    svc, db, alerts = service(tmp_path)
    make_db(db)
    (svc.config_dir / "secret.key").write_text("k" * 48)
    # Uncheckpointed WAL content must be in the copy too.
    with sqlite3.connect(db) as conn:
        conn.execute("INSERT INTO things VALUES (99)")

    info = await svc.create()
    folder = svc.backup_dir / info.name
    assert count(folder / "streamhub.db") == 4
    assert not (folder / "streamhub.db-wal").exists()
    assert (folder / "secret.key").read_text() == "k" * 48
    manifest = json.loads((folder / "manifest.json").read_text())
    assert manifest["schema_revision"] == "rev1" and manifest["includes_secret_key"] is True
    last = svc.last_status()
    assert last is not None and last["ok"] is True and last["detail"] == info.name
    assert alerts == []
    assert not list(svc.backup_dir.glob("*.partial"))


async def test_failed_backup_alerts_and_is_recorded(tmp_path: Path) -> None:
    svc, _db, alerts = service(tmp_path)  # no database file
    with pytest.raises(BackupError):
        await svc.create(SCHEDULED)
    assert len(alerts) == 1 and "backup failed" in alerts[0]
    assert svc.last_status()["ok"] is False  # type: ignore[index]
    assert svc.list() == []
    await svc.scheduled()  # the scheduled job never raises
    assert len(alerts) == 2


async def test_old_backups_are_pruned_by_kind(tmp_path: Path) -> None:
    svc, db, _ = service(tmp_path, keep=2, keep_pre_migrate=1)
    make_db(db)
    for _ in range(3):
        await svc.create(SCHEDULED)
    for _ in range(2):
        await svc.create(PRE_MIGRATE)
    kinds = [b.reason for b in svc.list()]
    assert kinds.count(SCHEDULED) == 2 and kinds.count(PRE_MIGRATE) == 1


async def test_snapshot_only_before_a_real_upgrade(tmp_path: Path) -> None:
    svc, db, _ = service(tmp_path)
    assert await svc.snapshot_before_migrate("rev2") is None  # a new install has nothing to keep
    make_db(db, revision="rev2")
    assert await svc.snapshot_before_migrate("rev2") is None  # already current
    make_db(db, revision="rev1", rows=0)
    info = await svc.snapshot_before_migrate("rev2")
    assert info is not None and info.reason == PRE_MIGRATE and info.schema_revision == "rev1"


async def test_failed_snapshot_stops_the_upgrade(tmp_path: Path) -> None:
    blocker = tmp_path / "file-not-folder"
    blocker.write_text("x")
    svc, db, alerts = service(tmp_path, backup_dir=blocker / "backups")
    make_db(db, revision="rev1")
    with pytest.raises(BackupError, match="upgrade was not run"):
        await svc.snapshot_before_migrate("rev2")
    assert alerts


async def test_restore_puts_the_backup_back_and_keeps_the_current_files(tmp_path: Path) -> None:
    svc, db, _ = service(tmp_path)
    make_db(db)
    key = svc.config_dir / "secret.key"
    key.write_text("old-key")
    info = await svc.create()
    folder = svc.backup_dir / info.name

    make_db(db, rows=10)  # things change after the backup
    key.write_text("new-key")
    done = restore(folder, svc.config_dir, db, now=datetime(2026, 12, 20, tzinfo=UTC))

    assert count(db) == 3
    assert key.read_text() == "old-key"
    aside = sorted(p.name for p in svc.config_dir.iterdir() if "before-restore" in p.name)
    assert "streamhub.db.before-restore-20261220T000000Z" in aside
    assert "secret.key.before-restore-20261220T000000Z" in aside
    assert any("restored streamhub.db" in line for line in done)


async def test_restore_refuses_a_damaged_backup(tmp_path: Path) -> None:
    svc, db, _ = service(tmp_path)
    make_db(db)
    info = await svc.create()
    folder = svc.backup_dir / info.name
    manifest = json.loads((folder / "manifest.json").read_text())
    manifest["sha256"] = "0" * 64
    (folder / "manifest.json").write_text(json.dumps(manifest))
    with pytest.raises(BackupError, match="checksum"):
        restore(folder, svc.config_dir, db)
    assert count(db) == 3


async def test_admin_api_makes_and_lists_backups(api: Api) -> None:
    made = await api.post("/system/backups")
    assert made.status_code == 201, made.text
    listed = (await api.get("/system/backups")).json()
    assert listed["enabled"] is True
    assert [b["name"] for b in listed["backups"]] == [made.json()["name"]]
    assert listed["last"]["ok"] is True
    copy = Path(listed["folder"]) / made.json()["name"] / "streamhub.db"
    with sqlite3.connect(copy) as conn:
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone()[0] == made.json()["schema_revision"]
