"""Structured logging with a secret-redaction filter.

Every record passes through :class:`RedactionFilter`, which removes registered
secrets (passwords, tokens) and credential-looking URL parts before anything is
emitted. Warnings and errors are also kept, redacted and bounded, in
:data:`recent_errors` for the administrator's dashboard.
"""

from __future__ import annotations

import json
import logging
import re
import sys
import threading
from collections import deque
from datetime import UTC, datetime
from typing import Any
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

REDACTED = "***"

_SENSITIVE_PARAMS = {
    "code",
    "state",
    "client_secret",
    "password",
    "pass",
    "pw",
    "username",
    "user",
    "api_key",
    "apikey",
    "token",
    "x-plex-token",
    "access_token",
    "member_token",
    "auth",
    "key",
    "invite",
}
_QUERY_RE = re.compile(
    r"(?i)([?&](?:code|state|client_secret|password|pass|pw|username|user|api_key|apikey|token|x-plex-token|access_token|member_token|auth|invite)=)[^&\s\"']+"
)
# Xtream style path credentials: /live/{user}/{pass}/123.ts, /movie/.., /series/.., /timeshift/..
_XTREAM_PATH_RE = re.compile(r"(?i)(/(?:live|movie|series|timeshift)/)([^/\s]+)/([^/\s]+)/")
_AUTH_HEADER_RE = re.compile(r"(?i)((?:authorization|x-plex-token|x-emby-token)[\"']?\s*[:=]\s*[\"']?)[^\"',\s}]+")
_BASIC_AUTH_RE = re.compile(r"(?i)(https?://)[^/\s:@]+:[^/\s@]+@")


class SecretRegistry:
    """Process-wide set of literal secret strings that must never be logged."""

    def __init__(self) -> None:
        self._secrets: set[str] = set()
        self._lock = threading.Lock()

    def add(self, *values: str | None) -> None:
        with self._lock:
            for v in values:
                if v and len(v) >= 4:
                    self._secrets.add(v)

    def scrub(self, text: str) -> str:
        with self._lock:
            items = sorted(self._secrets, key=len, reverse=True)
        for s in items:
            if s in text:
                text = text.replace(s, REDACTED)
        return text


secret_registry = SecretRegistry()


def redact_text(text: str) -> str:
    text = _BASIC_AUTH_RE.sub(r"\1***:***@", text)
    text = _XTREAM_PATH_RE.sub(r"\1***/***/", text)
    text = _QUERY_RE.sub(r"\1" + REDACTED, text)
    text = _AUTH_HEADER_RE.sub(r"\1" + REDACTED, text)
    return secret_registry.scrub(text)


def redact_url(url: str | None) -> str | None:
    """Redact credentials from a URL meant for display (not for playback)."""
    if not url:
        return url
    try:
        parts = urlsplit(url)
    except ValueError:
        return redact_text(url)
    netloc = parts.netloc
    if "@" in netloc:
        netloc = "***@" + netloc.rsplit("@", 1)[1]
    query = urlencode(
        [(k, REDACTED if k.lower() in _SENSITIVE_PARAMS else v) for k, v in parse_qsl(parts.query, True)],
        safe="*",
    )
    path = _XTREAM_PATH_RE.sub(r"\1***/***/", parts.path)
    return secret_registry.scrub(urlunsplit((parts.scheme, netloc, path, query, parts.fragment)))


class RedactionFilter(logging.Filter):
    """Redacts the message and any string args in place (keeps args, which some formatters,
    e.g. uvicorn's access formatter, read positionally)."""

    def filter(self, record: logging.LogRecord) -> bool:
        if getattr(record, "_redacted", False):
            return True
        if isinstance(record.msg, str):
            record.msg = redact_text(record.msg)
        if isinstance(record.args, tuple):
            record.args = tuple(redact_text(a) if isinstance(a, str) else a for a in record.args)
        elif isinstance(record.args, dict):
            record.args = {k: redact_text(v) if isinstance(v, str) else v for k, v in record.args.items()}
        if record.exc_info and not record.exc_text:
            record.exc_text = logging.Formatter().formatException(record.exc_info)
        if record.exc_text:
            record.exc_text = redact_text(record.exc_text)
        record._redacted = True
        return True


_RESERVED = set(vars(logging.LogRecord("", 0, "", 0, "", (), None)).keys()) | {"message", "asctime"}


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, Any] = {
            "ts": datetime.fromtimestamp(record.created, UTC).isoformat(timespec="milliseconds"),
            "level": record.levelname.lower(),
            "logger": record.name,
            "msg": record.getMessage(),
        }
        for k, v in record.__dict__.items():
            if k not in _RESERVED and not k.startswith("_"):
                payload[k] = redact_text(str(v)) if isinstance(v, str) else v
        if record.exc_text:
            payload["exc"] = record.exc_text
        return json.dumps(payload, default=str)


class TextFormatter(logging.Formatter):
    def __init__(self) -> None:
        super().__init__("%(asctime)s %(levelname)s %(name)s: %(message)s")

    def format(self, record: logging.LogRecord) -> str:
        base = super().format(record)
        extras = {k: v for k, v in record.__dict__.items() if k not in _RESERVED and not k.startswith("_")}
        if extras:
            base += " " + " ".join(f"{k}={redact_text(str(v))}" for k, v in extras.items())
        return base


# Loggers whose records never reach the dashboard: the first boot's generated admin password is
# written to the console on purpose, past the redaction registry, and must not be shown again.
PRIVATE_LOGGERS = frozenset({"streamhub.bootstrap"})
RECENT_ERRORS_MAX = 200
RECENT_MESSAGE_MAX = 500
_CONTEXT_MAX = 8
_CONTEXT_VALUE_MAX = 200
# What the dashboard shows is read in a browser, so it also drops a value written after a secret's
# name in running text ("token=…", "password: …"), which the URL-shaped patterns above leave alone.
_NAMED_SECRET_RE = re.compile(
    r"(?i)\b(password|passwd|pass|pw|token|access_token|refresh_token|member_token|api_key|apikey|secret"
    r"|client_secret|x-plex-token|x-emby-token|authorization)([\"']?\s*[=:]\s*[\"']?)(?!\*\*\*)[^\s&\"',;}]+"
)
_BEARER_RE = re.compile(r"(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}")


def _shown(text: str) -> str:
    """The named-secret passes and then ``redact_text``: for text the dashboard shows."""
    text = _BEARER_RE.sub(r"\1 " + REDACTED, text)
    return redact_text(_NAMED_SECRET_RE.sub(r"\1\2" + REDACTED, text))


def redact_untrusted(text: str) -> str:
    """For text a client wrote (a TV app's crash report) before it is logged anywhere: a bearer value
    and a value after a secret's name go too, which ``redact_text`` alone leaves in running text."""
    return _shown(text)


def _clip(text: str, size: int) -> str:
    return text if len(text) <= size else text[: size - 1] + "…"


class RecentErrors(logging.Handler):
    """The last warnings and errors, redacted, for ``GET /system/dashboard``.

    A ring of at most ``capacity`` entries, newest last; each message is cut at ``message_max``
    characters. A record repeated straight after itself (same logger, level and message) raises
    the last entry's ``count`` instead of taking another place, so one failure in a loop does not
    push everything else out. Nothing is written anywhere: the ring is empty after a restart.
    """

    def __init__(self, capacity: int = RECENT_ERRORS_MAX, message_max: int = RECENT_MESSAGE_MAX) -> None:
        super().__init__(logging.WARNING)
        self.capacity = capacity
        self.message_max = message_max
        self._entries: deque[dict[str, Any]] = deque(maxlen=capacity)
        self._redact = RedactionFilter()
        # Entries pushed out of the ring since the process started.
        self.dropped = 0

    def emit(self, record: logging.LogRecord) -> None:
        if record.name in PRIVATE_LOGGERS or record.name.startswith(tuple(f"{n}." for n in PRIVATE_LOGGERS)):
            return
        try:
            self._redact.filter(record)
            # The message is redacted again once formatted: an argument that was not a string (an
            # exception, a URL object) only shows what it holds here.
            message = _clip(_shown(record.getMessage()), self.message_max)
            exception = None
            if record.exc_info and record.exc_info[1] is not None:
                exc = record.exc_info[1]
                exception = _clip(_shown(f"{type(exc).__name__}: {exc}"), self.message_max)
            context = {
                key: _clip(_shown(str(value)), _CONTEXT_VALUE_MAX)
                for key, value in list(record.__dict__.items())
                if key not in _RESERVED and not key.startswith("_") and isinstance(value, str | int | float | bool)
            }
            entry = {
                "at": datetime.fromtimestamp(record.created, UTC),
                "level": "critical" if record.levelno >= 50 else "error" if record.levelno >= 40 else "warning",
                "logger": _clip(record.name, 128),
                "message": message,
                "exception": exception,
                "context": dict(list(context.items())[:_CONTEXT_MAX]),
                "count": 1,
            }
        except Exception:  # the dashboard never breaks logging
            return
        last = self._entries[-1] if self._entries else None
        if last is not None and (last["logger"], last["level"], last["message"]) == (
            entry["logger"],
            entry["level"],
            entry["message"],
        ):
            last.update(at=entry["at"], exception=entry["exception"], context=entry["context"], count=last["count"] + 1)
            return
        if len(self._entries) == self.capacity:
            self.dropped += 1
        self._entries.append(entry)

    def snapshot(self, limit: int | None = None) -> list[dict[str, Any]]:
        """Newest first, at most ``limit`` entries; copies, so a caller cannot change the ring."""
        self.acquire()
        try:
            entries = list(self._entries)
        finally:
            self.release()
        newest = entries[::-1][: limit if limit is not None else len(entries)]
        return [{**entry, "context": dict(entry["context"])} for entry in newest]

    def clear(self) -> None:
        self.acquire()
        try:
            self._entries.clear()
            self.dropped = 0
        finally:
            self.release()


recent_errors = RecentErrors()


def configure_logging(level: str = "INFO", fmt: str = "json") -> None:
    root = logging.getLogger()
    for h in list(root.handlers):
        if getattr(h, "_streamhub", False):
            root.removeHandler(h)
    handler = logging.StreamHandler(sys.stderr)
    handler._streamhub = True  # type: ignore[attr-defined]
    handler.addFilter(RedactionFilter())
    handler.setFormatter(JsonFormatter() if fmt == "json" else TextFormatter())
    root.addHandler(handler)
    if recent_errors not in root.handlers:
        root.addHandler(recent_errors)
    root.setLevel(level.upper())
    for noisy in ("httpx", "httpcore", "apscheduler", "aiosqlite", "alembic"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
    # uvicorn access logs include query strings — make sure they are filtered too.
    for name in ("uvicorn", "uvicorn.access", "uvicorn.error"):
        lg = logging.getLogger(name)
        lg.addFilter(RedactionFilter())
        for h in lg.handlers:
            h.addFilter(RedactionFilter())
