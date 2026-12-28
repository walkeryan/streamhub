"""Refusals of playback and of a stream's own requests are written to the log with their reason.

The access log shows only the status. After the incident of 2026-12-27 nobody could say which of
seven possible 409s the split screen got, or why both panes answered 403.
"""

from __future__ import annotations

from unittest.mock import AsyncMock

import pytest

from app.services.errors import Forbidden
from app.services.playback import StreamGrant
from tests.conftest import Api


async def test_refusals_of_playback_and_streams_are_logged_with_their_reason(
    api: Api, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    grant = StreamGrant(
        api.profile_id, "source", "https://provider.invalid/private", {}, "hls", True, None, False, **api.identity()
    )
    token = api.c.tokens.issue(grant)
    refused = Forbidden("Not for this viewer.", code="content_restricted")
    monkeypatch.setattr(api.c.guard, "require_grant", AsyncMock(side_effect=refused))
    with caplog.at_level("INFO"):
        assert (await api.client.get(f"/api/v1/stream/{token}/index.m3u8")).status_code == 403
        assert (await api.client.get(f"/api/v1/stream/{token}/hls/abc/seg1.ts")).status_code == 403
        assert (await api.client.get(f"/api/v1/stream/{token}/seg/private-part")).status_code == 403
        assert (await api.client.get(f"/api/v1/stream/{token}")).status_code == 403
        pane = {"id": "ch:none:1"}
        pair = {"panes": [pane, pane], "recovery_generation": api.c.proxy.recovery_epoch}
        assert (await api.post("/playback/multiview", json=pair)).status_code == 409
        assert (await api.client.get("/api/v1/stream/not-a-token/index.m3u8")).status_code == 401
        # Other routes keep to the access log, and so does a playback request that is answered.
        assert (await api.get("/sources/none")).status_code == 404
        assert (await api.get("/playback/generation")).status_code == 200
    lines = [r.getMessage() for r in caplog.records if r.name == "app.main"]
    assert lines == [
        "refused 403 content_restricted on GET /api/v1/stream/-/index.m3u8",
        "refused 403 content_restricted on GET /api/v1/stream/-/hls",
        "refused 403 content_restricted on GET /api/v1/stream/-/seg",
        "refused 403 content_restricted on GET /api/v1/stream/-",
        "refused 409 multiview_same_channel on POST /api/v1/playback/multiview",
        "refused 401 unauthorized on GET /api/v1/stream/-/index.m3u8",
    ]
    # Never the token, a segment name, the upstream address or the refusal's wording.
    said = " ".join(r.getMessage() for r in caplog.records)
    assert token not in said and "private" not in said and "seg1" not in said and "viewer" not in said


async def test_a_stream_that_did_not_open_says_why_without_the_address(
    api: Api, caplog: pytest.LogCaptureFixture
) -> None:
    from app.proxy.stream_proxy import UpstreamRefused
    from app.services.streams import open_failed

    with caplog.at_level("INFO"):
        error = await open_failed(api.c, "source", api.profile_id, UpstreamRefused("503"), None, "could not start")
    assert error.status == 502
    [line] = [r for r in caplog.records if r.message == "stream did not open"]
    assert (line.err, line.upstream_status, line.source) == ("UpstreamRefused", "503", "source")
