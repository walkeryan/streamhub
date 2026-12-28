"""What the owner sent to each signed-in device: short messages, and notices that a stream was stopped.

Every open client asks ``GET /inbox`` about every ``POLL_S`` seconds. Each item is handed to a
device (an auth session) once and never again. Everything is kept in memory only: a message waits
``MESSAGE_TTL_S`` for the devices it is for, then it is gone, and a restart forgets all of it.

An item is only given to the user it was meant for. A shared device keeps its auth session when it
is handed to another user, and that user must not get the first one's message or stopped title.
The device that sent a message is not one of its screens: it is not counted and not shown there.

A device that asked in the last ``ONLINE_S`` seconds counts as having the app open (``screens``).
The text of a message is never logged.
"""

from __future__ import annotations

import secrets
import time
from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from typing import Any

from app.infra.models import utcnow

MESSAGE_TTL_S = 120.0
STOP_TTL_S = 120.0
# The notice is the only word a direct stream gets, so it waits much longer for its player.
DIRECT_STOP_TTL_S = 6 * 3600.0
POLL_S = 10
ONLINE_S = 30.0
MAX_ITEMS = 200
MAX_SEEN = 4096
TEXT_MAX = 200


@dataclass(slots=True)
class _Message:
    id: str
    text: str
    from_name: str | None
    sent_at: datetime
    at: float
    # Who it is for: one user's devices, one device of one user, or (both None) everyone.
    user_id: str | None
    session_id: str | None
    # The device it was sent from: it does not get its own message.
    sender_session_id: str | None = None
    delivered: set[str] = field(default_factory=set)


@dataclass(slots=True)
class _Stop:
    user_id: str
    session_id: str
    content_ids: list[str]
    when: datetime
    at: float
    keep_s: float = STOP_TTL_S


class DeviceInbox:
    def __init__(self, *, clock: Callable[[], float] = time.monotonic) -> None:
        self.clock = clock
        self._messages: list[_Message] = []
        self._stops: list[_Stop] = []
        # Auth session id -> (when it last asked, its user).
        self._seen: dict[str, tuple[float, str]] = {}

    def _prune(self, now: float) -> None:
        self._messages = [m for m in self._messages if now - m.at < MESSAGE_TTL_S][-MAX_ITEMS:]
        self._stops = [s for s in self._stops if now - s.at < s.keep_s][-MAX_ITEMS:]
        if len(self._seen) > MAX_SEEN:
            self._seen = {sid: seen for sid, seen in self._seen.items() if now - seen[0] < ONLINE_S}

    def send(
        self,
        text: str,
        from_name: str | None,
        *,
        user_id: str | None = None,
        session_id: str | None = None,
        sender_session_id: str | None = None,
    ) -> dict[str, Any]:
        """Queue a message for one device, for every device of one user, or (no target) for everyone.

        With ``session_id`` the message is for that device only while ``user_id`` uses it.
        """
        now = self.clock()
        self._prune(now)
        sent_at = utcnow()
        message = _Message(secrets.token_hex(8), text, from_name, sent_at, now, user_id, session_id, sender_session_id)
        self._messages.append(message)
        return {
            "id": message.id,
            "sent_at": sent_at,
            "expires_at": sent_at + timedelta(seconds=MESSAGE_TTL_S),
            "screens": self.screens(user_id=user_id, session_id=session_id, sender_session_id=sender_session_id),
        }

    def note_stop(self, user_id: str, session_id: str, content_ids: list[str], *, direct: bool = False) -> None:
        """The owner stopped a stream of this device: its player is told the ids it knows the title by.

        ``direct``: the hub serves no bytes of it, so this notice is all its player gets. It waits
        until the device takes it. A second stop of the same stream takes the first one's place.
        """
        now = self.clock()
        self._prune(now)
        ids = list(content_ids)
        self._stops = [s for s in self._stops if (s.user_id, s.session_id, s.content_ids) != (user_id, session_id, ids)]
        keep = DIRECT_STOP_TTL_S if direct else STOP_TTL_S
        self._stops.append(_Stop(user_id, session_id, ids, utcnow(), now, keep))

    def forget_stops(self, user_id: str, session_id: str, content_ids: Iterable[str]) -> None:
        """This device starts one of these titles again: a notice it has not taken yet is for the old stream."""
        ids = set(content_ids)
        self._stops = [
            s
            for s in self._stops
            if (s.user_id, s.session_id) != (user_id, session_id) or ids.isdisjoint(s.content_ids)
        ]

    def collect(self, user_id: str, session_id: str) -> dict[str, Any]:
        """What this device has not been given yet, oldest first. Giving it marks it given."""
        now = self.clock()
        self._prune(now)
        self._seen[session_id] = (now, user_id)
        messages: list[dict[str, Any]] = []
        for m in self._messages:
            if session_id in m.delivered or m.sender_session_id == session_id:
                continue
            if m.session_id is not None and m.session_id != session_id:
                continue
            if m.user_id is not None and m.user_id != user_id:
                continue
            m.delivered.add(session_id)
            messages.append({"id": m.id, "text": m.text, "from_name": m.from_name, "sent_at": m.sent_at})
        me = (user_id, session_id)
        stopped = [{"content_ids": s.content_ids, "at": s.when} for s in self._stops if (s.user_id, s.session_id) == me]
        if stopped:
            self._stops = [s for s in self._stops if (s.user_id, s.session_id) != me]
        return {"poll_s": POLL_S, "messages": messages, "stopped": stopped}

    def screens(
        self, *, user_id: str | None = None, session_id: str | None = None, sender_session_id: str | None = None
    ) -> int:
        """Devices of the target (everyone when none is named) that asked in the last ``ONLINE_S`` seconds.

        The sender's own device is left out: the count says who else can see the message.
        """
        now = self.clock()
        count = 0
        for sid, (at, owner) in self._seen.items():
            if now - at >= ONLINE_S or sid == sender_session_id:
                continue
            if session_id is not None and sid != session_id:
                continue
            if user_id is None or owner == user_id:
                count += 1
        return count

    def open_by_user(self) -> dict[str, int]:
        """User id -> how many of their devices have the app open now."""
        now = self.clock()
        found: dict[str, int] = {}
        for at, owner in self._seen.values():
            if now - at < ONLINE_S:
                found[owner] = found.get(owner, 0) + 1
        return found
