"""Cache only bounded, authenticated catalog reads, scoped to profile and origin."""

from __future__ import annotations

from collections.abc import Awaitable, Callable
from typing import Any

from app.infra.db import Database
from app.services.context import public_base
from app.services.errors import Conflict


def normalized_query(value: str | None) -> str | None:
    return " ".join(value.split()).casefold() if value is not None else None


def request_scope() -> tuple[Any, ...]:
    """What the request being served may see: part of the key of any answer kept for it."""
    from app.services.adult import adult_included
    from app.services.content_policy import active_principal, rating_key
    from app.services.visibility import watch_key

    principal = active_principal.get()
    # An include_adult listing must never be replayed for a general request, nor a
    # listing computed under one set of watch permissions or rating limits for another.
    # Nor one whose artwork URLs were signed for the home network for a user served anywhere.
    home_only = principal is not None and "remote.access" not in principal.permissions
    return adult_included(), watch_key(), rating_key(principal), home_only


async def listing_cached(
    db: Database,
    profile: str,
    operation: str,
    params: tuple[Any, ...],
    load: Callable[[], Awaitable[Any]],
    ttl: float = 15,
    *,
    tolerate_change: bool = False,
    max_entry_bytes: int = 512 * 1024,
) -> Any:
    """``load``'s answer, from the cache while nothing it depends on has committed a change.

    A change committed while loading retries once and then refuses (``catalog_changed``), so a
    listing never shows a mix of two catalogs from the cache. ``tolerate_change`` is for a listing
    that must answer during a long sync (Home): it is loaded once and that answer is returned, just
    not kept, exactly as it was served before it was cached at all.
    """
    for _ in range(2):
        revision = db.catalog_revisions.version(profile)
        key = (operation, profile, revision, public_base.get(), request_scope(), params)
        valid = lambda revision=revision: revision == db.catalog_revisions.version(profile)  # noqa: E731
        result = await db.result_cache.get(
            key,
            load,
            ttl,
            valid,
            cacheable=lambda value: not (isinstance(value, dict) and value.get("metadata_incomplete", False)),
            max_entry_bytes=max_entry_bytes,
        )
        if valid() or tolerate_change:
            return result
    raise Conflict("Catalog changed while loading. Please retry.", code="catalog_changed")
