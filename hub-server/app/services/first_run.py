"""First-run setup: the one moment a fresh server may be claimed by whoever sits at it.

A fresh install without ``ADMIN_PASSWORD`` creates the Owner's profile with a generated password that
only the container log shows. Until anybody signs in, the first person on the home network may
instead choose the owner's name and password in the web app's setup wizard, once.

The window is one row in the ``setting`` table, written at that first boot and nowhere else:

- an existing install, a preset ``ADMIN_PASSWORD``, ``GOOGLE_AUTH_REQUIRED`` and the legacy content
  policy regime never open it;
- the claim deletes the row as its first statement, so of two claims sent at once exactly one finds
  it, and the claim and the new password commit together or not at all;
- the first tokens issued to anyone (the wizard's own, the logged password's, Google's bootstrap
  address) delete it too: once someone is in, nobody else on the Wi-Fi can take the server over.

Nothing reopens it. A database with no profile at all is the only place it is written again.
"""

from __future__ import annotations

import asyncio
import logging
from collections.abc import Callable
from typing import Any

from sqlalchemy import delete, func, select

from app.infra.crypto import hash_secret
from app.infra.db import Database
from app.infra.models import Profile, Setting
from app.services.errors import Conflict
from app.services.passwords import validate_password
from app.services.users import audit, clean_name, ensure_user

log = logging.getLogger(__name__)

SETUP_KEY = "first_run_setup"


def closed() -> Conflict:
    return Conflict("This StreamHub is already set up. Sign in instead.", code="setup_closed")


class FirstRun:
    def __init__(self, db: Database, *, available: Callable[[], bool] = lambda: True) -> None:
        self._db = db
        # False under GOOGLE_AUTH_REQUIRED or the owner-PIN regime: the owner proves who they are another way.
        self._available = available
        # Once closed in this process it stays closed without asking the database again.
        self._closed = False

    async def open(self) -> bool:
        """Open the window for the one profile a fresh database has. Called at the first boot only."""
        if not self._available():
            return False
        async with self._db.session() as s:
            profiles = (await s.execute(select(Profile.id).where(Profile.is_admin.is_(True)))).scalars().all()
            total = (await s.execute(select(func.count(Profile.id)))).scalar_one()
            if total != 1 or len(profiles) != 1 or await s.get(Setting, SETUP_KEY) is not None:
                return False
            s.add(Setting(key=SETUP_KEY, value={"profile_id": profiles[0]}))
            await s.commit()
        return True

    async def is_open(self) -> bool:
        if self._closed or not self._available():
            return False
        async with self._db.session() as s:
            return await s.get(Setting, SETUP_KEY) is not None

    async def close(self) -> None:
        """Somebody is in: the window shuts for good. Cheap once it is shut."""
        if self._closed:
            return
        async with self._db.session() as s:
            await s.execute(delete(Setting).where(Setting.key == SETUP_KEY))
            await s.commit()
        self._closed = True

    async def claim(self, name: Any, password: Any) -> Profile:
        """Name the owner and set their password, once. Answers the owner's profile to sign in.

        Checked before any work is done; then the window's row is deleted as the transaction's first
        statement, so a second claim waits for the first and finds nothing (409 ``setup_closed``).
        """
        if not await self.is_open():
            raise closed()
        name = clean_name(name)
        validate_password(password, "")
        hashed = await asyncio.to_thread(hash_secret, password)
        async with self._db.session() as s:
            taken = (await s.execute(delete(Setting).where(Setting.key == SETUP_KEY).returning(Setting.value))).all()
            value = taken[0][0] if len(taken) == 1 else None
            profile_id = value.get("profile_id") if isinstance(value, dict) else None
            profile = await s.get(Profile, profile_id) if isinstance(profile_id, str) else None
            if profile is None:
                # Leaves the row as it was (rolled back): nothing here can be claimed through it anyway.
                raise closed()
            user = await ensure_user(s, profile)
            profile.name = user.display_name = name
            profile.password_hash = hashed
            audit(s, user.id, "setup.owner_claim", user.id)
            await s.commit()
        self._closed = True
        log.info("First-run setup finished in the web app; the generated admin password no longer works")
        return profile
