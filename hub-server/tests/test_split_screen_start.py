"""Split screen started from a channel that is being watched (incident of 2026-12-27).

Three things turned the pair away or killed it at once:
- a channel the device had zapped away from still held a connection (it is cleared after a minute),
  so the pair was refused as ``multiview_capacity``;
- the pane that opened the channel just let go again met the upstream proxy's teardown (503),
  and that one refusal ended the pair;
- the other pane then answered 403 for the rest of its life.
"""

from __future__ import annotations

import asyncio
import logging
from pathlib import Path
from typing import Any

import pytest

from app.proxy.stream_proxy import HLS_REOPEN_DELAYS_S, StreamProxy, UpstreamRefused, Viewer
from app.services.errors import Conflict, Forbidden
from tests.conftest import Api
from tests.test_hls_admission import Clock
from tests.test_multiview_api import fixture_pair

REFUSED = b"Error opening input files: Server returned 503 Service Unavailable\n"
PENDING = b""  # the source has not answered yet: ``Ffmpeg.refuse`` makes it refuse later
PLAYLIST = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nseg.ts\n"


class Ffmpeg:
    """One ffmpeg: it plays (writes a playlist), or the source refuses it and it exits at once."""

    def __init__(self, playlist: Path, refusal: bytes | None) -> None:
        self.stderr = asyncio.StreamReader()
        self.returncode: int | None = None
        self.stopped = False
        if refusal is None:
            playlist.write_text(PLAYLIST)
        elif refusal:
            self.stderr.feed_data(refusal)
            self.stderr.feed_eof()
            self.returncode = 1

    def refuse(self, refusal: bytes = REFUSED) -> None:
        self.stderr.feed_data(refusal)
        self.stderr.feed_eof()
        self.returncode = 1

    def terminate(self) -> None:
        self.stopped = True
        if self.returncode is None:
            self.returncode = 0
            self.stderr.feed_eof()

    kill = terminate

    async def wait(self) -> int | None:
        return self.returncode


class Source:
    """What the source answers to each open, in order; once the list is used up it plays."""

    def __init__(self, monkeypatch: pytest.MonkeyPatch) -> None:
        self.refusals: list[bytes | None] = []
        self.started: list[Ffmpeg] = []

        async def spawn(*args: Any, **kwargs: Any) -> Ffmpeg:
            proc = Ffmpeg(Path(args[-1]), self.refusals.pop(0) if self.refusals else None)
            self.started.append(proc)
            return proc

        monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)


@pytest.fixture
def source(monkeypatch: pytest.MonkeyPatch) -> Source:
    return Source(monkeypatch)


@pytest.fixture
def rig(tmp_path: Path, source: Source) -> tuple[StreamProxy, Clock, Source]:
    clock = Clock()
    return StreamProxy(lambda **kwargs: None, tmp_path, clock=clock, sleep=clock.sleep), clock, source


def tv(ref: str, session: str = "tv") -> Viewer:
    return Viewer("p", "Channel", "channel", ref, session_id=session)


async def watch(proxy: StreamProxy, key: str, who: Viewer | None = None, maximum: int = 2, **more: Any) -> Any:
    return await proxy.hls_session(
        key,
        "https://provider.invalid/" + key,
        {},
        live=True,
        transcode="none",
        source_id="src",
        max_connections=maximum,
        viewer=who,
        **more,
    )


async def reserve(proxy: StreamProxy, maximum: int = 2) -> str:
    members = {"one": ("src", maximum), "two": ("src", maximum)}
    return await proxy.reserve_pair("p", "tv", members, generation=proxy.generation)


# ---------------------------------------------------------------- the device's own leftovers


async def test_a_channel_the_device_zapped_away_from_does_not_refuse_its_pair(rig) -> None:
    proxy, _, source = rig
    await watch(proxy, "zapped", tv("ch:src:1108"))  # left three seconds ago, still open
    await watch(proxy, "one", tv("ch:src:1109"))  # being watched: it becomes a pane
    # Two connections allowed and both in use by this one device: the pair could never be admitted.
    with pytest.raises(Conflict) as refused:
        await reserve(proxy)
    assert refused.value.code == "source_busy"
    # What the multiview route does first: every live stream of this device gives its connection back.
    assert await proxy.release_replaced("p", "tv", None) == 2
    assert all(p.stopped for p in source.started) and proxy._source_use("src") == 0
    lease = await reserve(proxy)
    await proxy.release_pair(lease, "p", "tv")


async def test_only_this_devices_own_streams_give_way_to_its_pair(rig) -> None:
    proxy, _, source = rig
    await watch(proxy, "phone", tv("ch:src:5", session="phone"), maximum=4)
    shared = await watch(proxy, "shared", tv("ch:src:6"), maximum=4)
    await watch(proxy, "shared", Viewer("q", "Channel", "channel", "ch:src:6", session_id="other"), maximum=4)
    assert await proxy.release_replaced("p", "tv", None) == 0
    assert not any(p.stopped for p in source.started) and proxy._hls["shared"] is shared
    await proxy.shutdown()


async def test_a_pair_takes_the_place_of_a_stream_nobody_polls_any_more(rig, caplog) -> None:
    proxy, clock, source = rig
    await watch(proxy, "left", maximum=3)
    await watch(proxy, "watched", maximum=3)
    # Three connections, two in use: the pair needs two. One of them is still being asked for.
    with caplog.at_level(logging.INFO), pytest.raises(Conflict) as refused:
        await reserve(proxy, maximum=3)
    assert refused.value.code == "multiview_capacity"
    # The refusal is in the log with what it counted.
    [line] = [r for r in caplog.records if r.message == "multiview pair refused"]
    assert (line.reason, line.in_use, line.limit) == ("capacity", 2, 3)
    clock.now += 10
    proxy._hls["watched"].last_access = clock.now  # its player asked for the playlist just now
    lease = await reserve(proxy, maximum=3)
    # The one nobody asked for in ten seconds gave way; the one being watched was not touched.
    assert source.started[0].stopped and not source.started[1].stopped
    await proxy.release_pair(lease, "p", "tv")
    await proxy.shutdown()


async def test_a_pair_that_cannot_fit_stops_nobody(rig) -> None:
    proxy, clock, source = rig
    await watch(proxy, "idle", tv("ch:src:5", session="phone"))
    clock.now += 6  # paused or stalled for a moment: not polled, not yet reaped
    await watch(proxy, "active", tv("ch:src:6", session="tablet"))
    stopped: list[str] = []
    proxy._background[object()] = ("src", lambda: stopped.append("analysis"))
    # Two connections, one watched now: stopping the idle one would still not admit two panes.
    with pytest.raises(Conflict) as refused:
        await reserve(proxy)
    assert refused.value.code == "multiview_capacity"
    assert "idle" in proxy._hls and not any(p.stopped for p in source.started) and not stopped
    await proxy.shutdown()


async def test_a_pair_on_a_source_with_one_connection_stops_nobody(rig) -> None:
    proxy, clock, source = rig
    await watch(proxy, "idle", tv("ch:src:5", session="phone"), maximum=1)
    clock.now += 6
    with pytest.raises(Conflict) as refused:
        await reserve(proxy, maximum=1)
    assert refused.value.code == "multiview_capacity"
    assert "idle" in proxy._hls and not source.started[0].stopped
    await proxy.shutdown()


async def test_a_panes_channel_another_device_left_open_gives_way_to_the_pair(rig) -> None:
    proxy, clock, source = rig
    await watch(proxy, "one", tv("ch:src:1109", session="phone"), maximum=4)
    # Still polled by the other device: the pair may not take it.
    with pytest.raises(Conflict) as refused:
        await reserve(proxy, maximum=4)
    assert refused.value.code == "source_busy" and not source.started[0].stopped
    clock.now += 30  # abandoned, and not reaped for another half minute
    assert await proxy.release_replaced("p", "tv", None) == 0  # not this device's to release
    lease = await reserve(proxy, maximum=4)
    assert source.started[0].stopped and "one" not in proxy._hls
    await proxy.release_pair(lease, "p", "tv")


# ---------------------------------------------------------------- the source's teardown window


async def test_a_live_start_refused_with_503_is_asked_for_again(rig, caplog) -> None:
    proxy, clock, source = rig
    source.refusals = [REFUSED, REFUSED]
    with caplog.at_level(logging.INFO):
        sess = await watch(proxy, "one", tv("ch:src:1"))
    assert len(source.started) == 3 and source.started[2].returncode is None
    assert sess.proc is source.started[2] and proxy._hls["one"] is sess
    assert clock.now >= sum(HLS_REOPEN_DELAYS_S[:2])
    # Whoever asked is still the session's viewer, and each retry is in the log with the status.
    assert ("p", "tv") in sess.watchers and proxy._source_use("src") == 1
    again = [r for r in caplog.records if r.message == "live source refused at start; asking again"]
    assert [(r.upstream_status, r.attempt) for r in again] == [("503", 1), ("503", 2)]
    await proxy.shutdown()


async def test_a_source_that_keeps_refusing_fails_after_a_few_tries(rig) -> None:
    proxy, _, source = rig
    source.refusals = [REFUSED] * 10
    with pytest.raises(UpstreamRefused) as refused:
        await watch(proxy, "one")
    assert refused.value.status == "503"
    assert len(source.started) == 1 + len(HLS_REOPEN_DELAYS_S)
    assert "one" not in proxy._hls and proxy._source_use("src") == 0 and not proxy._reopening


async def test_a_refusal_that_is_not_a_server_error_is_not_retried(rig) -> None:
    proxy, _, source = rig
    source.refusals = [b"Server returned 403 Forbidden (access denied)\n", None]
    with pytest.raises(UpstreamRefused) as refused:
        await watch(proxy, "one")
    assert refused.value.status == "403" and len(source.started) == 1


async def test_a_refused_pane_keeps_its_place_in_the_pair_while_it_is_asked_for_again(rig) -> None:
    proxy, clock, source = rig
    lease = await reserve(proxy)
    await watch(proxy, "two", pair_lease_id=lease)
    source.refusals = [REFUSED]
    seen: list[int] = []

    async def during_the_wait() -> None:
        seen.append(proxy._source_use("src"))  # the reservation counts while the pane's session is away

    clock.poll = during_the_wait
    sess = await watch(proxy, "one", pair_lease_id=lease)
    clock.poll = None
    assert sess.proc.returncode is None and lease in proxy._pairs
    assert seen and set(seen) == {2}
    assert not source.started[0].stopped  # the other pane was never touched
    await proxy.release_pair(lease, "p", "tv")


def second_request_asleep(proxy: StreamProxy, clock: Clock, source: Source, act: Any = None) -> None:
    """Two requests wait on one start. The source refuses it while the second is asleep between two
    looks, and the second looks again only once the first is waiting to ask the source again
    (``act`` runs then, first)."""
    reopening = asyncio.Event()
    sleepers = 0

    async def sleep(seconds: float) -> None:
        nonlocal sleepers
        if seconds == HLS_REOPEN_DELAYS_S[0] and not reopening.is_set():
            if act is not None:
                await act()
            reopening.set()
        elif not reopening.is_set():
            sleepers += 1
            if sleepers == 2:
                source.started[0].refuse()
                await reopening.wait()
        await clock.sleep(seconds)

    proxy._sleep = sleep


async def test_a_second_request_waits_for_the_retry_instead_of_failing(rig) -> None:
    proxy, clock, source = rig
    source.refusals = [PENDING]
    second_request_asleep(proxy, clock, source)
    one, two = await asyncio.gather(watch(proxy, "one"), watch(proxy, "one"))
    # One of them asked again; the other found the session gone, waited, and got the same new one.
    assert one is two and one.proc is source.started[1] and one.proc.returncode is None
    assert len(source.started) == 2 and not proxy._reopening
    await proxy.shutdown()


async def test_two_requests_that_both_ask_again_open_the_channel_once(rig) -> None:
    proxy, _, source = rig
    source.refusals = [REFUSED]
    one, two = await asyncio.gather(watch(proxy, "one"), watch(proxy, "one"))
    assert one is two and one.proc.returncode is None and not proxy._reopening
    await proxy.shutdown()


def during_the_wait(proxy: StreamProxy, clock: Clock, act: Any) -> None:
    """Run ``act`` once, while a refused start waits to ask the source again."""
    done: list[bool] = []

    async def sleep(seconds: float) -> None:
        if seconds == HLS_REOPEN_DELAYS_S[0] and not done:
            done.append(True)
            await act()
        await clock.sleep(seconds)

    proxy._sleep = sleep


async def test_a_pane_whose_pair_ended_during_the_wait_is_not_opened(rig) -> None:
    proxy, clock, source = rig
    lease = await reserve(proxy)
    source.refusals = [REFUSED]
    during_the_wait(proxy, clock, lambda: proxy.release_pair(lease, "p", "tv"))
    with pytest.raises(Forbidden) as refused:
        await watch(proxy, "one", pair_lease_id=lease)
    assert refused.value.code == "multiview_expired"
    assert len(source.started) == 1 and not proxy._hls and not proxy._reopening


async def test_a_retry_does_not_take_a_connection_someone_else_got_during_the_wait(rig) -> None:
    proxy, clock, source = rig
    source.refusals = [REFUSED]
    during_the_wait(proxy, clock, lambda: watch(proxy, "other", tv("ch:src:2", session="phone"), maximum=1))
    with pytest.raises(Conflict) as refused:
        await watch(proxy, "one", tv("ch:src:1"), maximum=1)
    assert refused.value.code == "source_busy"
    assert len(source.started) == 2 and list(proxy._hls) == ["other"] and not proxy._reopening
    await proxy.shutdown()


async def test_a_channel_left_during_the_wait_is_not_opened_again(rig) -> None:
    proxy, clock, source = rig
    source.refusals = [REFUSED]

    async def zap() -> None:
        # Not in ``_hls`` while it waits, so nothing is stopped; but the device is no longer waiting.
        assert await proxy.release_replaced("p", "tv", "ch:src:1") == 0
        await watch(proxy, "other", tv("ch:src:2"))

    during_the_wait(proxy, clock, zap)
    with pytest.raises(ConnectionError):
        await watch(proxy, "one", tv("ch:src:1"))
    # The channel left is not brought back to hold a connection nobody reads.
    assert list(proxy._hls) == ["other"] and proxy._source_use("src") == 1
    assert len(source.started) == 2 and not proxy._reopening
    await proxy.shutdown()


async def test_a_channel_someone_else_still_waits_for_is_opened_again(rig) -> None:
    proxy, clock, source = rig
    source.refusals = [PENDING]
    second_request_asleep(proxy, clock, source, lambda: proxy.release_replaced("p", "tv", "ch:src:1"))
    one, two = await asyncio.gather(
        watch(proxy, "one", tv("ch:src:1")), watch(proxy, "one", tv("ch:src:1", session="phone"))
    )
    assert one is two and one.proc is source.started[1] and list(one.watchers) == [("p", "phone")]
    await proxy.shutdown()


# ---------------------------------------------------------------- over HTTP, as the TV does it


def pane_urls(payload: dict[str, Any]) -> list[str]:
    return ["/api/v1/stream/" + pane["url"].split("/stream/")[1] for pane in payload["panes"]]


async def instant(_seconds: float) -> None:
    await asyncio.sleep(0)


async def test_split_screen_survives_the_upstream_closing_the_channel_just_left(api: Api, source: Source) -> None:
    _, request = await fixture_pair(api)
    api.c.proxy._sleep = instant
    payload = (await api.post("/playback/multiview", json=request)).json()
    first, second = pane_urls(payload)
    source.refusals = [REFUSED]  # the channel that was being watched is still being torn down
    assert (await api.client.get(first)).status_code == 200
    assert (await api.client.get(second)).status_code == 200
    assert len(source.started) == 3 and len(api.c.proxy._hls) == 2
    await api.c.proxy.shutdown()


async def test_a_pane_that_cannot_start_does_not_take_the_other_pane_down(api: Api, source: Source, caplog) -> None:
    _, request = await fixture_pair(api)
    api.c.proxy._sleep = instant
    payload = (await api.post("/playback/multiview", json=request)).json()
    first, second = pane_urls(payload)
    source.refusals = [REFUSED] * (1 + len(HLS_REOPEN_DELAYS_S))
    with caplog.at_level(logging.INFO):
        failed = await api.client.get(first)
    assert failed.status_code == 502
    # The pair is still there: the other pane plays, and the failed pane's next request starts it.
    assert payload["lease_id"] in api.c.proxy._pairs
    assert (await api.client.get(second)).status_code == 200
    assert (await api.client.get(first)).status_code == 200
    messages = [r.getMessage() for r in caplog.records]
    assert "multiview pane did not start; pair kept" in messages
    assert "refused 502 upstream_error on GET /api/v1/stream/-/index.m3u8" in messages
    assert not any(payload["lease_id"] in m or first.split("/")[4] in m for m in messages)
    await api.c.proxy.shutdown()


async def test_split_screen_is_admitted_over_the_devices_own_lingering_channel(api: Api, source: Source) -> None:
    source_id, request = await fixture_pair(api)
    # The device zapped through a third channel of the source a moment ago: its session is still open.
    await api.c.proxy.hls_session(
        "lingering",
        "https://provider.invalid/third",
        {},
        live=True,
        transcode="none",
        source_id=source_id,
        max_connections=2,
        viewer=Viewer(api.profile_id, "Third", "channel", "ch:x:3", session_id=api.identity()["session_id"]),
    )
    response = await api.post("/playback/multiview", json=request)
    assert response.status_code == 200, response.text
    assert source.started[0].stopped and "lingering" not in api.c.proxy._hls
    await api.c.proxy.shutdown()


async def test_the_old_players_poll_while_the_panes_resolve_does_not_refuse_the_pair(
    api: Api, source: Source, monkeypatch: pytest.MonkeyPatch
) -> None:
    source_id, request = await fixture_pair(api)
    single = await api.post(
        "/playback/resolve",
        json={**request["panes"][0], "recovery_generation": request["recovery_generation"]},
    )
    assert single.status_code == 200, single.text
    grant = api.c.tokens.verify(single.json()["url"].split("/stream/")[1].split("/")[0])
    key = f"{grant.source_id}:{grant.url}:none"
    me = Viewer(api.profile_id, "One", "channel", request["panes"][0]["id"], session_id=api.identity()["session_id"])

    async def poll() -> None:
        await api.c.proxy.hls_session(
            key, grant.url, {}, live=True, transcode="none", source_id=source_id, max_connections=2, viewer=me
        )

    await poll()  # the channel being watched
    real, polled = api.c.playback.resolve, []

    async def resolve(*args: Any, **kwargs: Any) -> Any:
        found = await real(*args, **kwargs)
        if not polled:  # the single player's token still plays: one more playlist request gets in
            polled.append(True)
            await poll()
        return found

    monkeypatch.setattr(api.c.playback, "resolve", resolve)
    response = await api.post("/playback/multiview", json=request)
    assert polled and response.status_code == 200, response.text
    assert key not in api.c.proxy._hls and all(p.stopped for p in source.started)
    await api.c.proxy.shutdown()
