"""/metrics for Prometheus: off until METRICS_TOKEN is set, then only with that token as a Bearer."""

from __future__ import annotations

import secrets

from fastapi import APIRouter, Request, Response

from app.api.deps import C
from app.infra.metrics import CONTENT_TYPE, render
from app.services.errors import NotFound, Unauthorized
from app.services.health_metrics import collect

router = APIRouter()


@router.get("/metrics", include_in_schema=False)
async def metrics(request: Request, c: C) -> Response:
    token = c.settings.metrics_token
    if not token:
        raise NotFound("Metrics are off. Set METRICS_TOKEN to turn them on.")
    given = request.headers.get("authorization", "")
    scheme, _, value = given.partition(" ")
    if scheme.lower() != "bearer" or not secrets.compare_digest(value.strip().encode(), token.encode()):
        raise Unauthorized("Metrics need the METRICS_TOKEN as a Bearer token.")
    return Response(render(await collect(c)), media_type=CONTENT_TYPE, headers={"Cache-Control": "no-store"})
