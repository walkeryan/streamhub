"""/system/loop: how responsive the server's event loop has been."""

from __future__ import annotations

from typing import Any

from fastapi import APIRouter

from app.api import schemas as S
from app.api.deps import Admin, C

router = APIRouter()


@router.get("/system/loop", response_model=S.LoopLag, tags=["system"])
async def loop_lag(c: C, p: Admin) -> dict[str, Any]:
    """Event-loop lag over the last minute and since start, and where the last stall was stuck."""
    return c.loop_lag.stats()
