from __future__ import annotations

import asyncio
from pathlib import Path
from unittest.mock import AsyncMock

import httpx
import pytest
import respx

from app.proxy.stream_proxy import HttpSession
from app.services.errors import Forbidden
from app.services.playback import StreamGrant
from tests.conftest import Api
from tests.test_hls_admission import start

pytest_plugins = ("tests.test_hls_admission",)


async def test_admin_confirmation_generation_and_token_revocation(api: Api) -> None:
    for method, path in [
        ("GET", "/playback/recovery"),
        ("POST", "/playback/recovery/stop"),
        ("POST", "/playback/recovery/resume"),
    ]:
        response = await api.client.request(method, "/api/v1" + path, json={"confirm": True})
        assert response.status_code == 401
    kid = (await api.post("/profiles", json={"name": "Viewer"})).json()
    login = await api.client.post("/api/v1/auth/login", json={"profile_id": kid["id"]})
    headers = {"Authorization": "Bearer " + login.json()["access_token"]}
    for method, path in [
        ("GET", "/playback/recovery"),
        ("POST", "/playback/recovery/stop"),
        ("POST", "/playback/recovery/resume"),
    ]:
        assert (
            await api.client.request(method, "/api/v1" + path, headers=headers, json={"confirm": True})
        ).status_code == 403
    old_epoch = (await api.get("/playback/generation")).json()["generation"]
    grant = StreamGrant(
        api.profile_id, "source", "https://provider.invalid/private", {}, "proxy", False, None, False, **api.identity()
    )
    token = api.c.tokens.issue(grant)
    assert (await api.post("/playback/recovery/stop", json={"confirm": False})).status_code == 422
    result = await api.post("/playback/recovery/stop", json={"confirm": True})
    # Nothing is paused by the stop: playback can be asked for again at once, with no Resume step.
    assert result.json()["paused"] is False and result.json()["failed"] == 0
    new_epoch = (await api.get("/playback/generation")).json()["generation"]
    assert new_epoch != old_epoch
    fresh = await api.post("/playback/resolve", json={"id": "missing", "recovery_generation": new_epoch})
    assert fresh.status_code == 404  # let through to the resolver, which does not know the title
    # What makes the stop real: a stream token issued before it is dead, and its player is told why.
    assert api.c.tokens.verify(token) is None
    dead = await api.client.get("/api/v1/stream/" + token)
    assert dead.status_code == 403 and dead.json()["code"] == "playback_paused"
    assert (await api.client.get("/api/v1/stream/not-a-token")).status_code == 401
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).json()["stopped"] == 0
    new_epoch = (await api.get("/playback/generation")).json()["generation"]
    # Older clients still call Resume: it answers the status and changes nothing.
    resumed = await api.post("/playback/recovery/resume", json={"confirm": True})
    assert resumed.status_code == 200 and resumed.json()["paused"] is False
    assert (await api.get("/playback/generation")).json()["generation"] == new_epoch
    stale = await api.post("/playback/resolve", json={"id": "missing", "recovery_generation": old_epoch})
    assert stale.status_code == 403 and stale.json()["code"] == "playback_stopped"
    missing = await api.client.post("/api/v1/playback/resolve", headers=api.headers, json={"id": "missing"})
    assert missing.status_code == 403 and missing.json()["code"] == "playback_reload_required"


async def test_inflight_resolution_cannot_cross_a_stop(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    entered, release = asyncio.Event(), asyncio.Event()

    async def resolve(*args, **kwargs):
        entered.set()
        await release.wait()
        return {"id": "fixture", "mode": "direct", "title": "Fixture"}

    monkeypatch.setattr(api.c.playback, "resolve", resolve)
    task = asyncio.create_task(api.post("/playback/resolve", json={"id": "fixture"}))
    await entered.wait()
    await api.post("/playback/recovery/stop", json={"confirm": True})
    release.set()
    result = await task
    assert result.status_code == 403 and result.json()["code"] == "playback_paused"
    # Only the start that was on its way is refused. The next one is let in.
    again = await api.post("/playback/resolve", json={"id": "fixture"})
    assert again.status_code == 200


async def test_owned_hls_stale_entries_and_cleanup_failure(harness, monkeypatch: pytest.MonkeyPatch) -> None:
    proxy, _, processes, _ = harness
    first = await start(proxy, "first", maximum=2)
    second = await start(proxy, "second", maximum=2)
    second.proc.terminate()  # Stale already-exited owned worker still requires cleanup.
    import app.proxy.stream_proxy as module

    real_rmtree = module.shutil.rmtree

    def fail_cleanup(path, *args, **kwargs):
        if Path(path) == first.workdir:
            raise PermissionError("fixture")
        return real_rmtree(path, *args, **kwargs)

    monkeypatch.setattr(module.shutil, "rmtree", fail_cleanup)
    proxy.interrupt()
    result = await proxy.stop_owned()
    assert result["stopped"] == 2 and result["failed"] == 0 and result["cleanup_failed"] == 1
    assert all(p.stopped for p in processes)
    monkeypatch.setattr(module.shutil, "rmtree", real_rmtree)
    again = await proxy.stop_owned()
    assert again["stopped"] == again["failed"] == again["cleanup_failed"] == 0
    assert not first.workdir.exists() and not second.workdir.exists()


async def test_multiple_shared_viewers_release_once_and_old_generator_cannot_drop_new(api: Api) -> None:
    proxy = api.c.proxy
    with respx.mock(assert_all_called=False) as mock:
        mock.get("https://fixture.invalid/live").respond(200, content=b"x" * 65536)
        _, one = await proxy.live_shared("same", "https://fixture.invalid/live", {}, "src")
        _, two = await proxy.live_shared("same", "https://fixture.invalid/live", {}, "src")
        await anext(one)
        await anext(two)
        assert api.c.active.count("src") == 2
        old_upstream = proxy._shared["same"]
        # A slow viewer may already have been removed from the fanout set,
        # but its active-source counter still belongs to this upstream.
        for queue in list(old_upstream._subs):
            while not queue.full():
                queue.put_nowait(b"buffered")
        old_upstream._broadcast(b"overflow")
        assert not old_upstream._subs
        proxy.interrupt()
        assert (await proxy.stop_owned())["stopped"] == 1
        assert api.c.active.count("src") == 0
        _, new = await proxy.live_shared("same", "https://fixture.invalid/live", {}, "src")
        await anext(new)
        await one.aclose()
        await two.aclose()
        assert old_upstream._linger is None
        assert proxy.recovery_status()["shared_upstreams"] == 1
        assert api.c.active.count("src") == 1
        proxy.interrupt()
        await proxy.stop_owned()
        await new.aclose()
        assert api.c.active.count("src") == 0


async def test_failed_http_cleanup_retains_ownership_and_is_reported(api: Api) -> None:
    client = AsyncMock()
    response = AsyncMock()
    response.aclose.side_effect = OSError("fixture")
    session = HttpSession(client, None, response, "src", True)
    api.c.proxy._http.add(session)
    api.c.active.inc("src")
    result = (await api.post("/playback/recovery/stop", json={"confirm": True})).json()
    assert result["failed"] == 1 and result["stopped"] == 0
    client.aclose.assert_awaited()
    # The session that would not stop is reported and still counted, but nobody is kept from playing.
    status = (await api.get("/playback/recovery")).json()
    assert status["active_sessions"] == 1 and status["paused"] is False
    assert (await api.get("/playback/generation")).status_code == 200
    response.aclose.side_effect = None
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).json()["failed"] == 0
    assert api.c.active.count("src") == 0


async def test_inflight_http_admission_is_owned_and_canceled(api: Api) -> None:
    entered = asyncio.Event()
    client = AsyncMock()
    client.build_request = lambda *a, **k: httpx.Request("GET", "https://fixture.invalid/film")

    async def send(*args, **kwargs):
        entered.set()
        await asyncio.Event().wait()

    client.send.side_effect = send
    api.c.proxy._client_factory = lambda **kw: client
    task = asyncio.create_task(api.c.proxy.passthrough("https://fixture.invalid/film", {}, "src"))
    await entered.wait()
    assert api.c.proxy.recovery_status()["http_sessions"] == 1
    api.c.proxy.interrupt()
    result = await api.c.proxy.stop_owned()
    assert result["failed"] == 0
    with pytest.raises(asyncio.CancelledError):
        await task
    client.aclose.assert_awaited()


async def test_hls_spawn_racing_stop_never_escapes_ownership(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    from tests.test_hls_admission import Process

    entered, release = asyncio.Event(), asyncio.Event()
    proc = Process()

    async def spawn(*args, **kwargs):
        entered.set()
        await release.wait()
        Path(args[-1]).write_text("#EXTM3U\n#EXTINF:2,\nseg.ts\n")
        return proc

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
    request = asyncio.create_task(start(api.c.proxy, "racing"))
    await entered.wait()
    stop = asyncio.create_task(api.post("/playback/recovery/stop", json={"confirm": True}))
    generation = api.c.proxy.generation
    while api.c.proxy.generation == generation:
        await asyncio.sleep(0)
    release.set()
    with pytest.raises(Forbidden):
        await request
    result = (await stop).json()
    assert proc.stopped and result["active_sessions"] == result["failed"] == 0


async def test_a_restart_after_a_stop_does_not_come_back_paused(api: Api) -> None:
    from app.container import build_container, shutdown, startup

    await api.post("/playback/recovery/stop", json={"confirm": True})
    # A hub stopped by an earlier version stored the pause; it must not be picked up again either.
    await api.c.app_settings._put("playback_recovery_paused", True)
    restarted = build_container(api.c.settings)
    try:
        await startup(restarted, start_background=False)
        assert restarted.proxy.recovery_status()["paused"] is False
        restarted.proxy.ensure_running(restarted.proxy.generation)
    finally:
        await shutdown(restarted)


async def test_a_stream_started_during_the_stop_is_not_a_failed_stop(harness) -> None:
    proxy, _, processes, _ = harness
    await start(proxy, "old")
    proxy.interrupt()
    real = proxy._stop_hls
    late = []

    async def stop_then_start(key, **kwargs):
        await real(key, **kwargs)
        if not late:  # a viewer starts a channel while the stop is still clearing the old ones
            late.append(asyncio.create_task(start(proxy, "new")))

    proxy._stop_hls = stop_then_start
    result = await proxy.stop_owned()
    proxy._stop_hls = real
    await late[0]
    assert result["stopped"] == 1 and result["failed"] == 0
    assert proxy.recovery_status()["hls_sessions"] == 1 and not processes[-1].stopped


async def test_stop_frees_the_stream_slots_of_what_it_stopped(api: Api) -> None:
    from app.services.streams import Delivery

    streams = api.c.streams
    served = streams.admit("u", "p", "tv", "ch:s:1", title="One", kind="channel", client="android_tv", limit=1)
    served.delivery = Delivery.plan("hls")
    direct = streams.admit("u", "p", "phone", "lib:s:2", title="Two", kind="movie", client="web", limit=None)
    direct.delivery = Delivery.plan("direct")
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).status_code == 200
    # The stream this server served is gone; the one played straight from its source was not stopped.
    assert [r.ref for r in streams.active("u")] == ["lib:s:2"]
