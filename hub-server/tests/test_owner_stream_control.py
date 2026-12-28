"""The owner's controls on the dashboard: stop one stream, stop a user's streams, send a message.

``POST /system/streams/{id}/stop``, ``POST /system/users/{id}/streams/stop``, ``POST /system/messages``
(system.manage) and ``GET /inbox`` (any signed-in device). A stop is not a ban: old tokens answer
403 ``stream_stopped``, the same title is refused on that device for ten seconds, then it plays again.
"""

from __future__ import annotations

import json
import time
from typing import Any

import httpx
import pytest
import respx

from app.proxy.stream_proxy import HttpSession
from app.services.errors import Forbidden
from app.services.inbox import MESSAGE_TTL_S, ONLINE_S, STOP_TTL_S, DeviceInbox
from app.services.playback import StreamGrant
from app.services.streams import DIRECT_STOP_GRACE_S, STOP_HOLD_S, Delivery, StreamRegistry
from tests.conftest import Api
from tests.people import Member, member, sign_in
from tests.test_dvr_integration import dvr_harness as base_dvr_harness
from tests.test_epg_integrity import add_source
from tests.test_feed_failover import hls, open_shared, shared_proxy, viewer
from tests.test_hls_admission import harness as base_harness
from tests.test_source_busy import Process
from tests.test_stream_sessions import ffmpeg as base_ffmpeg
from tests.test_stream_sessions import hls_channel, resolve, segment

harness = base_harness
dvr_harness = base_dvr_harness
ffmpeg = base_ffmpeg

FILM = "http://vod.example.test/film.mkv"
ADMIN_ROUTES = (
    ("/system/streams/0123456789abcdef/stop", None),
    ("/system/users/nobody/streams/stop", None),
    ("/system/messages", {"text": "Hello"}),
)


class Clock:
    def __init__(self, now: float = 1000.0) -> None:
        self.now = now

    def __call__(self) -> float:
        return self.now


class Wall:
    """The real time of day plus an offset a test moves: stream tokens are stamped with the real one."""

    def __init__(self) -> None:
        self.ahead = 0.0

    def __call__(self) -> float:
        return time.time() + self.ahead


@pytest.fixture
def wall(api: Api) -> Wall:
    wall = Wall()
    api.c.streams.wall = wall
    return wall


@pytest.fixture
def inbox_clock(api: Api) -> Clock:
    clock = Clock()
    api.c.inbox.clock = clock
    return clock


async def second_device(api: Api, who: Member) -> Member:
    """The same user signed in on another device."""
    return await sign_in(api, {"id": who.id, "profile_id": who.profile_id})


def admit(api: Api, who: Member, ref: str = "lib:shelf:film", **kw: Any) -> Any:
    identity = api._identity(who.tokens["access_token"])
    values: dict[str, Any] = {
        "title": "Harbour Lights",
        "kind": "movie",
        "client": "web",
        "limit": None,
        "delivery": Delivery.plan("proxy", source_id="shelf"),
        **kw,
    }
    return api.c.streams.admit(identity["user_id"], who.profile_id, identity["session_id"], ref, **values)


async def sessions(api: Api) -> list[dict[str, Any]]:
    r = await api.get("/system/dashboard")
    assert r.status_code == 200, r.text
    listed: list[dict[str, Any]] = r.json()["sessions"]
    return listed


async def inbox(who: Api | Member) -> dict[str, Any]:
    r = await who.get("/inbox")
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "private, no-store"
    body: dict[str, Any] = r.json()
    return body


# ---------------------------------------------------------------- who may
async def test_only_system_managers_stop_streams_and_send_messages(api: Api) -> None:
    family = await member(api, "family", name="Robin")
    deputy = await member(api, "family", name="Deputy", grants=["users.manage", "sources.manage"])
    for path, body in ADMIN_ROUTES:
        assert (await api.client.post("/api/v1" + path, json=body)).status_code == 401
        for who in (family, deputy):
            r = await who.post(path, json=body)
            assert r.status_code == 403 and r.json()["missing"] == ["system.manage"], path
    # The inbox is every signed-in device's own.
    assert (await api.client.get("/api/v1/inbox")).status_code == 401
    assert await inbox(family) == {"poll_s": 10, "messages": [], "stopped": []}
    operator = await member(api, "family", name="Operator", grants=["system.manage"])
    assert (await operator.post("/system/messages", json={"text": "Hello"})).status_code == 200


# ---------------------------------------------------------------- stop one stream
async def test_stopping_one_stream_ends_it_once(api: Api) -> None:
    robin = await member(api, "family", name="Robin")
    record = admit(api, robin)
    identity = api._identity(robin.tokens["access_token"])
    api.c.streams.note_handoff(
        identity["user_id"],
        robin.profile_id,
        identity["session_id"],
        "tmdb:movie:12",
        title="Elsewhere",
        service="netflix",
        address=None,
        home=True,
    )
    listed = {s["mode"]: s for s in await sessions(api)}
    assert listed["proxy"]["can_stop"] is True and listed["handoff"]["can_stop"] is False
    r = await api.post(f"/system/streams/{listed['proxy']['id']}/stop")
    assert r.status_code == 200 and r.json() == {"stopped": 1}
    assert [s["mode"] for s in await sessions(api)] == ["handoff"]
    assert record.key not in api.c.streams._records
    # It ended: a second stop finds nothing. A hand-off is in another app: there is nothing to stop.
    for stream_id in (listed["proxy"]["id"], listed["handoff"]["id"], "0123456789abcdef"):
        again = await api.post(f"/system/streams/{stream_id}/stop")
        assert again.status_code == 404 and again.json()["code"] == "stream_not_found"


@respx.mock(assert_all_mocked=False, assert_all_called=False)
async def test_a_token_issued_before_the_stop_is_refused(api: Api, wall: Wall, respx_mock: respx.MockRouter) -> None:
    respx_mock.route(host="hub.test").pass_through()
    respx_mock.get(FILM).mock(return_value=httpx.Response(200, content=b"film", headers={"content-type": "video/mp4"}))
    robin = await member(api, "family", name="Robin")
    source = await add_source(api)
    identity = api._identity(robin.tokens["access_token"])
    grant = StreamGrant(
        robin.profile_id, source["id"], FILM, {}, "proxy", False, None, False, content_ref="lib:shelf:film", **identity
    )
    token = api.c.tokens.issue(grant)
    issued = api.c.tokens.verify(token)
    assert issued is not None and issued.issued_ms is not None
    assert (await api.client.get(f"/api/v1/stream/{token}")).status_code == 200
    [session] = await sessions(api)
    assert (await api.post(f"/system/streams/{session['id']}/stop")).json() == {"stopped": 1}

    r = await api.client.get(f"/api/v1/stream/{token}")
    assert r.status_code == 403
    assert r.json() == {"code": "stream_stopped", "message": "The owner stopped this stream."}
    # The refused request does not count the stream again.
    with pytest.raises(Forbidden) as refused:
        await api.c.guard.viewer(issued)
    assert refused.value.code == "stream_stopped"
    assert await sessions(api) == []
    # A stream started after the stop is another matter: its token is newer.
    issued.issued_ms = int(wall() * 1000) + 1
    await api.c.guard.viewer(issued)
    assert [s["id"] for s in await sessions(api)] == [session["id"]]
    # A token from before ``ims`` existed knows its second only, and is held to the stop too.
    wall.ahead += 2
    assert (await api.post(f"/system/streams/{session['id']}/stop")).status_code == 200
    issued.issued_ms = None
    with pytest.raises(Forbidden):
        await api.c.guard.viewer(issued)


async def test_a_stopped_title_is_held_for_ten_seconds_on_that_device_only(
    api: Api, ffmpeg: list[Process], wall: Wall
) -> None:
    robin = await member(api, "family", name="Robin")
    descriptor, token = await hls_channel(api, robin)
    assert (await segment(api, token)).status_code == 200

    async def playing() -> list[dict[str, Any]]:
        return [s for s in await sessions(api) if s["content_id"] == descriptor["id"]]

    [session] = await playing()
    assert session["source_type"] == "m3u" and session["source_name"] and session["mode"] == "hls"
    assert (await api.post(f"/system/streams/{session['id']}/stop")).json() == {"stopped": 1}
    # The converted session is gone and its source connection with it.
    assert not api.c.proxy._hls
    playlist = await segment(api, token)
    assert playlist.status_code == 403 and playlist.json()["code"] == "stream_stopped"

    # The player's own retry does not bring it back.
    held = await resolve(robin, descriptor["id"])
    assert held.status_code == 403
    assert held.json() == {"code": "stream_stopped", "message": "The owner stopped this stream."}
    assert await playing() == []
    # Another device of the same person was not stopped.
    assert api.c.streams.held(robin.id, "another-device", descriptor["id"]) is False
    tablet = await second_device(api, robin)
    assert (await resolve(tablet, descriptor["id"])).status_code == 200

    wall.ahead += STOP_HOLD_S - 1
    assert (await resolve(robin, descriptor["id"])).status_code == 403
    wall.ahead += 1
    # Not a ban: after the hold the viewer starts it again, and the new token plays.
    again = await resolve(robin, descriptor["id"])
    assert again.status_code == 200, again.text
    fresh = str(again.json()["url"]).split("/stream/", 1)[1].split("/", 1)[0]
    assert (await segment(api, fresh)).status_code == 200
    # The notice this device never asked for was about the old stream: it must not end the new one.
    assert (await inbox(robin))["stopped"] == []
    # The old token stays dead.
    assert (await segment(api, token)).status_code == 403
    await api.c.proxy.shutdown()


async def test_a_stopped_channel_is_held_for_split_screen_too(api: Api, wall: Wall) -> None:
    from tests.test_multiview_api import fixture_pair

    _, body = await fixture_pair(api)
    identity = api.identity()
    ref = body["panes"][1]["id"]
    record = api.c.streams.admit(
        identity["user_id"],
        api.profile_id,
        identity["session_id"],
        ref,
        title="Two",
        kind="channel",
        client="web",
        limit=None,
    )
    api.c.streams.stop(record)
    held = await api.post("/playback/multiview", json=body)
    assert held.status_code == 403 and held.json()["code"] == "stream_stopped"
    assert not api.c.proxy._pairs
    wall.ahead += STOP_HOLD_S
    assert (await api.post("/playback/multiview", json=body)).status_code == 200
    await api.c.proxy.shutdown()


def test_a_stop_is_forgotten_when_its_tokens_have_expired() -> None:
    wall = Clock(5000.0)
    streams = StreamRegistry(wall=wall, stopped_keep_s=60.0)
    record = streams.admit("u", "p", "tv", "ch:a:1", title="One", kind="channel", client="web", limit=None)
    record.aliases.add("tmdb:tv:7")
    streams.stop(record)
    grant = StreamGrant("p", "a", "http://x", {}, "hls", True, None, False, content_ref="ch:a:1", session_id="tv")
    grant.issued_ms = int(wall.now * 1000)
    assert streams.stopped("u", grant) and streams.held("u", "tv", "tmdb:tv:7")
    assert not streams.held("u", "phone", "ch:a:1") and not streams.held("v", "tv", "ch:a:1")
    wall.now += STOP_HOLD_S
    assert streams.stopped("u", grant) and not streams.held("u", "tv", "ch:a:1")
    wall.now += 60.0
    assert not streams.stopped("u", grant)
    # The next stop drops what is left of the old one.
    streams.stop(streams.admit("u", "p", "tv", "ch:a:2", title="Two", kind="channel", client="web", limit=None))
    assert set(streams._stopped) == {("u", "tv", "ch:a:2")}


# ---------------------------------------------------------------- stop a user's streams
async def test_stopping_a_users_streams_ends_all_of_theirs_and_nobody_elses(api: Api) -> None:
    robin = await member(api, "family", name="Robin")
    tablet = await second_device(api, robin)
    sam = await member(api, "family", name="Sam")
    admit(api, robin, "lib:shelf:film")
    admit(api, tablet, "ch:panel:101", title="News", kind="channel")
    admit(api, sam, "lib:shelf:other", title="Other")
    r = await api.post(f"/system/users/{robin.id}/streams/stop")
    assert r.status_code == 200 and r.json() == {"stopped": 2}
    assert [s["user_id"] for s in await sessions(api)] == [sam.id]
    # Each of the two devices is told about its own stream, and only that one.
    assert [s["content_ids"] for s in (await inbox(robin))["stopped"]] == [["lib:shelf:film"]]
    assert [s["content_ids"] for s in (await inbox(tablet))["stopped"]] == [["ch:panel:101"]]
    assert (await inbox(sam))["stopped"] == []
    # Nothing left to stop.
    assert (await api.post(f"/system/users/{robin.id}/streams/stop")).json() == {"stopped": 0}
    missing = await api.post("/system/users/nobody/streams/stop")
    assert missing.status_code == 404 and missing.json()["code"] == "not_found"


async def test_the_stopped_device_is_told_once_by_the_ids_its_player_knows(api: Api) -> None:
    robin = await member(api, "family", name="Robin")
    tablet = await second_device(api, robin)
    record = admit(api, robin, "lib:shelf:film", delivery=Delivery.plan("direct", source_id="shelf"))
    record.aliases.update({"tmdb:movie:12", "lib:other:film"})
    [session] = await sessions(api)
    assert session["mode"] == "direct" and session["can_stop"] is True
    assert (await api.post(f"/system/streams/{session['id']}/stop")).status_code == 200
    assert (await inbox(tablet))["stopped"] == []
    assert (await inbox(api))["stopped"] == []
    [stop] = (await inbox(robin))["stopped"]
    assert stop["content_ids"] == ["lib:shelf:film", "lib:other:film", "tmdb:movie:12"] and stop["at"]
    assert (await inbox(robin))["stopped"] == []


# ---------------------------------------------------------------- the proxy
async def test_stop_viewer_frees_an_upstream_only_this_device_uses(tmp_path) -> None:
    proxy = shared_proxy(tmp_path)
    try:
        stream = await open_shared(proxy, viewer())
        assert await proxy.stop_viewer("p", None, "ch:games:north") == 0
        assert await proxy.stop_viewer("p", "phone", "ch:games:north") == 0
        assert proxy._source_use("games") == 1
        assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 1
        assert proxy._source_use("games") == 0 and "games:north" not in proxy._shared
        with pytest.raises(StopAsyncIteration):
            await anext(stream)
    finally:
        proxy.interrupt()
        await proxy.stop_owned()


async def test_stop_viewer_leaves_what_another_viewer_or_a_recording_uses(tmp_path) -> None:
    proxy = shared_proxy(tmp_path)
    try:
        mine = await open_shared(proxy, viewer())
        theirs = await open_shared(proxy, viewer("q", "living-room"))
        assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 0
        assert proxy._source_use("games") == 1 and not proxy._shared["games:north"].closed
        await theirs.aclose()
        tap = proxy.tap_shared("games:north")
        assert tap is not None
        assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 0
        assert not proxy._shared["games:north"].closed
        tap.close()
        await mine.aclose()
    finally:
        proxy.interrupt()
        await proxy.stop_owned()


async def test_stop_viewer_ends_this_devices_hls_session_and_film_transfer(harness) -> None:
    proxy, _, _, _ = harness
    old = await hls(proxy, "north", viewer())
    other = await hls(proxy, "south", viewer("q", "living-room", "ch:games:south"), maximum=2)

    class Upstream:
        closed = False

        async def aclose(self) -> None:
            self.closed = True

    film = viewer(ref="lib:games:film")
    mine = HttpSession(Upstream(), None, source_id="source-b", viewer=film)
    theirs = HttpSession(Upstream(), None, source_id="source-b", viewer=viewer("q", "living-room", "lib:games:film"))
    proxy._http.update({mine, theirs})

    assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 1
    assert old.proc.stopped and "north" not in proxy._hls
    assert not other.proc.stopped and "south" in proxy._hls
    assert mine in proxy._http  # another title of this device is not touched
    assert await proxy.stop_viewer("p", "tv", "lib:games:film") == 1
    assert mine.client.closed and mine not in proxy._http
    assert not theirs.client.closed and theirs in proxy._http
    # Nobody was paused: the generation playback runs under did not move.
    assert proxy.generation == other.generation
    proxy._http.discard(theirs)
    await proxy.shutdown()


# ---------------------------------------------------------------- messages
async def test_a_message_reaches_each_target_device_once(api: Api, inbox_clock: Clock) -> None:
    robin = await member(api, "family", name="Robin")
    tablet = await second_device(api, robin)
    sam = await member(api, "family", name="Sam")
    for who in (robin, sam):
        await inbox(who)  # these two have the app open

    r = await api.post("/system/messages", json={"text": "  Dinner in 5 minutes  ", "user_id": robin.id})
    assert r.status_code == 200, r.text
    sent = r.json()
    owner = next(p for p in (await api.client.get("/api/v1/profiles")).json() if p["id"] == api.profile_id)
    assert set(sent) == {"id", "expires_at", "screens"} and sent["screens"] == 1 and len(sent["id"]) == 16
    for device in (robin, tablet):
        [message] = (await inbox(device))["messages"]
        assert message["text"] == "Dinner in 5 minutes" and message["id"] == sent["id"]
        assert message["from_name"] == owner["name"] and message["sent_at"]
        assert (await inbox(device))["messages"] == []
    assert (await inbox(sam))["messages"] == []
    assert (await inbox(api))["messages"] == []

    # To the screen that plays one stream: that device only.
    admit(api, tablet)
    [session] = await sessions(api)
    r = await api.post("/system/messages", json={"text": "Turn it down", "stream_id": session["id"]})
    assert r.status_code == 200 and r.json()["screens"] == 1
    assert (await inbox(robin))["messages"] == []
    assert [m["text"] for m in (await inbox(tablet))["messages"]] == ["Turn it down"]

    # To everyone; oldest first. The device it was sent from is not one of the screens.
    for text in ("One", "Two"):
        r = await api.post("/system/messages", json={"text": text})
    assert r.json()["screens"] == 3
    for device in (robin, tablet, sam):
        assert [m["text"] for m in (await inbox(device))["messages"]] == ["One", "Two"]
        assert (await inbox(device))["messages"] == []
    assert (await inbox(api))["messages"] == []


async def test_the_senders_own_screen_is_not_counted_and_not_shown_the_message(api: Api) -> None:
    await inbox(api)  # the owner's Dashboard tab asks too
    alone = await api.post("/system/messages", json={"text": "Anyone there?"})
    assert alone.json()["screens"] == 0  # nobody else has the app open
    owner_id = api._identity(api.headers["Authorization"].removeprefix("Bearer "))["user_id"]
    mine = await api.post("/system/messages", json={"text": "To my other screens", "user_id": owner_id})
    assert mine.json()["screens"] == 0
    assert (await inbox(api))["messages"] == []
    # Another device of the owner is a screen like any other.
    phone = await sign_in(api, {"id": owner_id, "profile_id": api.profile_id})
    assert [m["text"] for m in (await inbox(phone))["messages"]] == ["Anyone there?", "To my other screens"]
    assert (await api.post("/system/messages", json={"text": "Again"})).json()["screens"] == 1


def test_a_shared_device_does_not_give_one_users_items_to_the_next() -> None:
    """ "Who's watching?" hands the same auth session to another user."""
    box = DeviceInbox(clock=Clock())
    box.collect("robin", "shared-tv")
    box.note_stop("robin", "shared-tv", ["lib:adult:film", "tmdb:movie:9"])
    sent = box.send("Bed time", "Owner", user_id="robin", session_id="shared-tv")
    assert sent["screens"] == 1
    # Sam takes the device before it asked.
    assert box.collect("sam", "shared-tv") == {"poll_s": 10, "messages": [], "stopped": []}
    assert box.screens(user_id="robin", session_id="shared-tv") == 0
    # Back with Robin: both are still theirs, once.
    got = box.collect("robin", "shared-tv")
    assert [m["text"] for m in got["messages"]] == ["Bed time"]
    assert [s["content_ids"] for s in got["stopped"]] == [["lib:adult:film", "tmdb:movie:9"]]
    assert box.collect("robin", "shared-tv") == {"poll_s": 10, "messages": [], "stopped": []}


async def test_a_message_to_a_stream_is_for_the_person_who_plays_it(api: Api) -> None:
    robin = await member(api, "family", name="Robin")
    admit(api, robin)
    [session] = await sessions(api)
    assert (await api.post("/system/messages", json={"text": "Turn it down", "stream_id": session["id"]})).is_success
    session_id = api._identity(robin.tokens["access_token"])["session_id"]
    # The device goes to someone else before it asked: they do not get it.
    assert api.c.inbox.collect("someone-else", session_id)["messages"] == []
    assert [m["text"] for m in (await inbox(robin))["messages"]] == ["Turn it down"]


def test_a_stop_notice_is_dropped_when_the_device_starts_that_title_again() -> None:
    box = DeviceInbox(clock=Clock())
    box.note_stop("u", "tv", ["ch:a:1", "ch:a:1-hd"])
    box.note_stop("u", "tv", ["ch:a:2"])
    box.note_stop("u", "phone", ["ch:a:1"])
    box.forget_stops("u", "tv", {"ch:a:1-hd", "ch:a:9"})
    assert [s["content_ids"] for s in box.collect("u", "tv")["stopped"]] == [["ch:a:2"]]
    assert [s["content_ids"] for s in box.collect("u", "phone")["stopped"]] == [["ch:a:1"]]


async def test_a_message_waits_two_minutes_and_screens_counts_open_apps(api: Api, inbox_clock: Clock) -> None:
    robin = await member(api, "family", name="Robin")
    sam = await member(api, "family", name="Sam")
    await inbox(robin)
    inbox_clock.now += ONLINE_S - 1
    assert (await api.post("/system/messages", json={"text": "Still there?", "user_id": robin.id})).json()[
        "screens"
    ] == 1
    inbox_clock.now += 1
    # Nobody has the app open now; the message still waits.
    late = (await api.post("/system/messages", json={"text": "Hello", "user_id": robin.id})).json()
    assert late["screens"] == 0
    inbox_clock.now += MESSAGE_TTL_S - ONLINE_S - 1
    assert (await api.post("/system/messages", json={"text": "For Sam", "user_id": sam.id})).status_code == 200
    assert [m["text"] for m in (await inbox(robin))["messages"]] == ["Still there?", "Hello"]
    inbox_clock.now += MESSAGE_TTL_S
    assert (await inbox(sam))["messages"] == []  # two minutes passed: gone


async def test_a_message_must_be_short_and_name_one_target(api: Api) -> None:
    robin = await member(api, "family", name="Robin")
    admit(api, robin)
    [session] = await sessions(api)
    for body in (
        {},
        {"text": ""},
        {"text": "   "},
        {"text": "x" * 201},
        {"text": "Hello", "user_id": robin.id, "stream_id": session["id"]},
    ):
        assert (await api.post("/system/messages", json=body)).status_code == 422, body
    assert (await api.post("/system/messages", json={"text": "x" * 200})).status_code == 200
    r = await api.post("/system/messages", json={"text": "Hello", "user_id": "nobody"})
    assert r.status_code == 404 and r.json()["code"] == "not_found"
    r = await api.post("/system/messages", json={"text": "Hello", "stream_id": "0123456789abcdef"})
    assert r.status_code == 404 and r.json()["code"] == "stream_not_found"
    # None of the refused ones was queued.
    assert [len(m["text"]) for m in (await inbox(robin))["messages"]] == [200]


def test_the_inbox_keeps_a_bounded_list() -> None:
    clock = Clock()
    box = DeviceInbox(clock=clock)
    for n in range(250):
        box.send(f"m{n}", "Owner")
        box.note_stop("u", "tv", [f"ch:a:{n}"])
    got = box.collect("u", "tv")
    assert len(got["messages"]) == 200 and got["messages"][-1]["text"] == "m249"
    assert len(got["stopped"]) == 200
    assert box.screens() == 1 and box.screens(user_id="v") == 0 and box.open_by_user() == {"u": 1}
    clock.now += ONLINE_S
    assert box.screens() == 0 and box.open_by_user() == {}


# ---------------------------------------------------------------- the dashboard
async def test_people_lists_every_user_also_the_idle_ones(api: Api, inbox_clock: Clock) -> None:
    await member(api, "family", name="zoe")
    robin = await member(api, "family", name="Robin")
    tablet = await second_device(api, robin)
    idle = (await api.post("/users", json={"name": "Alex", "role_id": "family"})).json()
    await inbox(robin)
    await inbox(tablet)
    admit(api, robin)
    body = (await api.get("/system/dashboard")).json()
    people = body["people"]
    names = [p["name"] for p in people]
    assert names == sorted(names, key=str.casefold) and {"Alex", "Robin", "zoe"} < set(names)
    assert len(people) == len((await api.get("/users")).json())
    for person in people:
        assert set(person) == {"user_id", "name", "profile_id", "status", "last_seen_at", "screens_open"}
    by_id = {p["user_id"]: p for p in people}
    assert by_id[robin.id]["screens_open"] == 2 and by_id[robin.id]["last_seen_at"]
    assert by_id[robin.id]["profile_id"] == robin.profile_id and by_id[robin.id]["status"] == "active"
    # Never signed in, plays nothing: listed all the same.
    assert by_id[idle["id"]]["last_seen_at"] is None and by_id[idle["id"]]["screens_open"] == 0
    assert not [s for s in body["sessions"] if s["user_id"] == idle["id"]]
    [session] = [s for s in body["sessions"] if s["user_id"] == robin.id]
    assert session["source_type"] is None and session["can_stop"] is True  # no such source row
    inbox_clock.now += ONLINE_S
    people = (await api.get("/system/dashboard")).json()["people"]
    assert all(p["screens_open"] == 0 for p in people)


async def test_an_adult_title_is_stopped_without_being_named(api: Api, caplog: pytest.LogCaptureFixture) -> None:
    robin = await member(api, "family", name="Robin")
    admit(api, robin, "lib:shelf:private", title=None)
    listed = await api.get("/system/dashboard")
    [session] = listed.json()["sessions"]
    assert session["title"] is None and session["content_id"] is None and session["can_stop"] is True
    assert "lib:shelf:private" not in listed.text
    with caplog.at_level("INFO"):
        sent = await api.post("/system/messages", json={"text": "A word, please", "stream_id": session["id"]})
        stopped = await api.post(f"/system/streams/{session['id']}/stop")
    assert sent.status_code == 200 and stopped.json() == {"stopped": 1}
    for text in (sent.text, stopped.text, (await api.get("/system/dashboard")).text, json.dumps(await inbox(api))):
        assert "lib:shelf:private" not in text
    # The log says who was stopped, never what, and never a message's text.
    logged = "\n".join(f"{r.getMessage()} {r.__dict__}" for r in caplog.records)
    assert "owner stopped stream" in logged
    assert "lib:shelf:private" not in logged and "A word, please" not in logged
    # Only the device that played it learns which of its titles ended.
    assert (await inbox(robin))["stopped"][0]["content_ids"] == ["lib:shelf:private"]


# ---------------------------------------------------------------- a direct stream
async def test_a_direct_stream_that_keeps_playing_is_listed_again(api: Api, inbox_clock: Clock) -> None:
    """The hub serves no bytes of it: the stream only ends when its player obeys the inbox."""
    clock = Clock()
    api.c.streams.clock = clock
    robin = await member(api, "family", name="Robin")
    session_id = api._identity(robin.tokens["access_token"])["session_id"]
    admit(api, robin, delivery=Delivery.plan("direct", source_id="shelf"))
    [session] = await sessions(api)
    assert (await api.post(f"/system/streams/{session['id']}/stop")).json() == {"stopped": 1}
    assert await sessions(api) == [] and api.c.streams.active(robin.id) == []
    # A progress report before its player could know of the stop changes nothing.
    clock.now += DIRECT_STOP_GRACE_S - 1
    api.c.streams.heartbeat(robin.id, session_id, "lib:shelf:film")
    assert await sessions(api) == []
    assert (await api.post(f"/system/streams/{session['id']}/stop")).status_code == 404
    # Still reporting after that: it did not stop. It is listed, counted and can be stopped again.
    clock.now += 1
    api.c.streams.heartbeat(robin.id, session_id, "lib:shelf:film")
    [still] = await sessions(api)
    assert still["id"] == session["id"] and len(api.c.streams.active(robin.id)) == 1
    assert (await api.post(f"/system/streams/{session['id']}/stop")).json() == {"stopped": 1}
    # The notice waits for a player that does not ask (a hidden tab), and it is one notice, not two.
    inbox_clock.now += STOP_TTL_S * 10
    assert len((await inbox(robin))["stopped"]) == 1
    # The player obeyed and said so: the stream is gone for good.
    api.c.streams.release(robin.id, session_id, "lib:shelf:film")
    clock.now += DIRECT_STOP_GRACE_S
    api.c.streams.heartbeat(robin.id, session_id, "lib:shelf:film")
    assert await sessions(api) == []


async def test_a_direct_stream_started_again_is_a_new_stream(api: Api, wall: Wall) -> None:
    robin = await member(api, "family", name="Robin")
    direct = Delivery.plan("direct", source_id="shelf")
    admit(api, robin, delivery=direct)
    [session] = await sessions(api)
    assert (await api.post(f"/system/streams/{session['id']}/stop")).json() == {"stopped": 1}
    admit(api, robin, delivery=direct)  # the viewer's own Try again, after the hold
    [again] = await sessions(api)
    assert again["id"] == session["id"]
    assert (await inbox(robin))["stopped"] == []


def test_a_stop_notice_of_a_converted_stream_lasts_two_minutes() -> None:
    clock = Clock()
    box = DeviceInbox(clock=clock)
    box.note_stop("u", "tv", ["ch:a:1"])
    box.note_stop("u", "tv", ["lib:a:2"], direct=True)
    clock.now += STOP_TTL_S
    assert [s["content_ids"] for s in box.collect("u", "tv")["stopped"]] == [["lib:a:2"]]


# ---------------------------------------------------------------- a channel with a rewind buffer
async def buffered(proxy: Any, who: Any, profile: str = "p") -> dict[str, Any]:
    leased: dict[str, Any] = await proxy.buffer_lease(
        "source:https://fixture.invalid/live:none",
        profile,
        "https://fixture.invalid/live",
        {},
        source_id="source",
        max_connections=1,
        generation=proxy.generation,
        viewer=who,
    )
    return leased


async def test_stop_viewer_ends_a_buffered_channel_only_this_device_watches(dvr_harness) -> None:
    proxy, manager, _, processes, _, _ = dvr_harness
    await buffered(proxy, viewer())
    assert proxy._source_use("source") == 1 and manager.leases
    # Another channel, another device: nothing of theirs.
    assert await proxy.stop_viewer("p", "tv", "ch:games:south") == 0
    assert await proxy.stop_viewer("p", "phone", "ch:games:north") == 0
    assert not processes[0].stopped
    # The stopped player cannot give its lease back (its token is refused), so the stop takes it.
    assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 1
    assert processes[0].stopped and manager.key is None and not manager.leases
    assert proxy._source_use("source") == 0
    await proxy.shutdown()


async def test_stop_viewer_leaves_a_buffer_someone_else_uses(dvr_harness) -> None:
    proxy, manager, _, processes, _, _ = dvr_harness
    await buffered(proxy, viewer())
    theirs = await buffered(proxy, viewer("q", "living-room"), "q")
    assert await proxy.stop_viewer("p", "tv", "ch:games:north") == 0
    assert not processes[0].stopped and list(manager.leases) == [theirs["lease_id"]]
    # The same profile on another device: its lease cannot be told from this device's, so both stay.
    await buffered(proxy, viewer("q", "bedroom"), "q")
    assert await proxy.stop_viewer("q", "bedroom", "ch:games:north") == 0
    assert not processes[0].stopped and len(manager.leases) == 2
    await proxy.shutdown()
