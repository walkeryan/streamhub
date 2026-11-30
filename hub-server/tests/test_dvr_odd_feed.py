"""A feed with an untidy clock is still a channel people are watching: the buffer never ends it."""

from datetime import UTC, datetime, timedelta

from app.proxy.dvr import MAX_VOLUME, PARENT_RESERVE, DvrManager, VolumeProof

NOW = datetime(2026, 11, 1, 18, 0, tzinfo=UTC)


def manager_with(tmp_path, entries, missing=()):
    """entries: (seconds before NOW that the segment starts, its EXTINF text), or None for a line without a clock."""
    manager = DvrManager(
        tmp_path,
        enabled=True,
        now=lambda: NOW,
        verify=lambda _: VolumeProof(MAX_VOLUME, MAX_VOLUME, PARENT_RESERVE * 2),
    )
    directory = manager.reserve("fixture", "fixture")
    lines = ["#EXTM3U"]
    for i, (before, length) in enumerate(entries):
        name = f"seg_{i:05d}.ts"
        if i not in missing:
            (directory / name).write_bytes(b"fixture")
        if before is not None:
            lines.append(
                f"#EXT-X-PROGRAM-DATE-TIME:{(NOW - timedelta(seconds=before)).isoformat(timespec='milliseconds')}"
            )
        lines += [f"#EXTINF:{length},", name]
    (directory / "index.m3u8").write_text("\n".join(lines) + "\n")
    return manager


def names(manager):
    return [segment.name for segment in manager.segments]


def test_a_segment_with_no_length_is_left_out_and_the_channel_plays_on(tmp_path):
    manager = manager_with(tmp_path, [(20, "4.000000"), (16, "0.000000"), (16, "4.000000"), (12, "4.000000")])
    window = manager.window("fixture")
    assert names(manager) == ["seg_00000.ts", "seg_00002.ts", "seg_00003.ts"]
    assert window["end"] == NOW - timedelta(seconds=8)
    assert "seg_00001.ts" not in manager.manifest("fixture")


def test_a_segment_longer_than_a_minute_is_left_out_as_a_gap(tmp_path):
    manager = manager_with(tmp_path, [(200, "4.000000"), (196, "120.000000"), (76, "4.000000")])
    manager.window("fixture")
    assert names(manager) == ["seg_00000.ts", "seg_00002.ts"]
    assert "#EXT-X-DISCONTINUITY" in manager.manifest("fixture")


def test_the_printed_clock_rounding_a_start_down_is_not_a_reset(tmp_path):
    # 3.9039 s segments: the next start, printed to the millisecond, falls 0.9 ms before this one ends.
    manager = manager_with(tmp_path, [(20, "3.903900"), (16.097, "3.903900"), (12.194, "3.903900")])
    manager.window("fixture")
    assert names(manager) == ["seg_00000.ts", "seg_00001.ts", "seg_00002.ts"]
    assert all(a.end <= b.start for a, b in zip(manager.segments, manager.segments[1:], strict=False))
    assert "#EXT-X-DISCONTINUITY" not in manager.manifest("fixture")


def test_a_clock_that_goes_back_starts_the_history_over_without_ending_the_session(tmp_path):
    manager = manager_with(tmp_path, [(40, "4.000000"), (36, "4.000000"), (60, "4.000000"), (56, "4.000000")])
    manager.window("fixture")
    assert names(manager) == ["seg_00002.ts", "seg_00003.ts"]
    assert manager.key == "fixture"


def test_a_segment_rolled_away_between_listing_and_reading_is_only_a_gap(tmp_path):
    manager = manager_with(tmp_path, [(20, "4.000000"), (16, "4.000000"), (12, "4.000000")], missing={1})
    manager.window("fixture")
    assert names(manager) == ["seg_00000.ts", "seg_00002.ts"]
