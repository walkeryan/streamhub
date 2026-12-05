"""Canvas HLS segments: AAC with timed JPEG frames in an ID3 private frame.

FFmpeg writes our fixed-layout transport stream atomically. The HLS route packages only
a segment the viewer is authorized to read. Native HLS and hls.js put its metadata on
the audio clock, including across pauses, seeks, and live playlist updates.

Format ``streamhub.canvas.v2`` (the payload after the owner and its NUL):

    uint16  frame count N
    N times:
        int32   when the frame is shown, in milliseconds after the segment's first audio sample
        uint32  JPEG length
        bytes   one JPEG picture

Every video frame is its own JPEG and carries its own time, so the browser shows the source's
frame rate (up to ``MAX_FPS``) on the audio clock. The v1 contact sheets ran at a fixed 12 fps,
and each sheet of up to 24 pictures was decoded only when the playhead reached it.
"""

from pathlib import Path

# Sources faster than this (50 or 60 fps) send every other frame: 25 or 30 fps, without judder.
MAX_FPS = 30
# Without a known source rate (the filter sees 0/0), assume a film.
DEFAULT_FPS = 24
MAX_SEGMENT_BYTES = 16 * 1024 * 1024
PICTURE_OWNER = b"streamhub.canvas.v2"
# JPEG quantizer. v1 used 6 at 12 fps; 9 keeps 24 to 30 fps at about 1.5x to 2x v1's rate.
JPEG_QUALITY = 9


def fps_filter() -> str:
    """The ffmpeg ``fps`` filter: the source's own rate, halved above ``MAX_FPS``, never above it."""
    rate = f"if(gt(source_fps,{MAX_FPS + 1}),source_fps/2,if(gt(source_fps,1),source_fps,{DEFAULT_FPS}))"
    return f"fps='min({MAX_FPS},{rate})'"


def _priv(owner: bytes, payload: bytes) -> bytes:
    content = owner + b"\0" + payload
    return b"PRIV" + _size(len(content)) + b"\0\0" + content


def _size(n: int) -> bytes:
    return bytes((n >> shift) & 127 for shift in (21, 14, 7, 0))


def _pts(pes: memoryview) -> int:
    p = pes[9:14]
    return (p[0] & 14) << 29 | p[1] << 22 | (p[2] & 254) << 14 | p[3] << 7 | p[4] >> 1


def packed_audio(path: Path) -> bytes:
    """Extract PID 256 (one JPEG per PES) and 257 (selected audio, or silence for a silent film)."""
    with path.open("rb") as source:
        segment = source.read(MAX_SEGMENT_BYTES + 1)
    if len(segment) > MAX_SEGMENT_BYTES or len(segment) % 188:
        raise ValueError("Invalid canvas segment size")
    audio = bytearray()
    frames: list[tuple[int, bytearray]] = []
    audio_pts: int | None = None
    view = memoryview(segment)
    for start in range(0, len(segment), 188):
        packet = view[start : start + 188]
        if packet[0] != 0x47:
            raise ValueError("Invalid transport packet")
        pid = ((packet[1] & 31) << 8) | packet[2]
        if pid not in (256, 257) or not packet[3] & 16:
            continue
        offset = 5 + packet[4] if packet[3] & 32 else 4
        if packet[1] & 64:
            pes = packet[offset:]
            if len(pes) < 14 or pes[:3] != b"\0\0\1" or not pes[7] & 128:
                raise ValueError("Missing canvas timestamp")
            if pid == 256:
                frames.append((_pts(pes), bytearray()))
            elif audio_pts is None:
                audio_pts = _pts(pes)
            offset += 9 + pes[8]
        if pid == 257:
            audio.extend(packet[offset:])
        elif frames:
            frames[-1][1].extend(packet[offset:])
    if not audio or audio_pts is None or not frames or len(frames) > 0xFFFF:
        raise ValueError("Incomplete canvas segment")
    if not all(jpeg.startswith(b"\xff\xd8") and jpeg.endswith(b"\xff\xd9") for _, jpeg in frames):
        raise ValueError("Incomplete canvas segment")
    payload = bytearray(len(frames).to_bytes(2, "big"))
    for pts, jpeg in frames:
        delta = ((pts - audio_pts + (1 << 32)) % (1 << 33)) - (1 << 32)
        payload += round(delta / 90).to_bytes(4, "big", signed=True) + len(jpeg).to_bytes(4, "big") + jpeg
    tag = _priv(b"com.apple.streaming.transportStreamTimestamp", audio_pts.to_bytes(8, "big"))
    tag += _priv(PICTURE_OWNER, bytes(payload))
    return b"ID3\x04\0\0" + _size(len(tag)) + tag + audio


def read_frames(packed: bytes) -> list[tuple[int, bytes]]:
    """The reference reader for ``packed_audio``: each frame's time in ms and its JPEG."""
    start = packed.index(PICTURE_OWNER + b"\0") + len(PICTURE_OWNER) + 1
    count = int.from_bytes(packed[start : start + 2], "big")
    pos, frames = start + 2, []
    for _ in range(count):
        at = int.from_bytes(packed[pos : pos + 4], "big", signed=True)
        length = int.from_bytes(packed[pos + 4 : pos + 8], "big")
        frames.append((at, packed[pos + 8 : pos + 8 + length]))
        pos += 8 + length
    return frames
