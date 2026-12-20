"""A film that is left paused gives its source connection back (``StreamProxy``, ``lets_go``).

The source here is an account with a connection limit that serves any path by Range and counts the
transfers it has open. A paused player is one that takes nothing more of what it is handed: for a
passthrough that is a response nobody reads, for a web VOD session a playlist that is still reloaded
while no segment is asked for.
"""

from __future__ import annotations

import asyncio
import os
import shutil
import time
from pathlib import Path
from typing import Any

import httpx
import pytest
import respx

from app.proxy import stream_proxy
from app.proxy.stream_proxy import PAUSED_RELEASE_S, VOD_DONE_IDLE_S, StreamProxy, Viewer, VodPlan, body_span
from app.services.errors import Conflict
from app.services.playback import StreamGrant
from tests.conftest import Api
from tests.test_upstream_session_pin import Ffmpeg, new_proxy
from tests.test_web_vod import FILM_URL, MANAGER, add_film

EPISODE_URL = f"{MANAGER}/series/alice/s3cret/9.mkv"
FILM = bytes(range(256)) * 2
STEP = 64
FFMPEG = os.environ.get("STREAMHUB_TEST_FFMPEG") or shutil.which("ffmpeg")


class Transfer(httpx.AsyncByteStream):
    """A file transfer the source counts until it is closed."""

    def __init__(self, source: Source, data: bytes) -> None:
        self.source, self.data, self.closed = source, data, False
        source.open += 1

    async def __aiter__(self) -> Any:
        for at in range(0, len(self.data), STEP):
            yield self.data[at : at + STEP]

    async def aclose(self) -> None:
        if not self.closed:
            self.closed = True
            self.source.open -= 1


class Source:
    def __init__(self, router: respx.MockRouter, *, limit: int = 2) -> None:
        router.route(method="GET", host=httpx.URL(MANAGER).host).mock(side_effect=self.answer)
        self.limit = limit
        self.open = 0
        self.asked: list[tuple[str, str | None]] = []  # (movie or series, Range)
        self.ignores_range = False

    def answer(self, request: httpx.Request) -> httpx.Response:
        wanted = request.headers.get("range")
        self.asked.append((request.url.path.split("/")[1], wanted))
        if self.open >= self.limit:
            return httpx.Response(503)
        if wanted is None or self.ignores_range:
            return httpx.Response(200, stream=Transfer(self, FILM), headers={"content-length": str(len(FILM))})
        first, _, last = wanted.removeprefix("bytes=").partition("-")
        start, end = int(first), int(last) if last else len(FILM) - 1
        span = {"content-range": f"bytes {start}-{end}/{len(FILM)}", "content-length": str(end - start + 1)}
        return httpx.Response(206, stream=Transfer(self, FILM[start : end + 1]), headers=span)


class Player:
    """One proxy on a clock the test moves, with the source's chunks kept small."""

    def __init__(self, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
        monkeypatch.setattr(stream_proxy, "CHUNK", STEP)
        self.now = 0.0
        self.proxy: StreamProxy = new_proxy(tmp_path / "transcode", clock=lambda: self.now)

    async def later(self, seconds: float) -> None:
        self.now += seconds
        await self.proxy._sweep()

    async def film(self, wanted: str | None = "bytes=100-", *, limit: int = 2, **kw: Any) -> Any:
        kw = {"lets_go": True, **kw}
        status, _, body = await self.proxy.passthrough(FILM_URL, {}, "s", wanted, max_connections=limit, **kw)
        assert status in (200, 206)
        return body

    async def episode(self, *, limit: int = 2) -> Any:
        _, _, body = await self.proxy.passthrough(EPISODE_URL, {}, "s", "bytes=0-", max_connections=limit)
        return body


@pytest.fixture
def player(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Player:
    return Player(tmp_path, monkeypatch)


async def rest_of(body: Any) -> bytes:
    return b"".join([chunk async for chunk in body])


# ---------------------------------------------------------------- passthrough
@respx.mock
async def test_a_film_left_paused_gives_its_connection_back_and_carries_on(
    player: Player, respx_mock: respx.MockRouter
) -> None:
    source = Source(respx_mock, limit=1)
    film = await player.film(limit=1)
    taken = await anext(film) + await anext(film)
    # The player's buffer is full and it takes nothing more. For a while that is a player that is playing.
    await player.later(PAUSED_RELEASE_S - 1)
    assert source.open == 1 and player.proxy._source_use("s") == 1
    with pytest.raises(Conflict):
        await player.episode(limit=1)
    # It is paused: the source's one connection is free, and nobody is named as holding it.
    await player.later(2)
    assert source.open == 0 and player.proxy._source_use("s") == 0 and player.proxy.active_viewers("s") == []
    episode = await player.episode(limit=1)
    assert await rest_of(episode) == FILM and source.open == 0
    # Play: the film carries on at the byte after the last one it handed over, on the response it had.
    assert taken + await rest_of(film) == FILM[100:]
    assert source.asked == [("movie", "bytes=100-"), ("series", "bytes=0-"), ("movie", "bytes=228-511")]
    assert source.open == 0 and player.proxy._source_use("s") == 0


@respx.mock
async def test_a_paused_film_that_cannot_come_back_ends_and_takes_no_connection(
    player: Player, respx_mock: respx.MockRouter
) -> None:
    source = Source(respx_mock, limit=1)
    film = await player.film(limit=1)
    await anext(film)
    await player.later(PAUSED_RELEASE_S)
    episode = await player.episode(limit=1)
    await anext(episode)
    # The only connection is someone else's by now: the film's response ends where it was, as when a
    # source drops a transfer, and the episode is not disturbed. The player's next request gets the reason.
    assert await rest_of(film) == b""
    assert source.open == 1 and player.proxy._source_use("s") == 1 and source.asked[-1][0] == "series"
    with pytest.raises(Conflict):
        await player.film(limit=1)
    await episode.aclose()


@respx.mock
async def test_a_source_that_answers_the_wrong_part_is_not_passed_on(
    player: Player, respx_mock: respx.MockRouter
) -> None:
    source = Source(respx_mock)
    film = await player.film()
    await anext(film)
    await player.later(PAUSED_RELEASE_S)
    source.ignores_range = True  # the whole file from its first byte, whatever was asked
    assert await rest_of(film) == b""
    assert source.asked[-1] == ("movie", "bytes=164-511") and source.open == 0 and player.proxy._source_use("s") == 0


@respx.mock
async def test_only_what_the_route_marks_lets_go(player: Player, respx_mock: respx.MockRouter) -> None:
    source = Source(respx_mock)
    episode = await player.episode()
    unmarked = await player.film(lets_go=False)
    await anext(episode), await anext(unmarked)
    await player.later(PAUSED_RELEASE_S * 30)
    assert source.open == 2 and player.proxy._source_use("s") == 2
    assert len(await rest_of(episode)) == len(FILM) - STEP and len(await rest_of(unmarked)) == len(FILM) - 100 - STEP
    assert [wanted for _, wanted in source.asked] == ["bytes=0-", "bytes=100-"]


@respx.mock
async def test_a_player_that_keeps_reading_keeps_its_connection(player: Player, respx_mock: respx.MockRouter) -> None:
    source = Source(respx_mock)
    film = await player.film()
    taken = b""
    for _ in range(4):
        taken += await anext(film)
        await player.later(PAUSED_RELEASE_S - 1)  # a slow reader, never a paused one
    assert source.open == 1 and taken + await rest_of(film) == FILM[100:]
    assert source.asked == [("movie", "bytes=100-")]


@respx.mock
async def test_a_whole_file_answer_carries_on_by_range(player: Player, respx_mock: respx.MockRouter) -> None:
    source = Source(respx_mock)
    film = await player.film(None)  # no Range asked: 200 and the file's length
    taken = await anext(film)
    await player.later(PAUSED_RELEASE_S)
    assert source.open == 0
    assert taken + await rest_of(film) == FILM and source.asked == [("movie", None), ("movie", "bytes=64-511")]


@respx.mock
async def test_a_seek_during_the_pause_replaces_the_parked_transfer(
    player: Player, respx_mock: respx.MockRouter
) -> None:
    source = Source(respx_mock)
    film = await player.film(pin_key="viewer")
    await anext(film)
    await player.later(PAUSED_RELEASE_S)
    assert source.open == 0
    # The viewer moves the position while paused: a new request, which opens the connection again.
    sought = await player.film("bytes=400-", pin_key="viewer")
    assert await anext(sought) == FILM[400:464] and source.open == 1
    # The response from before the seek, if it is ever read again, ends without touching the new one.
    assert await rest_of(film) == b"" and source.open == 1 and player.proxy._source_use("s") == 1
    assert await rest_of(sought) == FILM[464:] and source.open == 0


@respx.mock
async def test_a_player_that_leaves_during_the_pause_leaves_nothing_behind(
    player: Player, respx_mock: respx.MockRouter
) -> None:
    source = Source(respx_mock)
    film = await player.film()
    await anext(film)
    await player.later(PAUSED_RELEASE_S)
    await film.aclose()
    assert source.open == 0 and player.proxy._source_use("s") == 0 and player.proxy._http == set()
    assert source.asked == [("movie", "bytes=100-")]


def test_where_a_body_sits_in_its_file() -> None:
    assert body_span(206, {"content-range": "bytes 100-511/512"}) == (100, 511, 512)
    assert body_span(206, {"content-range": "bytes 0-9/*"}) == (0, 9, None)
    assert body_span(206, {"content-range": "items 0-9/10"}) is None and body_span(206, {}) is None
    assert body_span(200, {"content-length": "512"}) == (0, 511, 512)
    assert body_span(200, {}) == (0, None, None)
    assert body_span(302, {"content-length": "0"}) is None


# ---------------------------------------------------------------- web VOD sessions
@pytest.fixture
def ffmpeg(monkeypatch: pytest.MonkeyPatch) -> Ffmpeg:
    stub = Ffmpeg()
    monkeypatch.setattr(asyncio, "create_subprocess_exec", stub.spawn)
    return stub


async def playlist(player: Player, who: str = "viewer", start_s: int = 0, *, url: str = FILM_URL, **kw: Any) -> Any:
    """What a playlist request does: the session of this viewer's playback from ``start_s``."""
    kw = {"lets_go": True, "max_connections": 1, "viewer": Viewer(who, "The Mill", "movie"), **kw}
    vod = VodPlan(video="copy", family=who, start_s=start_s)
    return await player.proxy.hls_session(
        f"{who}:{start_s}", url, {}, live=False, transcode="none", source_id="s", vod=vod, **kw
    )


async def test_a_web_film_left_paused_is_parked_and_its_playlist_ends_there(player: Player, ffmpeg: Ffmpeg) -> None:
    proxy = player.proxy
    film = await playlist(player)
    # Playing: the playlist is reloaded and a segment is asked for every few seconds, for a long time.
    for _ in range(100):
        await playlist(player)
        assert proxy.hls_by_sid(film.sid) is film
        await player.later(4)
    assert film.proc.returncode is None and not film.complete and proxy._source_use("s") == 1
    # Paused: the playlist is still reloaded, and no segment is asked for. The last one was four seconds ago.
    for _ in range(int(PAUSED_RELEASE_S // 4) - 2):
        await playlist(player)
        await player.later(4)
    assert film.proc.returncode is None and proxy._source_use("s") == 1
    await playlist(player)
    await player.later(8)
    # ffmpeg is stopped and the source's connection is free; what was produced stays, as a film that ends there.
    assert film.parked and film.complete and film.proc.returncode is not None
    assert proxy._source_use("s") == 0 and proxy.active_viewers("s") == []
    produced = (film.workdir / "index.m3u8").read_text()
    assert "seg_00000.ts" in produced and produced.rstrip().endswith("#EXT-X-ENDLIST")
    # The paused player's requests are answered by the same session; nothing is started for them.
    assert await playlist(player) is film and proxy.hls_by_sid(film.sid) is film and len(ffmpeg.runs) == 1
    # Someone else's episode gets the one connection.
    episode = await playlist(player, "other", url=EPISODE_URL, lets_go=False, viewer=Viewer("other", "Ep", "episode"))
    assert episode.proc.returncode is None and len(ffmpeg.runs) == 2 and proxy._source_use("s") == 1
    await proxy.stop_hls("other:0")
    # Played to where it ends, the player asks for the film from there: a new session, and the parked one goes.
    carried_on = await playlist(player, start_s=600)
    assert carried_on is not film and carried_on.proc.returncode is None and not film.workdir.exists()
    assert list(proxy._hls) == ["viewer:600"] and ffmpeg.runs[2][ffmpeg.runs[2].index("-ss") + 1] == "600"
    await proxy.shutdown()


async def test_a_parked_film_nobody_comes_back_to_is_cleared_away(player: Player, ffmpeg: Ffmpeg) -> None:
    film = await playlist(player)
    await player.later(PAUSED_RELEASE_S / 2)
    await playlist(player)
    await player.later(PAUSED_RELEASE_S / 2)
    assert film.parked and film.workdir.exists()
    # A closed playlist is not reloaded. Kept as long as a finished film is, then removed.
    await player.later(VOD_DONE_IDLE_S - 60)
    assert film.workdir.exists() and "viewer:0" in player.proxy._hls
    await player.later(61)
    assert not film.workdir.exists() and player.proxy._hls == {}


async def test_sessions_that_are_not_marked_or_are_kept_stay_as_they_are(player: Player, ffmpeg: Ffmpeg) -> None:
    proxy = player.proxy
    episode = await playlist(player, "kid", url=EPISODE_URL, lets_go=False, max_connections=3)
    room = await playlist(player, "room", max_connections=3)
    proxy.keep("room:0")
    for _ in range(100):
        await playlist(player, "kid", url=EPISODE_URL, lets_go=False, max_connections=3)
        await player.later(4)
    assert episode.proc.returncode is None and room.proc.returncode is None
    assert not episode.parked and not room.parked and proxy._source_use("s") == 2
    await proxy.shutdown()


@pytest.mark.skipif(not FFMPEG, reason="ffmpeg is not installed")
async def test_real_ffmpeg_stopped_for_a_pause_leaves_a_playlist_that_ends(tmp_path: Path) -> None:
    assert FFMPEG
    clip = tmp_path / "film.mkv"
    # Two minutes: read at twice playback speed after a thirty-second burst, ffmpeg is at it for most of a minute.
    made = await asyncio.create_subprocess_exec(
        FFMPEG,
        *("-hide_banner", "-loglevel", "error", "-nostdin"),
        *("-f", "lavfi", "-i", "testsrc=size=160x90:rate=10"),
        *("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"),
        *("-t", "120", "-c:v", "mpeg4", "-g", "20", "-c:a", "ac3", str(clip)),
        stdout=asyncio.subprocess.DEVNULL,
        stderr=asyncio.subprocess.PIPE,
    )
    _, stderr = await made.communicate()
    assert made.returncode == 0, stderr.decode(errors="replace")
    proxy = StreamProxy(lambda **kwargs: None, tmp_path / "transcode", ffmpeg=FFMPEG)
    plan = VodPlan(video="transcode", hw="none", codec="mpeg4", width=160, family="viewer")
    film = await proxy.hls_session("film", str(clip), {}, live=False, transcode="none", vod=plan, lets_go=True)
    try:
        assert film.proc.returncode is None
        film.last_segment = time.monotonic() - PAUSED_RELEASE_S - 1
        await proxy._sweep()
        assert film.parked and film.complete and film.proc.returncode is not None
        lines = (film.workdir / "index.m3u8").read_text().splitlines()
        assert lines[-1] == "#EXT-X-ENDLIST" and lines.count("#EXT-X-ENDLIST") == 1
        segments = [line for line in lines if line.endswith(".ts")]
        assert segments and all((film.workdir / name).stat().st_size > 0 for name in segments)
        # Not the whole film: it ends where ffmpeg was stopped.
        assert sum(float(line[8:].rstrip(",")) for line in lines if line.startswith("#EXTINF:")) < 110
        assert proxy.hls_by_sid(film.sid) is film
    finally:
        await proxy.shutdown()
    assert not film.workdir.exists()


# ---------------------------------------------------------------- which streams the routes mark
def grant(api: Api, url: str, **kw: Any) -> str:
    fields: dict[str, Any] = {"kind": "movie", "client": "web", **api.identity(), **kw}
    mode = "hls" if fields.get("vod_video") else "proxy"
    return api.c.tokens.issue(StreamGrant(api.profile_id, "iptv", url, {}, mode, False, None, False, **fields))


@respx.mock(assert_all_mocked=False, assert_all_called=False)
async def test_the_routes_mark_films_from_a_limited_source_only(
    api: Api, ffmpeg: Ffmpeg, respx_mock: respx.MockRouter, monkeypatch: pytest.MonkeyPatch
) -> None:
    respx_mock.route(host="hub.test").pass_through()
    Source(respx_mock, limit=9)
    await add_film(api, max_connections=2)
    marked: list[tuple[str, bool]] = []
    direct, session = api.c.proxy.passthrough, api.c.proxy.hls_session

    async def passthrough(*args: Any, lets_go: bool = False, **kw: Any) -> Any:
        marked.append(("direct", lets_go))
        return await direct(*args, lets_go=lets_go, **kw)

    async def hls_session(*args: Any, lets_go: bool = False, **kw: Any) -> Any:
        marked.append(("hls", lets_go))
        return await session(*args, lets_go=lets_go, **kw)

    monkeypatch.setattr(api.c.proxy, "passthrough", passthrough)
    monkeypatch.setattr(api.c.proxy, "hls_session", hls_session)

    async def direct_play(url: str = FILM_URL, **kw: Any) -> bool:
        response = await api.client.get(f"/api/v1/stream/{grant(api, url, **kw)}", headers={"Range": "bytes=0-"})
        assert response.status_code == 206, response.text
        return marked.pop() == ("direct", True)

    async def web_vod(**kw: Any) -> bool:
        token = grant(api, FILM_URL, **{"vod_video": "copy", "length_known": True, **kw})
        response = await api.client.get(f"/api/v1/stream/{token}/index.m3u8")
        assert response.status_code == 200, response.text
        return marked.pop() == ("hls", True)

    # A film played as it is, on a TV or in a browser.
    assert await direct_play() and await direct_play(client="android_tv")
    # An episode keeps its connection through a pause; so does a channel.
    assert not await direct_play(EPISODE_URL, kind="episode") and not await direct_play(kind=None)
    # A film converted for a browser, when the browser was told how long it is and so carries on past a parked end.
    assert await web_vod()
    assert not await web_vod(length_known=False, start_s=5)
    assert not await web_vod(client="android_tv", start_s=10)
    assert not await web_vod(kind="episode", start_s=15)
    await api.c.proxy.shutdown()


@respx.mock(assert_all_mocked=False, assert_all_called=False)
async def test_a_source_without_a_connection_limit_is_left_alone(
    api: Api, respx_mock: respx.MockRouter, monkeypatch: pytest.MonkeyPatch
) -> None:
    respx_mock.route(host="hub.test").pass_through()
    Source(respx_mock, limit=9)
    await add_film(api)
    marked: list[bool] = []
    direct = api.c.proxy.passthrough

    async def passthrough(*args: Any, lets_go: bool = False, **kw: Any) -> Any:
        marked.append(lets_go)
        return await direct(*args, lets_go=lets_go, **kw)

    monkeypatch.setattr(api.c.proxy, "passthrough", passthrough)
    response = await api.client.get(f"/api/v1/stream/{grant(api, FILM_URL)}", headers={"Range": "bytes=0-"})
    assert response.status_code == 206 and marked == [False]
