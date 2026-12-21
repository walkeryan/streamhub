# TV device tests

What only a real TV can show, and on which TVs to try it. CI covers the rest: unit tests on every push,
and on-device tests on an Android TV emulator (Android 9 and 14) in the `android-device` job, which open
the app, read what it decodes and play an H.264 and an HEVC file to the end.

Run the on-device tests against a TV yourself with it connected over `adb`:

```
cd tv-app
./gradlew :app:connectedDebugAndroidTest
```

## The matrix

One of each kind is enough; tick what was tried and note the TV's model and Android version.

| Device | Why it matters |
| --- | --- |
| Chromecast with Google TV or Google TV Streamer | The most common Google TV; Dolby Vision profiles 5 and 8, Atmos passthrough |
| NVIDIA Shield TV (2019) | Plays Dolby Vision profile 7 and most audio formats; refresh-rate switching |
| A TV with Google TV built in (Sony, TCL, Hisense) | The TV's own panel: HDR and frame-rate switching without HDMI in between |
| A cheap stick (onn 4K, Fire TV Stick) | Weak decoders: the converted stream and the 1080p fallback |
| Any box into an AV receiver or soundbar | Passthrough of AC-3, E-AC-3 with Atmos, DTS and TrueHD |

## The checklist

Each line names the change it checks.

- **Network drop** (PR 140): pull the network for 20 seconds mid-film; the picture comes back on its own.
- **Device profile** (PR 143): a file the TV can't decode opens straight on the converted stream, with no
  failed first try.
- **Every audio track and subtitles on the converted stream** (PR 144): switch audio tracks and turn on a
  text subtitle while the converted stream plays; both follow.
- **4K tone mapping** (PR 145): a 4K HDR film on a screen without HDR is 4K and looks right, not washed out.
- **Frame rate matching** (PR 146): a 23.976 film switches the screen to 23.976 Hz (or 47.952); the
  screen blanks once, the sound comes back, and the screen goes back to its own rate when the player closes.
  Try "Match resolution" too: a 1080p film on a 4K screen switches to 1080p.
- **Dolby Vision and Atmos** (PR 147): a profile 5 film on a screen without Dolby Vision opens on the
  converted stream instead of purple and green; the request carries `dolby_vision_profiles` and `atmos`.
- **Long film**: play for longer than an access token lives (over an hour); it keeps playing.
