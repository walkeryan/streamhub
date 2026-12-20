"""Consistent backups of the hub's database and encryption key, and restoring them.

A backup is a folder under ``BACKUP_DIR`` (default ``CONFIG_DIR/backups``) named for its UTC time
and reason, holding:

- ``streamhub.db``: a copy made with SQLite's ``VACUUM INTO``, which is consistent while the hub
  runs (copying the live ``.db``, ``-wal`` and ``-shm`` files is not);
- ``secret.key``: the key the stored source passwords are encrypted with, when the hub uses the
  file rather than ``SECRET_KEY`` (without it a restored database's credentials can't be read);
- ``manifest.json``: when, why, the app version, the schema revision and the copy's checksum.

Every copy is opened and checked (``PRAGMA integrity_check``) before it counts. A failed backup is
logged at error level, recorded in ``last.json`` beside the backups and, when ``ALERT_WEBHOOK_URL``
is set, posted there as ``{"text": ...}``.

Restore with the hub stopped: ``python -m app.services.backups restore <folder>``.
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import hashlib
import json
import logging
import shutil
import sqlite3
import sys
from collections.abc import Callable
from dataclasses import asdict, dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

log = logging.getLogger(__name__)

DB_NAME = "streamhub.db"
KEY_NAME = "secret.key"
MANIFEST = "manifest.json"
LAST = "last.json"
PRE_MIGRATE = "pre-migrate"
SCHEDULED = "scheduled"
MANUAL = "manual"


class BackupError(Exception):
    pass


@dataclass
class BackupInfo:
    name: str
    created_at: str
    reason: str
    app_version: str
    schema_revision: str | None
    size_bytes: int
    sha256: str
    includes_secret_key: bool


def sqlite_path(db_url: str) -> Path | None:
    """The file behind a SQLite URL, or None for any other database (which these backups don't cover)."""
    for prefix in ("sqlite+aiosqlite:///", "sqlite:///"):
        if db_url.startswith(prefix):
            rest = db_url[len(prefix) :]
            if not rest or rest.startswith(":memory:"):
                return None
            return Path(rest)
    return None


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def schema_revision(db: Path) -> str | None:
    """The Alembic revision stored in ``db``, or None for an empty or unmigrated database."""
    if not db.exists():
        return None
    try:
        with contextlib.closing(sqlite3.connect(f"file:{db}?mode=ro", uri=True)) as conn:
            row = conn.execute("SELECT version_num FROM alembic_version").fetchone()
    except sqlite3.Error:
        return None
    return str(row[0]) if row else None


def verify_copy(db: Path) -> str | None:
    """Open a backed-up database read-only and check it; return its schema revision."""
    try:
        with contextlib.closing(sqlite3.connect(f"file:{db}?mode=ro", uri=True)) as conn:
            result = conn.execute("PRAGMA integrity_check").fetchone()
            if not result or result[0] != "ok":
                raise BackupError(f"integrity check failed: {result[0] if result else 'no answer'}")
    except sqlite3.Error as exc:
        raise BackupError(f"backup copy can't be opened: {exc}") from exc
    return schema_revision(db)


class BackupService:
    def __init__(
        self,
        *,
        db_path: Path | None,
        config_dir: Path,
        backup_dir: Path,
        keep: int,
        keep_pre_migrate: int,
        app_version: str,
        notify: Callable[[str], Any] | None = None,
        now: Callable[[], datetime] = lambda: datetime.now(UTC),
    ) -> None:
        self.db_path = db_path
        self.config_dir = config_dir
        self.backup_dir = backup_dir
        self.keep = keep
        self.keep_pre_migrate = keep_pre_migrate
        self.app_version = app_version
        self._notify = notify
        self._now = now
        self._lock = asyncio.Lock()

    @property
    def enabled(self) -> bool:
        return self.db_path is not None

    # ------------------------------------------------------------------ create
    def create_sync(self, reason: str) -> BackupInfo:
        if self.db_path is None:
            raise BackupError("backups cover the built-in SQLite database only")
        if not self.db_path.exists():
            raise BackupError(f"database file {self.db_path} doesn't exist")
        stamp = self._now().strftime("%Y-%m-%dT%H%M%SZ")
        folder = self.backup_dir / f"{stamp}-{reason}"
        n = 1
        while folder.exists():
            n += 1
            folder = self.backup_dir / f"{stamp}-{reason}-{n}"
        partial = folder.with_name(folder.name + ".partial")
        shutil.rmtree(partial, ignore_errors=True)
        try:
            partial.mkdir(parents=True)
            target = partial / DB_NAME
            with contextlib.closing(sqlite3.connect(self.db_path, timeout=30)) as conn:
                conn.execute("VACUUM INTO ?", (str(target),))
            revision = verify_copy(target)
            key = self.config_dir / KEY_NAME
            has_key = key.exists()
            if has_key:
                shutil.copy2(key, partial / KEY_NAME)
                with contextlib.suppress(OSError):
                    (partial / KEY_NAME).chmod(0o600)
            info = BackupInfo(
                name=folder.name,
                created_at=self._now().isoformat(),
                reason=reason,
                app_version=self.app_version,
                schema_revision=revision,
                size_bytes=target.stat().st_size,
                sha256=_sha256(target),
                includes_secret_key=has_key,
            )
            (partial / MANIFEST).write_text(json.dumps(asdict(info), indent=2))
            partial.rename(folder)
        except (OSError, sqlite3.Error, BackupError) as exc:
            shutil.rmtree(partial, ignore_errors=True)
            raise BackupError(str(exc)) from exc
        self._prune()
        return info

    async def create(self, reason: str = MANUAL) -> BackupInfo:
        """Make a backup; record and announce a failure, then raise BackupError."""
        async with self._lock:
            try:
                info = await asyncio.to_thread(self.create_sync, reason)
            except BackupError as exc:
                await self._record(ok=False, reason=reason, detail=str(exc))
                raise
            await self._record(ok=True, reason=reason, detail=info.name)
            log.info("backup made", extra={"backup": info.name, "bytes": info.size_bytes})
            return info

    async def scheduled(self) -> None:
        """The daily job: never raises, so the scheduler keeps running it."""
        if not self.enabled:
            return
        with contextlib.suppress(BackupError):
            await self.create(SCHEDULED)

    # ------------------------------------------------------------------ pre-migration snapshot
    def pending_migration(self, head: str | None) -> bool:
        if self.db_path is None or head is None:
            return False
        current = schema_revision(self.db_path)
        return current is not None and current != head

    async def snapshot_before_migrate(self, head: str | None) -> BackupInfo | None:
        """Back up an existing database before a migration changes it. A failure stops startup:
        migrations are forward-only, so upgrading without a way back is worse than not starting."""
        if not await asyncio.to_thread(self.pending_migration, head):
            return None
        try:
            return await self.create(PRE_MIGRATE)
        except BackupError as exc:
            raise BackupError(
                f"couldn't back up the database before upgrading it ({exc}); the upgrade was not run"
            ) from exc

    # ------------------------------------------------------------------ list / prune / status
    def list(self) -> list[BackupInfo]:
        out: list[BackupInfo] = []
        if not self.backup_dir.is_dir():
            return out
        for d in self.backup_dir.iterdir():
            m = d / MANIFEST
            if d.is_dir() and m.is_file():
                try:
                    out.append(BackupInfo(**json.loads(m.read_text())))
                except (ValueError, TypeError):
                    continue
        return sorted(out, key=lambda b: b.name, reverse=True)

    def last_status(self) -> dict[str, Any] | None:
        try:
            return dict(json.loads((self.backup_dir / LAST).read_text()))
        except (OSError, ValueError):
            return None

    def _prune(self) -> None:
        groups: dict[str, list[BackupInfo]] = {}
        for b in self.list():
            groups.setdefault(PRE_MIGRATE if b.reason == PRE_MIGRATE else "other", []).append(b)
        for group, items in groups.items():
            keep = self.keep_pre_migrate if group == PRE_MIGRATE else self.keep
            for old in items[max(keep, 1) :]:
                shutil.rmtree(self.backup_dir / old.name, ignore_errors=True)

    async def _record(self, *, ok: bool, reason: str, detail: str) -> None:
        status = {"ok": ok, "at": self._now().isoformat(), "reason": reason, "detail": detail}
        try:
            self.backup_dir.mkdir(parents=True, exist_ok=True)
            (self.backup_dir / LAST).write_text(json.dumps(status))
        except OSError:
            pass
        if ok:
            return
        log.error("backup failed", extra={"reason": reason, "err": detail})
        if self._notify is not None:
            try:
                res = self._notify(f"StreamHub backup failed ({reason}): {detail}")
                if asyncio.iscoroutine(res):
                    await res
            except Exception as exc:
                log.warning("backup alert not delivered", extra={"err": f"{type(exc).__name__}: {exc}"[:200]})


# ---------------------------------------------------------------------- restore
def restore(backup: Path, config_dir: Path, db_path: Path, *, now: datetime | None = None) -> list[str]:
    """Put a backup back in place. Run it with the hub stopped.

    The current database (with its -wal and -shm files) and key are moved aside, not deleted, as
    ``*.before-restore-<time>``. Returns what was done, one line per step.
    """
    src_db = backup / DB_NAME
    if not src_db.is_file():
        raise BackupError(f"{backup} has no {DB_NAME}")
    verify_copy(src_db)
    manifest = backup / MANIFEST
    if manifest.is_file():
        expected = json.loads(manifest.read_text()).get("sha256")
        if expected and expected != _sha256(src_db):
            raise BackupError("the backup's database doesn't match its manifest checksum")
    stamp = (now or datetime.now(UTC)).strftime("%Y%m%dT%H%M%SZ")
    done: list[str] = []
    db_path.parent.mkdir(parents=True, exist_ok=True)
    for suffix in ("", "-wal", "-shm"):
        cur = Path(f"{db_path}{suffix}")
        if cur.exists():
            aside = Path(f"{cur}.before-restore-{stamp}")
            cur.rename(aside)
            done.append(f"moved {cur.name} to {aside.name}")
    shutil.copy2(src_db, db_path)
    done.append(f"restored {db_path.name} from {backup.name}")
    src_key = backup / KEY_NAME
    if src_key.is_file():
        key = config_dir / KEY_NAME
        if key.exists() and key.read_bytes() != src_key.read_bytes():
            aside = key.with_name(f"{KEY_NAME}.before-restore-{stamp}")
            key.rename(aside)
            done.append(f"moved {KEY_NAME} to {aside.name}")
        if not key.exists():
            shutil.copy2(src_key, key)
            with contextlib.suppress(OSError):
                key.chmod(0o600)
            done.append(f"restored {KEY_NAME}")
    return done


def main(argv: list[str] | None = None) -> int:
    from app.infra.settings import AppSettings

    parser = argparse.ArgumentParser(prog="python -m app.services.backups")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list", help="list backups, newest first")
    r = sub.add_parser("restore", help="restore a backup folder (stop the hub first)")
    r.add_argument("folder", help="a folder name from 'list', or a path")
    args = parser.parse_args(argv)
    settings = AppSettings()
    db_path = sqlite_path(settings.db_url)
    if db_path is None:
        print("backups cover the built-in SQLite database only", file=sys.stderr)
        return 2
    backup_dir = settings.backup_path
    if args.cmd == "list":
        svc = BackupService(
            db_path=db_path,
            config_dir=settings.config_dir,
            backup_dir=backup_dir,
            keep=settings.backup_keep,
            keep_pre_migrate=settings.backup_keep_pre_migrate,
            app_version="",
        )
        for b in svc.list():
            print(f"{b.name}\t{b.app_version}\t{b.schema_revision}\t{b.size_bytes} bytes")
        return 0
    folder = Path(args.folder)
    if not folder.is_absolute():
        folder = backup_dir / folder
    try:
        for line in restore(folder, settings.config_dir, db_path):
            print(line)
    except BackupError as exc:
        print(f"restore failed: {exc}", file=sys.stderr)
        return 1
    print("done; start the hub again (it uses the image version the backup's manifest names, or newer)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
