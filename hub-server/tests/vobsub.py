"""A one-line DVD subtitle (VobSub .idx/.sub) built by hand: ffmpeg cannot draw text into a picture subtitle."""

from pathlib import Path


def _spu(x1: int, y1: int, width: int, height: int, show_s: float) -> bytes:
    """One DVD subtitle picture: a solid box of colour 1 on a clear background, shown for ``show_s``."""
    line = ((width << 2) | 1).to_bytes(2, "big")  # one run of ``width`` pixels of colour 1 (16-bit code)
    top = line * ((height + 1) // 2)  # even lines, then odd ones: DVD pictures are interlaced
    bottom = line * (height // 2)
    first, second = 4, 4 + len(top)
    ctrl = 4 + len(top) + len(bottom)
    x2, y2 = x1 + width - 1, y1 + height - 1
    coords = bytes([x1 >> 4, (x1 & 15) << 4 | x2 >> 8, x2 & 255, y1 >> 4, (y1 & 15) << 4 | y2 >> 8, y2 & 255])
    commands = b"\x01" + b"\x03\x00\x10" + b"\x04\x00\xf0" + b"\x05" + coords
    commands += b"\x06" + first.to_bytes(2, "big") + second.to_bytes(2, "big") + b"\xff"
    stop_at = ctrl + 4 + len(commands)  # the second control sequence, which hides the picture
    show = b"\x00\x00" + stop_at.to_bytes(2, "big") + commands
    hide = round(show_s * 90000 / 1024).to_bytes(2, "big") + stop_at.to_bytes(2, "big") + b"\x02\xff"
    body = top + bottom + show + hide
    return (4 + len(body)).to_bytes(2, "big") + ctrl.to_bytes(2, "big") + body


def _pts(pts: int) -> bytes:
    return bytes(
        [
            0x21 | ((pts >> 29) & 0x0E),
            (pts >> 22) & 255,
            ((pts >> 14) & 0xFE) | 1,
            (pts >> 7) & 255,
            ((pts << 1) & 0xFE) | 1,
        ]
    )


def _pack(spu: bytes, at_s: float) -> bytes:
    """One 2048-byte MPEG program stream pack carrying ``spu`` at ``at_s``."""
    pack = b"\x00\x00\x01\xba" + bytes([0x44, 0, 4, 0, 4, 1, 1, 0x89, 0xC3, 0xF8])
    payload = b"\x81\x80\x05" + _pts(round(at_s * 90000)) + b"\x20" + spu
    pack += b"\x00\x00\x01\xbd" + len(payload).to_bytes(2, "big") + payload
    pad = 2048 - len(pack) - 6
    assert pad >= 0
    return pack + b"\x00\x00\x01\xbe" + pad.to_bytes(2, "big") + b"\xff" * pad


def write_vobsub(stem: Path, *, at_s: float, show_s: float, box: tuple[int, int, int, int]) -> Path:
    """``stem``.idx and ``stem``.sub: one white box at ``box`` (x, y, width, height) on a 720x480 canvas."""
    x, y, w, h = box
    stem.with_suffix(".sub").write_bytes(_pack(_spu(x, y, w, h, show_s), at_s))
    palette = ", ".join(["000000", "ffffff"] + ["808080"] * 14)
    seconds = int(at_s)
    stem.with_suffix(".idx").write_text(
        "# VobSub index file, v7 (do not modify this line!)\n"
        f"size: 720x480\npalette: {palette}\n\nid: en, index: 0\n"
        f"timestamp: 00:00:{seconds:02d}:{round((at_s - seconds) * 1000):03d}, filepos: 000000000\n"
    )
    return stem.with_suffix(".idx")
