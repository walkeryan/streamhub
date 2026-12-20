"""A restart or an update keeps everyone's playback; only "Stop all streams" ends it for good."""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from app.container import Container, build_container, shutdown, startup
from app.infra.cache import MemoryCache
from app.infra.settings import AppSettings
from app.services.playback import StreamGrant
from tests.conftest import Api, http_factory


@asynccontextmanager
async def restarted(settings: AppSettings) -> AsyncIterator[Container]:
    """The same hub started again on the same database, as after a restart or an update."""
    c = build_container(settings, http_factory=http_factory, cache=MemoryCache())
    await startup(c, start_background=False)
    try:
        yield c
    finally:
        await shutdown(c)


def a_token(api: Api) -> str:
    grant = StreamGrant(
        api.profile_id, "source", "https://provider.invalid/live", {}, "proxy", True, None, False, **api.identity()
    )
    return api.c.tokens.issue(grant)


async def test_stream_tokens_and_the_recovery_epoch_survive_a_restart(api: Api, settings: AppSettings) -> None:
    token = a_token(api)
    epoch = (await api.get("/playback/generation")).json()["generation"]
    for _ in range(2):
        async with restarted(settings) as c:
            grant = c.tokens.verify(token)
            assert grant is not None and grant.url == "https://provider.invalid/live"
            # The web player resolves again with the epoch it started with, and is let through.
            assert c.proxy.recovery_epoch == epoch
            # A token the restarted hub issues verifies on the first one too: one generation.
            assert api.c.tokens.verify(c.tokens.issue(grant)) is not None


async def test_stop_all_streams_still_ends_old_tokens_after_a_restart(api: Api, settings: AppSettings) -> None:
    token = a_token(api)
    old_epoch = (await api.get("/playback/generation")).json()["generation"]
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).status_code == 200
    assert (await api.post("/playback/recovery/resume", json={"confirm": True})).status_code == 200
    new_epoch = (await api.get("/playback/generation")).json()["generation"]
    assert new_epoch != old_epoch and api.c.tokens.verify(token) is None
    async with restarted(settings) as c:
        # The renewed values were stored: a restart does not bring the stopped tokens back.
        assert c.tokens.verify(token) is None
        assert c.proxy.recovery_epoch == new_epoch
        stale = await api.post("/playback/resolve", json={"id": "missing", "recovery_generation": old_epoch})
        assert stale.status_code == 403 and stale.json()["code"] == "playback_stopped"


async def test_the_stored_values_stay_out_of_settings(api: Api) -> None:
    shown = (await api.get("/settings")).json()
    assert not {"stream_token_generation", "playback_epoch"} & set(shown)
    assert api.c.app_settings.get("playback_epoch") not in str(shown)
