# StreamHub for Android TV

A thin native shell around the StreamHub web app (`web-app/`), with native playback. Kotlin 2.3 ·
`android.webkit.WebView` · Compose for TV (`tv-material 1.1.0`) for the few native screens · Media3 1.11 ·
Hilt · Ktor (CIO) · DataStore. minSdk 24, target/compileSdk 36, leanback-only (no touchscreen required).

## What is web, what is native

The TV shows the paired server's web app full screen, exactly as a 1920×1080 desktop browser shows it.
Every screen a person browses (Home, Movies, Shows, Live TV and the guide, Search, Sports, My List,
Recordings, Requests, Sources, Settings, profiles, "Who's watching?", watch-room join pages) is the web
app, so every change to it reaches the TV the moment the server serves it. Native are only:

| Native | Why |
|---|---|
| Pairing: legal notice, server address, device code | How a TV signs in (`POST /auth/device`, `/auth/device/poll`), before there is a session for the web app |
| Playback (`PlayerActivity`, `feature/player`) | Smooth 4K, surround passthrough to a receiver or soundbar, formats a browser cannot play, live zapping, watch rooms |
| "Cannot reach your server" | Shown when the page fails to load and the TV's own sign-in cannot reach the server either: *Retry*, *Change server*, *TV settings*. With native browsing on and the server answering, native browsing carries on instead (see "The TV's own sign-in") |
| TV settings | Server address, *Sign out of this TV*, app version, update check (`GET /app/tv`, verified download, system installer) |

### The shell (`app/…/MainActivity`, `app/…/shell/`)

- **Layout.** The WebView uses `useWideViewPort`; in shell mode the web app sets its viewport to
  `width=1920` at the scale that fits the screen (`web-app/src/shellProtocol.ts`, `shellViewport`).
  Google TV WebViews report about 960×540 CSS pixels, so without this the web app would fall into its
  tablet layout; with it `window.innerWidth` is 1920 and the root font is the web app's TV size (24 px).
- **Keys.** D-pad arrives as arrow keys, Select as Enter; digits and media keys pass through to the
  page. The hardware **Back** key calls `window.streamhubShell.back()`, the same handling as Escape and
  Backspace in a browser (close the open dialog, else go back). It answers `false` only on the home
  screen with nothing to close, and then the app is left like any TV app.
- **Lifecycle.** The activity handles configuration changes itself and keeps its WebView, so a change
  of display mode, a trip to the player or to the home screen never reloads the page. Backgrounded,
  the page's timers pause; behind the player it keeps running (it answers token requests). The WebView
  holds no wake lock; the video surface keeps the screen awake only while the picture plays.
- **Locked down.** No address bar, zoom, long-press menus, selection callouts, pop-up windows, file or
  content access, or permission grants. Only the paired server's origin (`scheme://host:port`) may load;
  any other address, scheme or external link loads nowhere (`mayLoad`). Debug builds enable WebView
  remote debugging (`chrome://inspect`); release builds do not.

### The session: one owner

The web app owns the session: it refreshes, and refresh tokens rotate on every `/auth/refresh` (a
replayed old one ends the session). The TV never keeps a second refreshing copy:

1. Pairing gives the TV a token pair. Before the web app is loaded, the shell opens a blank document of
   the server's origin (`loadDataWithBaseURL`), writes the pair into that origin's `localStorage` under
   `sh.session.v1` in the exact shape `web-app/src/store/session.ts` reads (`{access, refresh, profile}`),
   checks it is there, and only then loads the web app.
2. The TV then drops its refresh token (`SessionStore.handOverToWeb`). It keeps the server address, the
   person, the last access token it was handed and the session's identity (generation), so progress
   reports and stream leases stay bound to the right person.
3. An install of an earlier version (it has a native pair) is migrated the same way on its first start.
4. When the web app signs out (or finds no session), it calls `signedOut()` and the TV returns to its
   pairing screen, showing the reason when there is one. *Sign out of this TV* does the same from the
   native side.

### The TV's own sign-in

Native screens get their access tokens by asking the web app. When the page cannot answer (it failed to
load, it sits hidden behind the player), they carry on with a native token instead
(`core/data/.../auth/NativeSession.kt`):

- After the web app's first answer for a server session, the TV mints one with `POST /auth/native-token`
  (bearer: that answer's access token) and keeps it in `SessionStore` beside the session.
- It is bound to the same server session: a sign-out, a revoke, a profile switch or a hand-over in
  "Who's watching?" ends it with that session, and a switch in the web app drops it on the TV (the next
  answer mints one for the new session).
- It rotates like a refresh token, on a counter of its own (`POST /auth/native-refresh`), so the web
  app's refresh token never notices it. A replayed copy ends only the native token, never the session.
- `WebSessionTokens` asks the page first. Only silence (no page, a failed page, no answer in 15 s) falls
  back to it; a page that answers "no session" is signed out, and the TV follows it to pairing.
- When the page fails to load with native browsing on, the shell renews the native token first: if the
  server answers, native browsing stays in front of the failed page; opening a screen only the web app
  has loads the page again, and a second failure shows "Cannot reach your server".

### The bridge

`window.StreamHubTV` is added before the first page loads, so the web app finds it at document start.
Version 1:

| Page → TV (`window.StreamHubTV`) | |
|---|---|
| `play(json): boolean` | Start native playback. `{"v":1,"kind":"title","id",…}` with optional `source_id`, `variant_id`, `allow_unverified_audio` (only with a variant), `catchup_programme_id` or `rewind_at`, `start_position_ms`, `audio_track`; or `{"v":1,"kind":"room","room_code","member_token","allow_unverified_audio"}`. Every field is type- and shape-checked (`parseShellPlay`); unknown fields are ignored; false when refused |
| `signedOut(reason)` | The web app has no session any more |
| `capabilities(): string` | `{"bridge":1,"shell":"1.2.0","version_code":7,"native_playback":true,"hdr":[…],"video_codecs":[…],"audio_passthrough":[…]}` |
| `deliverToken(id, json)` | The answer to a token request: `{"access","profile"}`, or `null` |
| `prepare(json): boolean` | Instant start: a title that may be played next (a focused tile, the title page). `{"v":1,"kind":"title","id","source_id"?}`, read like `play()` (`parseShellPrepare`); only `tmdb:` and `lib:` titles without a chosen copy are taken, false for anything else. Never a play (below). Capabilities say `"prepare":true`; the web app calls it through `prepareNativePlayback(id, sourceId?)` (`web-app/src/shell.ts`) after 350 ms of focus |

| TV → page (`window.streamhubShell`) | |
|---|---|
| `back(): boolean` | One press of Back (above) |
| `token(id, rejected)` | Asks for a current access token. The web app refreshes first when its token has expired or is the one the server just refused (`rejected`), and answers through `deliverToken` with the same id |
| `playbackEnded()` | The player closed: the page reads progress on tiles again; screen and focus are where they were |

`prepare()` gets the TV ready without starting anything the hub counts. `POST /playback/resolve` admits
the stream against the person's stream limit (and makes this TV's previous stream give way), counts the
play, asks the source for its stream and issues a stream token, so it is never made before Play.
What is prepared is only what Play asks first: `GET /playback/options` (read-only; it may probe a file
once, never taking a viewer's connection), kept for 60 s per person and session and dropped on a switch
of person (`PlaybackPrewarm`). The TV also builds an idle player engine and reads its decoder lists off
the main thread (`PlayerFactory.warm`); once Play has resolved, the title starts loading on that engine
at its resume position while the player screen is still opening (`PlayerFactory.preload`). A cast
`load` from the phone takes the same path.

Nothing that arrives from the page is used as an address: `play()` carries only the inputs to a
resolve, and the TV resolves them itself through the API with `client=android_tv` and the web app's
access token. Token request ids are random, single-use and expire after 15 s (`WebTokenBroker`).

### Native playback

Play in the web app (a tile, a title's Play, a channel, catch-up, a recording `rec:<id>`) never starts
the web player in the shell. The web app hands the request over; the TV first takes the web app's
current token and person (`WebSessionTokens`), then resolves through `PlaybackCoordinator` exactly as
before (its own audio check and dialog when the web app had not chosen a variant, hand-off to another
TV app for sources that live there) and opens `PlayerActivity`. A watch room is joined by the web app
with `client=android_tv`; the TV takes the seat up with its member token (`RoomRepository.joinHeld`)
and the player runs in room mode as before. Back from the player returns to the WebView.

The player's API calls (resolve, progress, room descriptor, buffer leases) carry the access token the
web app handed over. On a 401 the HTTP client asks the web app for a current one and repeats the call
once (`createStreamHubHttpClient(webTokens = …)`); progress reports, which carry their token outside
the bearer plugin, do the same. The TV never calls `/auth/refresh` itself.

### Google TV: Watch Next, media session, deep links (`app/…/googletv/`)

- **Deep links.** `streamhub://title/<hub id>` opens the title (native browsing's page, else the web app's
  `/title/:id`); `streamhub://play/<hub id>` plays it through the same path as Play in the web app, from where
  the person left off. The id is one percent-encoded path segment, checked like a bridge id. Any other
  `streamhub://` link opens Home. A link that arrives before sign-in, or while "Who's watching?" is up, waits and
  then opens (`MainActivity.pendingLink`). The filter is not `BROWSABLE`, so a web page cannot start playback.
  Try one: `adb shell am start -a android.intent.action.VIEW -d 'streamhub://play/<hub id>'`.
- **Watch Next.** The person's Continue Watching (Home's `continue_watching` row) is published to the
  launcher's Watch Next row (`WatchNextPublisher`, `androidx.tvprovider`): at most 10 entries, a title left
  partway as *Continue* with its position and length, the next episode of a series as *Next*; each opens its
  `streamhub://play/` link in this build of the app. It is read again when the web app starts for a person and
  2.5 s after the player closes; entries that left Continue Watching are removed, and one the person took off
  the row is not put back while it stays there. A sign-out, or a switch to another person or server, clears
  the row first. TVs on Android 8.0+ only.
- **Media session.** The native player has a Media3 `MediaSession` while it is open (`SystemSession.kt`):
  the system's "now playing", Google Assistant and media keys the player's screen does not take see the
  title, artwork and position; play, pause, seek (±30 s) and stop go through `PlayerViewModel` like the
  remote's keys, so watch rooms and live buffers behave the same. Released when the player closes.

### Launch timing

Every Play (bridge, cast `load`, Up next) logs one line from the press to the first frame, step by step
(`LaunchTimeline`): `adb logcat -s StreamHubLaunch`. Debug builds also have a bench that presses Play
repeatedly against a stand-in hub without the web app:

```bash
adb shell am start -n com.streamhub.tv.debug/com.streamhub.tv.bench.LaunchBenchActivity \
  --es server http://10.0.2.2:8799 --es id lib:bench:1 --ei runs 6 [--el prepare_ms 800] [--ez warm false]
```

## Build

Requirements: JDK 17+ (21 tested) and an Android SDK with `platforms;android-36` + `build-tools;36.x`.

```bash
cd tv-app
cp local.properties.example local.properties   # set sdk.dir to your SDK path
./gradlew :app:assembleDebug                    # → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease                  # minified; unsigned unless STREAMHUB_SIGNING_PROPERTIES names a signing file
./gradlew testDebugUnitTest                     # JVM unit tests of every module (what CI runs)
```

### Reading a crash report of a release build

The app sends its own crash reports to the server (`POST /app/tv/crash`; they are on the Dashboard's
error list, logger `streamhub.tv_app`). The release build is shrunk and optimized by R8 but not
renamed (`-dontobfuscate` in `app/proguard-rules.pro`), so a report's exception, classes and methods
are the real names and can be read as they are. Two things R8 still changes:

- A method R8 moved into its caller is not a line of its own in the stack.
- The file name and line number of a stack line are R8's own: `(r8-map-id-51aacec5:29)`.

To turn those into source lines, keep `app/build/outputs/mapping/release/mapping.txt` of every build
that is published (name it by `versionCode`; it is about 100 MB). The eight hex digits after
`r8-map-id-` are the start of that file's `pg_map_id`, so a report says which file belongs to it.
Then: `retrace mapping.txt stack.txt` (`retrace` is in the SDK's `cmdline-tools/latest/bin`).

Headless SDK install (Linux):

```bash
mkdir -p ~/android-sdk/cmdline-tools && cd ~/android-sdk/cmdline-tools
curl -O https://dl.google.com/android/repository/commandlinetools-linux-<rev>_latest.zip
unzip commandlinetools-linux-*_latest.zip && mv cmdline-tools latest
yes | latest/bin/sdkmanager --licenses
latest/bin/sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.1.0"
```

> If `repo.maven.apache.org` rate-limits you (HTTP 429), run Gradle with an init script that
> rewrites Maven Central to `https://maven-central.storage-download.googleapis.com/maven2/`.

### Why these versions (AGP 8.x ceiling)

The project is pinned to **AGP 8.13.2**. As of Oct 2026 several latest AndroidX/Coil/Hilt releases
require AGP 9.1 + compileSdk 37, so the catalog uses the newest versions that still work with AGP 8:

| Library | Pinned | Newest | Reason |
|---|---|---|---|
| Compose BOM | 2026.06.01 | 2026.09.00 | 2026.08+ → Compose 1.12 requires AGP 9.1 |
| Navigation | 2.9.8 | 2.10.x | 2.10 requires AGP 9.1 |
| Lifecycle | 2.10.0 | 2.11.0 | 2.11 requires AGP 9.1 |
| Hilt | 2.58 | 2.60.1 | 2.59+ plugin refuses AGP < 9 |
| Coil | 3.5.0 | 3.6.3 | 3.6 pulls Compose 1.12 |
| Media3 | 1.11.1 | — | as requested |

`kotlin-metadata-jvm 2.4.21` is added to the KSP classpath because Dagger 2.58's bundled copy
can't read the Kotlin 2.4 metadata in kotlinx-coroutines/serialization 1.11. Moving to AGP 9
means bumping these together.

## Sideload onto a TV

1. On the TV: **Settings → Device Preferences → About → Build** (press OK 7×) to enable developer
   options, then **Developer options → USB/Network debugging → On**.
2. Find the TV's IP (Settings → Network) and connect:

   ```bash
   adb connect 192.0.2.50:5555          # accept the prompt on the TV
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell am start -n com.streamhub.tv.debug/com.streamhub.tv.MainActivity
   ```

   Debug builds install as `com.streamhub.tv.debug` alongside a release build (`com.streamhub.tv`).
3. The app appears in the TV launcher's Apps row with the StreamHub banner.

## Point the app at your server

On first launch: the legal notice (docs/LEGAL.md), then the server address (e.g. `192.0.2.10:8787`;
`http://` and `:8787` are added if left out; the app checks `GET /api/v1/health`), then a 6-character
code and a QR code (`<server>/pair?code=XXXXXX`) to approve from the web app on a phone while signed in.
The web app then opens full screen. To change server: *Change server* on the "Cannot reach your server"
screen or in TV settings. Cleartext HTTP is allowed (`network_security_config.xml`) because the server
and most IPTV upstreams are on the LAN over plain HTTP.

## The native player

Everything below is unchanged from the native app and is what `PlayerActivity` shows: audio tracks
and passthrough, subtitles, aspect ratio, sleep timer, live zapping and number entry, catch-up and
buffered history, stream refusals, watch rooms (the room's clock, shared streams and their epochs, seat
recovery, "Leave the room?").

### Remote control in the player

The mapping is `PlayerKeyMap` (a pure function, unit-tested). Everything is reachable with the
D-pad, OK and Back; media and Menu keys are shortcuts for remotes that have them.

| Key | Live | Film / catch-up / buffered history |
|---|---|---|
| Up / Down | zap (banner updates at once; the stream switches 350 ms after the last press) | show the control row |
| CH+ / CH− | zap | — |
| 0–9 | channel number; commits after 2 s or on OK | — |
| OK (short press) | mini channel list | show the control row; on the scrubber: play/pause |
| OK (hold ½ s) | audio track · subtitles · aspect ratio · sleep timer | same |
| Left / Right | archive / menu | seek ∓10 s; on the scrubber, holding speeds up |
| Back | closes what is open; otherwise exit. With a previous channel: twice within 750 ms → last channel | closes what is open; otherwise exit |
| Play/Pause, RW / FF | play/pause, ∓30 s | same |
| Menu / Settings key | same as holding OK | same |

The control row (scrubber, Play/Pause, −10 s, +10 s, Start over, Audio & subtitles) hides after 5 s
without a key press while playing and stays up while paused. A stopped stream shows a dialog with
*Try again* (which asks the server for a fresh stream) and *Back*.

Number keys work the same way on the Live TV channel list and in the guide: the typed channel is
tuned after 2 s or on OK.

In a watch room the same keys act on the room (see "Watch together"): play, pause and seek go to
everyone, a live room does not zap (Select plays/pauses instead), and Back asks before leaving.

Elsewhere, holding OK is the second action of what is focused: an episode tile's actions (Play,
Watch together), a catch-up programme in the guide, a channel's favorite on Live TV, removing an
entry from My List.

## Software audio decoding (AC-3 / E-AC-3 / DTS)

Many cheap TV sticks have no AC-3/E-AC-3/DTS decoder, so some films and IPTV streams play with no
sound. The default build does not bundle a software decoder; the player menu lists such tracks as
"(not supported on this TV)" so it is clear why they cannot be chosen.

To bundle one, build with a Gradle property:

```bash
./gradlew :app:assembleDebug -Pstreamhub.ffmpegDecoder=true
```

This adds a prebuilt FFmpeg decoder for Media3 (`io.github.anilbeesetti:nextlib-media3ext`, pinned in
`gradle/libs.versions.toml` to the build made for the pinned Media3 version). No code changes:
`SoftwareAudioRenderersFactory` finds its audio renderer by reflection and puts it after the
platform decoders, so it only plays tracks the TV itself cannot (typically DTS). Things to know
before turning it on:

- **Licence.** That artifact is GPL-3.0, so an APK built with the property is a GPL-3.0 combined work.
  The property is off by default so the normal build keeps its own licence; do not distribute a
  build made with it unless you can meet the GPL's terms.
- **Audio only.** A track the TV decodes or passes through to a receiver still goes that way; a
  track only FFmpeg can play reaches a receiver or soundbar as PCM. Video always stays on the
  hardware decoders.
- **Size.** The artifact carries native libraries for four ABIs and adds roughly 10 MB per ABI.
- **Keeping versions in step.** When `media3` is bumped, bump `media3FfmpegDecoder` to the build for
  the same Media3 version, or leave the property off until one exists.

Alternative without the GPL artifact: build Media3's own `decoder_ffmpeg` module with the codecs
you need (see `libraries/decoder_ffmpeg/README.md` in the Media3 source for the pinned tag) and add
the resulting AAR to `core/player` as a file dependency. The stock renderer in it is also picked
up by reflection (`EXTENSION_RENDERER_MODE_ON`); check FFmpeg's licence for your configure flags.

## Module map

```
:app                    MainActivity (WebView shell), googletv/ (deep links, Watch Next), shell/ (bridge protocol, ShellBridge, WebView controller,
                        native screens: Cannot reach your server, TV settings), PlayerActivity, manifest
:core:ui                Tokens.kt (generated) · StreamHubTheme/ThemeRepository · buttons, dialogs, DisclaimerGate
:core:data              DTOs + StreamHubApi · SessionStore (DataStore) · WebSessionTokens/WebTokenBroker (tokens
                        from the web app) · Ktor client · PlaybackCoordinator · room/ (RoomClient, RoomSync) ·
                        RoomRepository · UpdateRepository/UpdateInstaller · ApiErrors · StreamRefusals
:core:player            StreamHubPlayer (Media3) · MediaItemMapper · VideoSurface · StreamRefusalErrors
:feature:onboarding     legal notice → server address → device-code pairing
:feature:player         full-screen player overlays; watch-room mode; stream refusals
:feature:browse         native browsing (Home tabs, title, person, library, Search, Live TV; icon rail + menu)
```

### Native browsing

With "Native browsing" on (TV settings → Browsing), `MainActivity` shows `feature/browse`'s `BrowseHost`
over the WebView instead of the web app's pages: Home (Home, For You, Popular tabs with the hero and
rows), title pages with More Actions, seasons and cast, person pages, the Movies / TV Shows libraries,
Search and Live TV. Everything else (My List, Sports, Recordings, Requests, Settings, profiles, watch
together, and a programme's recording options beyond Record) opens the already-loaded web app at its
route over native browsing; Back to where it started returns to the native screen. Play goes through
the same `ShellViewModel.play` path as the web bridge.

Since 1.8 native browsing is on for every TV. Only a choice made in TV settings from 1.8 on is kept
(`native_browse_chosen`); the value 1.7 stored by itself on the first start (off for installs that
already had a server) is not, so those TVs browse natively after the update (`nativeBrowseOn`).

**Search** (`SearchScreen`, `SearchViewModel`): the letter and digit keyboard with Space, Delete and
Clear, the mic (Android's speech recognizer, the same `VoiceSearch` the web app's field uses: its
events go to native Search while it is in front), recent searches kept per profile on the TV (Remove,
Clear), Popular Searches until something is typed. Each query is asked 250 ms after the last key, a
newer one cancels an older one, first without and then with the metadata provider (titles, people);
results are rows of On TV, Channels, Movies, TV Shows and People. A title or person opens its native
page, a channel plays. The remote's search key and the system search request open native Search and
start listening.

**Live TV** (`LiveScreen`, `LiveViewModel`): Guide, What's On and Channels. The guide is a time grid
(channels down, half hours across, 12 hours from the current half hour) beside the channel groups
(All, Favorites, the provider's top-level groups), with the now-line and a hero for the selected
programme. The grid is one focus stop that moves its own selection, so a run of presses never waits
on composition; rows are a `LazyColumn` paged 50 channels at a time and share one horizontal offset,
and only the programmes near the view are composed. OK on what is on now plays the channel; on a
programme still to come it opens its details with Record (when the server records and the person may
schedule). What's On is rows of wide cards of what is on now; Channels is a list.

**Live preview** (`LivePreviewController`, `HubLivePreviewBackend`): once focus has rested 600 ms on
what a channel has on now, a muted preview plays where the hero's art is, in a small player of its
own (`PlayerFactory`, no audio focus, no progress reports, no reconnects). One at a time; it stops
the moment focus moves, the screen is left or covered by the menu, or the app goes to the background,
and its player is released with the screen. It resolves with `preview_only` (no progress session, no
history), and the next preview names the channel just left in `replaces`, so the hub gives that
source connection back at once. Nothing is asked for without the Live TV permission and IPTV allowance
(`limits.iptv`) or while the player or mini player is up. A refusal is quiet: 401/403 turns previews off
for the screen, 409/429/503 (stream or IPTV limit, source busy) pauses them for a minute, a channel
that cannot be previewed is not tried again. OK on the previewed channel hands it to the player.

Phone control keeps working: while native browsing shows, `shell/NativeCastReceiver.kt` runs the
receiver loop (`/cast/receiver/sync`, `/cast/receiver/decision`) itself, the web app's
`ReceiverPanel` stands down (bridge `castReceiverNative()`), and the pending-phone prompt and phone
control settings are native dialogs (`shell/ReceiverDialogs.kt`). Commands go through
`CastCommandRunner`, the same code the bridge's `castCommand` uses.
Phone control is on for every person unless they turn it off on that TV (`phoneControlOn` in
`shell/NativeBrowse.kt`; the web receiver does the same when native browsing is off). A phone is
still asked about on the TV the first time it connects.

Screenshots for review: `./gradlew :feature:browse:testDebugUnitTest --tests '*BrowseScreenshotTest*'
-Pstreamhub.screenshots=<dir>`.

The native browsing screens (`feature/home`, `details`, `livetv`, `guide`, `search`, `favorites`,
`recordings`, `requests`, `settings`, `sources`) were deleted with version 1.2.0: the web app is those
screens now. Left in the code but not reachable: the native "Who's watching?" picker in
`feature/onboarding`, and the rail and tile components in `core/ui`.

### Split screen: two at once

The player's control row has **Split screen**, on a channel, a film or an episode (not in a watch room,
not in catch-up). The player closes and the app's own browse and search come back with a banner: what
is played there next, a channel, a film or an episode, opens beside the one that was on
(`MultiviewPick` in `MultiviewHandoff`, taken up by `MainActivity.play`; then `MultiviewActivity`,
`MultiviewScreen` and `MultiviewViewModel` in `feature/player`). Back from the first screen calls the
choice off and goes back to what was on. One of the two is heard.

Two live channels are admitted by the hub together or not at all (`contracts/multiview.md`). A pair
with a film or an episode in it is two ordinary plays (`POST /playback/resolve` each); the film reports
its progress as in the player and goes on from where it was whenever the pair restarts. A title that
plays in another app cannot be half of a pair, nor can a programme from earlier (catch-up).

| Remote | Does |
| --- | --- |
| Left / Right | The sound goes to the picture on that side, at once. In picture in picture (and top and bottom) either key gives it to the other one. |
| Up / Down | The layout: side by side, 70 / 30 (the one with sound larger), top and bottom, corner to corner, picture in picture, then "My layout" once there is one. |
| OK | Options, in the player's side panel: watch only this, change either picture (browse comes back for it), layout, move and resize, swap places, close both. A film or an episode that has the sound adds pause, back 10 s and forward 30 s. |
| Play/Pause | Pauses or plays a film or an episode that has the sound. |
| Back | Closes what is open, then both. |

**Move and resize** (in the options): the arrows move the picture with the white frame, OK goes on to
its size (Up or Right larger, Down or Left smaller), OK again to the other picture, OK again when done.
The result is kept as "My layout", and the layout last used is the one the screen opens with.

Each picture's name is drawn beside it (under it where there is room, else above or to the side), never
over the picture; only the one that fills the screen in picture in picture has its name inside.

Both players decode their own sound (nothing is passed through to a receiver while two play), so the
one not heard is simply at volume zero and the switch is instant. Giving a pane something else stops
both and starts the new pair. A live pane in trouble is helped the cheapest way first: it joins its own stream again at the live edge (a
failure, or a picture that stands still for 8 s), which leaves the other pane alone; if that does not
bring it back it moves to another feed of the same game when the hub knows one, and says so; with no
other feed the pair is started again, three times before the viewer is told. A pane loads only 12 s
ahead (`LoadingPolicy.PANE_BUFFER_MS`) and the hub lists half a minute for a pair's channel, so it does
not fall out of its own playlist.

## Design tokens

`core/ui/.../theme/Tokens.kt` is generated from `../design/tokens.json` and checked in:

```bash
./gradlew :core:ui:generateTokens   # regenerate after editing tokens.json
./gradlew :core:ui:checkTokens      # fails if Tokens.kt is stale (wired into `check`)
```

The native screens (pairing, the player's overlays, TV settings) use the theme last selected through
`ThemeRepository` (DataStore); the web app has its own themes, chosen in its settings.

## What is stubbed / known gaps

- Unit-tested on the JVM (the web side with Playwright against a fake bridge), plus a few on-device
  tests that CI runs on an Android TV emulator (`app/src/androidTest`: the app opens, reads its decoders,
  plays an H.264 and an HEVC file to the end). [docs/TV-DEVICE-TESTS.md](../docs/TV-DEVICE-TESTS.md) is
  the checklist for a real TV. What most needs a device: the computed layout width
  (1920) on the TV's own WebView, D-pad and Select reaching the page, Back on the home screen leaving
  the app, the session seed on first start (new pairing and the upgrade from 1.1.x), and a film played
  for longer than an access token lives (the token request round trip while the player is in front).
- A frame from another origin inside the web app would see `window.StreamHubTV` too (the platform adds
  it to every frame). The web app embeds none; `play()` and `signedOut()` only act while the top page is
  the paired server's, and token answers are only taken for ids the TV issued.
- The audio check the TV makes itself (no variant chosen in the web app) uses the native dialog.
