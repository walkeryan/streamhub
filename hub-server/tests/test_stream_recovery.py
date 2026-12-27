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
    from app.proxy.stream_proxy import CaptureSlot

    proxy, _, processes, _ = harness
    await start(proxy, "old")
    late = []

    async def end_recording() -> None:
        # A viewer starts a channel while the stop is still ending a recording: it exists when the
        # stop counts what it left behind.
        late.append(await start(proxy, "new"))
        proxy._captures.discard(slot)

    slot = CaptureSlot("source-b", stop=end_recording)
    proxy._captures.add(slot)
    proxy.interrupt()
    result = await proxy.stop_owned()
    assert late and proxy._hls["new"] is late[0]
    assert result["stopped"] == 2 and result["failed"] == 0
    assert proxy.recovery_status()["hls_sessions"] == 1 and not processes[-1].stopped


async def test_the_stop_ends_only_what_was_there_when_it_began(harness) -> None:
    """Playback is let in again while the stop runs (a TV asks again by itself about a second after
    it): a stream or a pair started meanwhile is not stopped by it."""
    proxy, _, processes, _ = harness
    await start(proxy, "old")
    old_pair = await proxy.reserve_pair(
        "p", "s", {"a": ("source-c", 2), "b": ("source-c", 2)}, generation=proxy.generation
    )
    client, response = AsyncMock(), AsyncMock()
    started, leases = [], []

    async def slow_close() -> None:
        # Asked for after the stop began, while it closes a connection: before it gets to HLS and pairs.
        started.append(await start(proxy, "new", source="source-b"))
        leases.append(
            await proxy.reserve_pair(
                "p", "s", {"one": ("source-b", 3), "two": ("source-b", 3)}, generation=proxy.generation
            )
        )

    response.aclose.side_effect = slow_close
    proxy._http.add(HttpSession(client, None, response, "src", True))
    proxy.interrupt()
    result = await proxy.stop_owned()
    assert result["stopped"] == 2 and result["failed"] == 0
    assert processes[0].stopped and "old" not in proxy._hls and old_pair not in proxy._pairs
    assert proxy._hls["new"] is started[0] and not processes[-1].stopped
    assert leases[0] in proxy._pairs
    await proxy.shutdown()


async def test_what_is_handed_out_while_the_stop_stores_its_epochs_stays_good(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    from app.container import build_container, shutdown, startup

    entered, release = asyncio.Event(), asyncio.Event()
    real = api.c.app_settings._put

    async def slow(key, value):
        entered.set()
        await release.wait()
        return await real(key, value)

    monkeypatch.setattr(api.c.app_settings, "_put", slow)
    stop = asyncio.create_task(api.post("/playback/recovery/stop", json={"confirm": True}))
    await entered.wait()
    # The stop has begun and nothing is paused: a viewer presses Play now.
    epoch = (await api.get("/playback/generation")).json()["generation"]
    grant = StreamGrant(
        api.profile_id, "source", "https://provider.invalid/x", {}, "proxy", False, None, False, **api.identity()
    )
    token = api.c.tokens.issue(grant)
    release.set()
    assert (await stop).status_code == 200
    monkeypatch.undo()
    after = await api.post("/playback/resolve", json={"id": "missing", "recovery_generation": epoch})
    assert after.status_code == 404  # let through to the resolver; not 403 playback_stopped
    assert api.c.tokens.verify(token) is not None
    # And they are the ones a restart comes back with.
    restarted = build_container(api.c.settings)
    try:
        await startup(restarted, start_background=False)
        assert restarted.proxy.recovery_epoch == epoch and restarted.tokens.verify(token) is not None
    finally:
        await shutdown(restarted)


async def test_an_old_token_request_caught_mid_check_by_the_stop_starts_nothing(
    api: Api, monkeypatch: pytest.MonkeyPatch
) -> None:
    from types import SimpleNamespace

    c = api.c
    grant = StreamGrant(
        api.profile_id, "source", "https://provider.invalid/film", {}, "proxy", False, None, False, **api.identity()
    )
    token = c.tokens.issue(grant)
    entered, release = asyncio.Event(), asyncio.Event()
    real = c.guard.require_grant

    async def slow(g):
        entered.set()
        await release.wait()
        return await real(g)

    async def get(_id):
        return SimpleNamespace(id="source", enabled=True)

    opened = []

    async def passthrough(url, headers, source_id, rng, *, generation=None, **kw):
        c.proxy.ensure_running(generation)  # the proxy's own check of when the start was let in
        opened.append(generation)

        async def body():
            yield b"video"

        return 200, {}, body()

    monkeypatch.setattr(c.guard, "require_grant", slow)
    monkeypatch.setattr(c.sources, "get", get)
    monkeypatch.setattr(c.sources, "max_connections", lambda s: None)
    monkeypatch.setattr(c.proxy, "passthrough", passthrough)
    request = asyncio.create_task(api.client.get("/api/v1/stream/" + token))
    await entered.wait()
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).status_code == 200
    release.set()
    response = await request
    # The token died while its request was being checked: it is not stamped as let in after the stop.
    assert response.status_code == 403 and response.json()["code"] == "playback_paused"
    assert not opened


async def test_a_room_playlist_request_let_in_before_the_stop_starts_nothing(monkeypatch: pytest.MonkeyPatch) -> None:
    from types import SimpleNamespace

    from app.services.room_playback import RoomPlayback

    seen = {}

    async def hls_session(*args, generation=None, **kwargs):
        seen["generation"] = generation

    rooms = RoomPlayback.__new__(RoomPlayback)
    rooms.proxy = SimpleNamespace(hls_session=hls_session)
    rooms._settings = None
    session = SimpleNamespace(
        key="room",
        url="https://provider.invalid/film",
        headers={},
        source_id="s",
        max_connections=1,
        video="copy",
        codec=None,
        color_convert=False,
        width=None,
        audio_track=None,
        start_s=0,
        sid="sid",
    )
    monkeypatch.setattr(rooms, "_viewer", lambda s: None, raising=False)
    await rooms._start(session, 7)
    # The request's own generation goes to the proxy, which refuses it when a stop came in between.
    assert seen["generation"] == 7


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


async def test_a_stream_started_during_the_stop_keeps_its_slot(api: Api) -> None:
    from app.proxy.stream_proxy import CaptureSlot
    from app.services.streams import Delivery

    streams = api.c.streams

    async def end_recording() -> None:
        # Asked for while the stop is still ending a recording: it is counted, as any stream is.
        new = streams.admit("u", "p", "tv", "ch:s:2", title="Two", kind="channel", client="android_tv", limit=1)
        new.delivery = Delivery.plan("hls")
        api.c.proxy._captures.discard(slot)

    slot = CaptureSlot("src", stop=end_recording)
    api.c.proxy._captures.add(slot)
    old = streams.admit("u", "p", "tv", "ch:s:1", title="One", kind="channel", client="android_tv", limit=1)
    old.delivery = Delivery.plan("hls")
    assert (await api.post("/playback/recovery/stop", json={"confirm": True})).json()["failed"] == 0
    assert [r.ref for r in streams.active("u")] == ["ch:s:2"]
