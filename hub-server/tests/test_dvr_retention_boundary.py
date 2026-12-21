from datetime import UTC, datetime, timedelta

from app.proxy.dvr import MAX_VOLUME, PARENT_RESERVE, DvrManager, VolumeProof


def fixture_manager(tmp_path, offsets, *, watched_session=False):
    now = datetime(2026, 11, 1, 18, 0, tzinfo=UTC)
    manager = DvrManager(
        tmp_path,
        enabled=True,
        watched_session=watched_session,
        now=lambda: now,
        verify=lambda _: VolumeProof(MAX_VOLUME, MAX_VOLUME, PARENT_RESERVE * 2),
    )
    directory = manager.reserve("fixture", "fixture")
    lines = ["#EXTM3U"]
    for i, offset in enumerate(offsets):
        name = f"seg_{i:05d}.ts"
        (directory / name).write_bytes(b"fixture")
        start = now + timedelta(seconds=offset)
        lines += [f"#EXT-X-PROGRAM-DATE-TIME:{start.isoformat()}", "#EXTINF:2,", name]
    (directory / "index.m3u8").write_text("\n".join(lines) + "\n")
    return manager, now


def test_full_hour_seek_between_sealed_segment_boundaries(tmp_path):
    manager, now = fixture_manager(tmp_path, range(-3661, -1, 2))
    window = manager.window("fixture")
    assert window["buffered_seconds"] >= 3600
    assert "TIME-OFFSET=1.000" in manager.manifest("fixture", now - timedelta(hours=1))


def test_manager_visible_future_entries_never_set_cutoff_or_evict_sealed_history(tmp_path):
    manager, now = fixture_manager(tmp_path, range(-3661, 501, 2))
    window = manager.window("fixture")
    assert window["buffered_seconds"] >= 3600
    assert window["end"] <= now
    assert len(manager.segments) <= 1862
    assert len(list(manager.directory.glob("seg_*.ts"))) <= 1862
    manager.manifest("fixture", window["end"] - timedelta(hours=1))


def test_stalled_input_uses_sealed_edge_without_inventing_recent_media(tmp_path):
    manager, now = fixture_manager(tmp_path, range(-4001, -301, 2))
    window = manager.window("fixture")
    assert window["buffered_seconds"] >= 3600
    assert window["end"] == now - timedelta(seconds=301)
    manager.manifest("fixture", window["end"] - timedelta(hours=1))


def test_quota_wins_over_hour_target(tmp_path):
    from app.proxy.dvr import HEADROOM

    manager, _ = fixture_manager(tmp_path, range(-3661, -1, 2))
    manager.verify = lambda _: VolumeProof(HEADROOM + 70, MAX_VOLUME, PARENT_RESERVE * 2)
    assert manager.window("fixture")["buffered_seconds"] < 3600
    assert sum(p.stat().st_size for p in manager.directory.glob("seg_*.ts")) <= 70


def test_only_dvr_input_is_paced_before_input(tmp_path):
    from app.proxy.stream_proxy import ffmpeg_args

    for live, buffered in [(True, True), (True, False), (False, False)]:
        args = ffmpeg_args(
            "ffmpeg",
            "https://fixture.invalid/live",
            {},
            tmp_path,
            live=live,
            buffered=buffered,
            transcode="none",
            vaapi_device="",
        )
        assert ("-re" in args) is buffered
        assert args[args.index("-c") + 1] == "copy"
        if buffered:
            assert args.index("-re") < args.index("-i")
            assert args[args.index("-hls_list_size") + 1] == "1862"


def test_watched_session_keeps_a_long_tune_and_clips_a_later_viewer(tmp_path):
    manager, now = fixture_manager(tmp_path, range(-7200, 0, 2))
    manager.watched_session = True
    joined = now - timedelta(seconds=91)
    assert manager.window("fixture")["buffered_seconds"] == 7200
    assert manager.window("fixture", joined)["buffered_seconds"] == 91
    assert manager.window("fixture", joined)["start"] == joined
    assert "TIME-OFFSET=1.000" in manager.manifest("fixture", joined, joined)
    assert manager.manifest("fixture").count("#EXTINF:") == 20


def test_live_playlist_keeps_tv_playhead_across_a_delayed_reload(tmp_path):
    manager, end = fixture_manager(tmp_path, range(-60, 0, 2), watched_session=True)
    first = end - timedelta(seconds=12)
    manager.now = lambda: first
    before = manager.manifest("fixture")
    # The TV's normal target is eight seconds behind the last sealed segment.
    playhead = first - timedelta(seconds=8)
    name = next(s.name for s in manager.segments if s.start <= playhead < s.end)
    assert name in before
    manager.now = lambda: end
    after = manager.manifest("fixture")
    assert name in after
    assert len([line for line in after.splitlines() if line.endswith(".ts")]) == 20
    assert name not in manager.manifest("fixture", since=end - timedelta(seconds=4))


def test_live_playlist_of_one_frame_pieces_still_spans_the_tv_live_distance(tmp_path):
    from types import SimpleNamespace

    from app.proxy.dvr import LIVE_PLAYLIST_SECONDS, LIVE_PLAYLIST_SEGMENTS, live_tail

    t0 = datetime(2026, 12, 6, tzinfo=UTC)
    # A feed with a keyframe on every scene change: long pieces, then runs of one-frame ones.
    lengths = [3.9] * 20 + [0.033] * 30
    segments, at = [], t0
    for length in lengths:
        segments.append(SimpleNamespace(start=at, end=at + timedelta(seconds=length)))
        at += timedelta(seconds=length)
    tail = live_tail(segments)
    assert sum((s.end - s.start).total_seconds() for s in tail) >= LIVE_PLAYLIST_SECONDS
    assert tail[-1] is segments[-1]
    # Even pieces: the count still holds, and a short buffer is returned whole.
    assert len(live_tail(segments[:20])) == LIVE_PLAYLIST_SEGMENTS
    assert live_tail(segments[:3]) == segments[:3]


def test_target_duration_is_the_buffers_longest_piece_not_the_listed_ones(tmp_path):
    manager, now = fixture_manager(tmp_path, [], watched_session=True)
    directory = manager.reserve("fixture", "fixture")
    # Thirty 4 s pieces, then 60 s of 0.1 s ones: the live list holds only the short ones.
    lengths = [4.0] * 30 + [0.1] * 600
    at = now - timedelta(seconds=sum(lengths))
    lines = ["#EXTM3U"]
    for i, length in enumerate(lengths):
        name = f"seg_{i:05d}.ts"
        (directory / name).write_bytes(b"fixture")
        lines += [f"#EXT-X-PROGRAM-DATE-TIME:{at.isoformat()}", f"#EXTINF:{length},", name]
        at += timedelta(seconds=length)
    (directory / "index.m3u8").write_text("\n".join(lines) + "\n")
    live = manager.manifest("fixture")
    assert "seg_00029.ts" not in live
    assert "#EXT-X-TARGETDURATION:4" in live
