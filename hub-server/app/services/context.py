"""Per-request context (public base URL) used when services build absolute URLs."""

from __future__ import annotations

from contextvars import ContextVar

public_base: ContextVar[str] = ContextVar("public_base", default="")
is_https: ContextVar[bool] = ContextVar("is_https", default=False)
# The video bit rate (kbit/s) the server holds this request's playback to (``deps.bitrate_cap``); None: no cap.
playback_cap_kbps: ContextVar[int | None] = ContextVar("playback_cap_kbps", default=None)


def absolute(path: str) -> str:
    return public_base.get().rstrip("/") + path
