import { useCallback, useEffect, useLayoutEffect, useMemo, useReducer, useRef, useState, type CSSProperties, type MouseEvent } from 'react'
import { useLocation, useNavigate, useParams, useSearchParams } from 'react-router'
import { reportPlayerActivity } from '../session/useIdleSignOut'
import { createRoom, useChannels } from '../api/hooks'
import type { Room } from '../api/types'
import { Button, Chip, ProgressBar } from '../components/ui'
import { Icon } from '../components/Icon'
import { ChannelRow } from '../components/ChannelRow'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { hasPlaybackEntry, useBackHandler, useOverlayFocus } from '../nav/back'
import { getCurrentFocusKey, setFocus } from '../nav/spatial'
import { ChannelAudioPrompt, useChannelAudio } from '../player/channelAudio'
import { grantAudioConsent, hasAudioConsent } from '../player/audioConsent'
import { SaveSceneButton } from '../components/ViewingScenes'
import { useDownloadNextEpisode } from '../components/OfflineEpisodes'
import { usePlayback } from '../player/usePlayback'
import { useFeedFailover } from '../player/useFeedFailover'
import { switchNotice } from '../player/feedFailover'
import { NO_POSTER } from '../player/poster'
import { SafeImg } from '../components/SafeImg'
import { trackLabel } from '../player/audioTracks'
import { seekableRanges } from '../player/restartSeek'
import { Scrubber } from '../player/Scrubber'
import { InfoPanel } from '../player/InfoPanel'
import { ShortcutHelp, helpTitle } from '../player/ShortcutHelp'
import { PadHintRow, useControllerRecent } from '../components/PadHints'
import { endTarget, fractionTarget, seekHint } from '../player/seekSteps'
import { padHints, shortcutFor, type MenuSection, type ShortcutAction } from '../player/shortcuts'
import { SPEEDS, loadPrefs, nextSpeed, nextVolume, savePrefs, speedLabel, type PlayerPrefs } from '../player/playerPrefs'
import { useSeekControl } from '../player/useSeekControl'
import { chosenQuality, loadQuality, qualityOptions, saveQuality, savingData, type QualityHeight } from '../player/quality'
import { busyHeading, busyLines } from '../player/sourceBusy'
import { useRemotePlayerHandle } from '../player/remotePlayer'
import { RecordingIssueDialog } from '../recordings/RecordingIssueDialog'
import { saveLiveBookmark } from '../player/liveBookmark'
import { LocalBufferControls, type LiveSeek } from '../player/LocalBufferControls'
import { RewindControls } from '../player/RewindControls'
import type { RoomSession } from '../room/session'
import { ShareSheet } from '../room/ShareSheet'
import { useRoomPlayer } from '../room/useRoomPlayer'
import { useSession } from '../store/session'
import { useCan } from '../api/me'
import { useUi } from '../store/ui'
import { fmtDuration, fmtTime, progressOf, useNow } from '../lib/util'
import { pictureChips } from '../player/mediaInfo'
import { usePlayerCompact, useTouchOnly } from '../player/playerLayout'
import { HoldSkip, SeekIndicator } from '../player/PlayerControls'
import { OverflowMenu, type OverflowItem } from '../ds'
import { canPlayOn, openPlayOn, usePlayOnUi } from '../cast/usePlayOn'
import { CHROMECAST_ID, chromecastLoad } from '../cast/chromecast'
import { disarmPlayOn, playOnArmed, startPlayOn } from '../cast/controller'
import { CanvasPicture } from '../player/CanvasPicture'
import { PlayerSettingPicker, type PlayerSetting } from '../player/PlayerSettingPicker'
import { inTouchShell, inTvShell, reportWebPlayer } from '../shell'
import { useProfilePreference } from '../api/profilePreferences'
import { EXPAND_STATE, useDock } from '../player/dock'
import { GlassButton, MiniBar } from '../player/MiniBar'
import { SkipButton, StillWatching, UpNextCard } from '../player/PlayerExtras'
import {
  UP_NEXT_IDLE, asksStillWatching, creditsAt, episodeCode, episodeLine, introAt, streakAfterAutoplay, streakAfterInput,
  reachedEnd, thumbnailAt, upNextReducer, upNextStart,
} from '../player/upNext'
import '../styles/player.css'

type Overlay = null | 'menu' | 'list' | 'bar'
type Aspect = 'contain' | 'cover' | 'fill'
const ASPECTS: Array<{ id: Aspect; label: string }> = [{ id: 'contain', label: 'Fit' }, { id: 'cover', label: 'Fill' }, { id: 'fill', label: 'Stretch' }]
const SLEEP = [null, 15, 30, 45, 60, 90, 120]
/** No input for this long while playing hides the controls. */
const CHROME_IDLE_MS = 3000
/** Two taps on one side of the picture within this are a skip, not two taps. */
const DOUBLE_TAP_MS = 300
type Range = [number, number]

/**
 * `room`: play as a member of a watch room. The room supplies the stream and the transport controls go to it.
 * `playId`/`playSearch`: the /play address this player plays (PlayerHost); `mini`: minimised to the bar at
 * the bottom of the app, playing on while the viewer browses.
 */
export function Player({ room, onRejoin, playId, playSearch, mini = false }: {
  room?: RoomSession; onRejoin?: () => void; playId?: string; playSearch?: string; mini?: boolean
} = {}) {
  const params = useParams()
  const routeId = playId ?? decodeURIComponent(params.id ?? '')
  const id = room ? room.room.id : routeId
  const [routeSp] = useSearchParams()
  const sp = useMemo(() => (playSearch !== undefined ? new URLSearchParams(playSearch) : routeSp), [playSearch, routeSp])
  const miniRef = useRef(mini)
  miniRef.current = mini
  const sourceId = sp.get('source')
  const variantId = sp.get('variant') ?? undefined
  const profileId = useSession((s) => s.profile?.id)
  const audioChoice = sp.get('audio_choice')
  const audioParam = sp.get('audio')
  const audioTrack = audioParam !== null && /^\d{1,3}$/.test(audioParam) ? Number(audioParam) : null
  const catchup = sp.get('catchup')
  const rewindAt = sp.get('rewind')
  const bufferAt = sp.get('buffer_at')
  const previewScene = sp.get('preview_scene') === '1'
  const sceneAt = sp.get('scene_ms')
  const sceneStart = sceneAt && /^\d{1,10}$/.test(sceneAt) ? Number(sceneAt) : undefined
  const recordingStart = id.startsWith('rec:') && sp.get('recording_start') === '1' ? 0 : undefined
  const allowUnverifiedAudio = useMemo(() => !!profileId && hasAudioConsent(audioChoice, id, variantId, { sourceId, catchupProgrammeId: catchup, rewindAt }), [profileId, audioChoice, id, variantId, sourceId, catchup, rewindAt])
  const location = useLocation()
  // Browsing under a minimised player changes the address, not what this player plays.
  const fullKey = useRef(location.key)
  if (!mini) fullKey.current = location.key
  const locationKey = fullKey.current
  const selectionKey = `${profileId}|${id}|${sp.toString()}|${locationKey}`
  const [manualChoice, setManualChoice] = useState<string | null>(null)
  const navigate = useNavigate()
  const closeMini = useDock((s) => s.close)
  /** Another stream of this player (a zap, a rewind, an audio choice, the next episode): the address follows it, or the mini player does. */
  const replacePlay = useCallback((to: string) => {
    if (!miniRef.current) { navigate(to, { replace: true }); return }
    const url = new URL(to, 'http://player.invalid')
    useDock.getState().update({ id: decodeURIComponent(url.pathname.replace(/^\/play\//, '')), search: url.search })
  }, [navigate])
  const cancelPending = () => {
    if (miniRef.current) closeMini()
    else if (activeId.current === id && hasPlaybackEntry(location.state, location.pathname + location.search)) navigate(-1)
    else navigate('/live', {replace:true})
  }
  const pictureRef = useRef<HTMLVideoElement>(null)
  const canvasAudioRef = useRef<HTMLAudioElement>(null)
  // The Android TV app plays with its own player; should this one ever show there, it has no window to leave.
  const tv = inTvShell()
  const isChannel = id.startsWith('ch:')
  // A finished recording (rec:<id>) plays like a title, but has no title page to choose a source on.
  const isRecording = id.startsWith('rec:')
  // Router URL updates can precede the next React commit. Remote events in
  // that gap must use the selected channel, not the previous render's id.
  const activeId = useRef(id)
  useLayoutEffect(() => { activeId.current = id }, [id])

  // A feed failover's switch: the channel it left, named to the server so that channel's stream is freed first.
  const [replacing, setReplacing] = useState<{ to: string; from: string } | null>(null)
  const replaces = !room && replacing?.to === id ? replacing.from : null
  const req = useMemo(() => ({ id, sourceId, variantId, allowUnverifiedAudio, catchupProgrammeId: catchup, rewindAt, bufferAt, startPositionMs: sceneStart ?? recordingStart, previewOnly: previewScene, audioTrack, replaces }), [id, sourceId, variantId, allowUnverifiedAudio, catchup, rewindAt, bufferAt, recordingStart, sceneStart, previewScene, audioTrack, replaces])
  const channelAudio = useChannelAudio(req, manualChoice === selectionKey)
  // A room's audio was settled when the member joined; its stream comes from the room, without a local rewind buffer.
  const audio = room ? { ...channelAudio, enabled: false, blocked: false, request: req } : channelAudio
  // Quality: this browser's choice, with one of its own for when the browser says data is short.
  const dataSaver = useMemo(() => savingData((navigator as Navigator & { connection?: Parameters<typeof savingData>[0] }).connection), [])
  const [quality, setQualityState] = useState<QualityHeight | null>(() => loadQuality(dataSaver))
  const canvas = useUi(s => s.canvasPlayback)
  const pb = usePlayback(pictureRef, audio.request, { report: !previewScene, canvasAudio: canvas && !tv && !room ? canvasAudioRef : undefined, buffer: !room && !previewScene, descriptor: room?.descriptor, maxHeight: quality })
  useEffect(() => {
    reportPlayerActivity(pb.state === 'playing')
    return () => reportPlayerActivity(false)
  }, [pb.state])
  // The Android app on a phone or tablet: full screen it hides the system bars, plays in landscape on a
  // phone and shrinks into picture-in-picture on Home while it plays. It does all of that itself, so this
  // player offers neither a full-screen nor a picture-in-picture button there.
  const touchApp = inTouchShell()
  useEffect(() => { if (touchApp && !mini) reportWebPlayer(true, pb.state === 'playing') }, [touchApp, mini, pb.state])
  useEffect(() => { if (touchApp && !mini) return () => reportWebPlayer(false, false) }, [touchApp, mini])

  const videoRef = pb.mediaRef
  const { desc, state } = pb
  useEffect(() => {
    const v = pictureRef.current
    if (!v || !previewScene || sceneStart == null) return
    const stop = () => { if ((desc?.start_position_ms ?? 0) + v.currentTime * 1000 >= sceneStart + 8000) v.pause() }
    v.addEventListener('timeupdate', stop)
    return () => v.removeEventListener('timeupdate', stop)
  }, [previewScene, sceneStart, desc])
  useEffect(() => {
    if (pb.requiresEdition === id && !room && !mini && activeId.current === id && !isChannel)
      navigate(`/title/${encodeURIComponent(id)}?choose=1`, { replace: true })
  }, [pb.requiresEdition, room, mini, id, isChannel, navigate])
  const live = desc?.id === id ? !!desc.live : isChannel && !catchup && !rewindAt
  // A restart-at-offset stream: the media element starts at `offset` seconds into the title and only
  // knows what the server has produced so far; the title's length comes from the descriptor.
  const restartable = desc?.id === id && desc.start_position_ms != null
  const offset = restartable ? (desc.start_position_ms ?? 0) / 1000 : 0
  const fullDuration = restartable && desc.duration_ms ? desc.duration_ms / 1000 : 0

  const setCanvas = useUi(s => s.setCanvasPlayback)
  const toast = useUi((s) => s.toast)
  const stored = useUi((s) => s.channelList)
  const setChannelList = useUi((s) => s.setChannelList)
  const setLast = useUi((s) => s.setLastChannelId)
  const sleepMinutes = useUi((s) => s.sleepMinutes)
  const setSleep = useUi((s) => s.setSleepMinutes)
  const fallback = useChannels({ limit: 80 })
  useEffect(() => { if (isChannel && stored.channels.length === 0 && fallback.data) setChannelList(fallback.data.list_id ?? null, fallback.data.channels ?? []) }, [isChannel, stored.channels.length, fallback.data, setChannelList])
  const list = stored.channels
  const idx = list.findIndex((c) => c.id === id)
  const channel = idx >= 0 ? list[idx] : undefined

  const [overlay, setOverlayState] = useState<Overlay>(null)
  const overlayRef = useRef<Overlay>(null)
  overlayRef.current = overlay
  // The menu and the channel list can be opened from the control bar; closing them returns to the bar.
  const returnTo = useRef<Overlay>(null)
  // `focus`: where in the bar a remote lands (the scrubber after OK paused a film, else Play).
  const setOverlay = useCallback((o: Overlay, focus = 'pb:play') => {
    const cur = overlayRef.current
    if (o === 'menu' || o === 'list') returnTo.current = cur === 'bar' ? 'bar' : null
    if (o === 'bar' && cur !== 'bar') window.setTimeout(() => void setFocus(focus), 20)
    if (o === null && cur === 'bar') void setFocus('pv:video')
    overlayRef.current = o
    setOverlayState(o)
  }, [])
  const closeOverlay = useCallback(() => {
    const back = overlayRef.current === 'bar' ? null : returnTo.current
    returnTo.current = null
    if (overlayRef.current === 'bar') void setFocus('pv:video')
    overlayRef.current = back
    setOverlayState(back)
  }, [])
  // Live starts with only the channel OSD so Up/Down zap straight away; VOD starts with the control bar visible.
  const [ui, setUi] = useState(() => !isChannel || !!room)
  const [osd, setOsd] = useState(true)
  const [paused, setPaused] = useState(true)
  // `produced` is what a restart-at-offset stream can seek in without a new stream; `buffered` what is downloaded.
  const [time, setTime] = useState<{ cur: number; dur: number; seekable: boolean; buffered: Range[]; produced: Range[] }>({ cur: 0, dur: 0, seekable: false, buffered: [], produced: [] })
  useEffect(() => { setTime((t) => ({ ...t, cur: videoRef.current?.currentTime ?? 0 })) }, [desc, videoRef])
  const [aspect, setAspect] = useState<Aspect>('contain')
  // The menu opens on what its button named: audio, subtitles, settings, or everything (the remote's Menu key).
  const [openSetting, setOpenSetting] = useState<PlayerSetting | null>(null)
  const [menuSection, setMenuSection] = useState<MenuSection>('all')
  const [help, setHelp] = useState(false)
  // Stream information: a panel beside the picture, not a dialog. Playback and the keys carry on.
  const [report, setReport] = useState<{ id: string; position: number; playing: boolean } | null>(null)
  const [info, setInfo] = useState(false)
  const infoRef = useRef(false)
  infoRef.current = info
  // Volume, mute, speed: this browser's, kept across titles.
  const [prefs, setPrefsState] = useState<PlayerPrefs>(loadPrefs)
  const prefsRef = useRef(prefs)
  const setPrefs = useCallback((change: Partial<PlayerPrefs>) => {
    const next = { ...prefsRef.current, ...change }
    prefsRef.current = next
    setPrefsState(next)
    savePrefs(next)
  }, [])
  // One line of feedback for a key that changes something unseen ("Volume 60%", "Subtitles off").
  const [flash, setFlash] = useState<string | null>(null)
  const flashTimer = useRef(0)
  const showFlash = useCallback((text: string) => {
    setFlash(text)
    window.clearTimeout(flashTimer.current)
    flashTimer.current = window.setTimeout(() => setFlash(null), 1400)
  }, [])
  useEffect(() => () => window.clearTimeout(flashTimer.current), [])
  const [digits, setDigits] = useState('')
  const digitsRef = useRef('')
  const now = useNow(15_000)
  // ---- watch room ----
  const duration = fullDuration || time.dur
  const canSeek = !live && (restartable ? fullDuration > 0 || time.seekable : time.seekable)
  const roomCtl = useRoomPlayer(room, videoRef, {
    state, audioBlocked: pb.audioBlocked, pause: pb.pause, resume: pb.resume, reload: pb.reload,
    offsetS: offset, durationS: duration, restartable,
  }, onRejoin)
  // ---- seeking: presses add up to one seek (seekSteps.ts); a room is asked instead of the element ----
  const roomSeekTo = roomCtl?.seekTo, roomCanControl = roomCtl?.canControl
  const roomSeek = useMemo(() => (roomSeekTo && roomCanControl ? { seekTo: roomSeekTo, canControl: roomCanControl } : null), [roomSeekTo, roomCanControl])
  const seek = useSeekControl(videoRef, { enabled: canSeek, offsetS: offset, durationS: duration, restartable, restart: pb.seekTo, room: roomSeek }, desc, state === 'error')
  // Watch together from the player: the room that was just made, shown with its link and code.
  const [together, setTogether] = useState<Room | null>(null)
  const [startingRoom, setStartingRoom] = useState(false)
  const mayStartRoom = useCan('rooms.create')
  // A phone (upright or on its side): the transport sits in the middle of the picture and the seldom-used
  // actions go behind ⋯. Only a finger to point with: no volume control (the device's buttons are the volume).
  const compact = usePlayerCompact()
  const touchOnly = useTouchOnly()
  const [moreOpen, setMoreOpen] = useState(false)
  const playOnOpen = usePlayOnUi((s) => !!s.request)
  const [lockId, setLockId] = useState<string | null>(null)
  const locked = lockId === id && !mini
  useEffect(() => { if (locked) void setFocus('pt:unlock') }, [locked])
  useEffect(() => { setLockId(null) }, [id, mini])
  const liveSeek = useRef<LiveSeek | null>(null)
  const zappable = isChannel && !room
  // Someone holding a game controller is shown its buttons beside the controls.
  const padRecent = useControllerRecent()
  // A dialog has the keys. The control bar does not: only its arrows and OK are navigation there.
  const blocking = audio.blocked || overlay === 'menu' || overlay === 'list' || help || moreOpen || playOnOpen || state === 'error' || state === 'handoff' || !!roomCtl?.modal || !!together
  const blockingRef = useRef(false)
  blockingRef.current = blocking || activeId.current !== id
  const [backHint, setBackHint] = useState(false)

  // ---- activity-driven chrome ----
  const idle = useRef(0)
  // A pointer resting on the controls is using them.
  const overChrome = useRef(false)
  const poke = useCallback(() => {
    setUi(true)
    window.clearTimeout(idle.current)
    const hide = () => { if (overChrome.current) idle.current = window.setTimeout(hide, CHROME_IDLE_MS); else setUi(false) }
    idle.current = window.setTimeout(hide, CHROME_IDLE_MS)
  }, [])
  const unlock = () => {
    setLockId(null)
    poke()
    requestAnimationFrame(() => { void setFocus('pt:lock') })
  }
  const osdTimer = useRef(0)
  const showOsd = useCallback(() => {
    setOsd(true)
    window.clearTimeout(osdTimer.current)
    osdTimer.current = window.setTimeout(() => setOsd(false), 4000)
  }, [])
  const hideChrome = useCallback(() => { window.clearTimeout(idle.current); setUi(false) }, [])
  // a zap shows the OSD only; the control bar stays hidden so repeated Up/Down keep zapping
  useEffect(() => { showOsd() }, [id, showOsd])
  useEffect(() => { if (!isChannel) poke(); return () => { window.clearTimeout(idle.current); window.clearTimeout(osdTimer.current) } }, [isChannel, poke])
  useEffect(() => { document.title = `${desc?.title ?? channel?.name ?? 'Playing'} · StreamHub`; return () => { document.title = 'StreamHub' } }, [desc?.title, channel?.name])

  // ---- video events ----
  useEffect(() => {
    const v = videoRef.current
    if (!v) return
    const buffered = (): Range[] => Array.from({ length: v.buffered.length }, (_, i) => [v.buffered.start(i), v.buffered.end(i)])
    const t = () => setTime({ cur: v.currentTime, dur: Number.isFinite(v.duration) ? v.duration : 0, seekable: v.seekable.length > 0, buffered: buffered(), produced: seekableRanges(v) })
    // Paused shows the controls by itself (showChrome). It must not also leave them marked "in use": the element is
    // paused in passing by every zap and every new stream, and nothing would hide them again once it plays.
    const p = () => setPaused(v.paused)
    const moved = ['timeupdate', 'loadedmetadata', 'durationchange', 'progress', 'seeking', 'seeked'] as const
    for (const name of moved) v.addEventListener(name, t)
    v.addEventListener('pause', p); v.addEventListener('play', p)
    return () => { for (const name of moved) v.removeEventListener(name, t); v.removeEventListener('pause', p); v.removeEventListener('play', p) }
  }, [videoRef])

  // ---- volume, mute, speed ----
  const setSilenced = pb.setSilenced
  const silencedRef = useRef(setSilenced)
  silencedRef.current = setSilenced
  useEffect(() => { const v = videoRef.current; if (v) v.volume = prefs.volume }, [prefs.volume, videoRef])
  useEffect(() => { silencedRef.current(prefs.muted) }, [prefs.muted])
  // A room plays at one speed for everyone, and live has no faster.
  const speed = live || room ? 1 : prefs.speed
  useEffect(() => {
    const v = videoRef.current
    if (!v) return
    // Loading a new stream puts the element back to normal speed.
    const apply = () => { if (v.playbackRate !== speed) v.playbackRate = speed }
    apply()
    v.addEventListener('loadedmetadata', apply)
    return () => v.removeEventListener('loadedmetadata', apply)
  }, [speed, videoRef])
  const changeVolume = useCallback((volume: number) => {
    setPrefs({ volume, muted: volume === 0 })
    showFlash(volume === 0 ? 'Muted' : `Volume ${Math.round(volume * 100)}%`)
  }, [setPrefs, showFlash])
  const toggleMute = useCallback(() => {
    const now = prefsRef.current
    // Unmuting at zero would change nothing anyone can hear.
    const muted = !now.muted
    setPrefs(muted ? { muted } : { muted, volume: now.volume === 0 ? 0.5 : now.volume })
    showFlash(muted ? 'Muted' : `Volume ${Math.round((now.volume === 0 ? 0.5 : now.volume) * 100)}%`)
  }, [setPrefs, showFlash])
  const changeSpeed = useCallback((next: number) => {
    setPrefs({ speed: next })
    showFlash(`Speed ${speedLabel(next).toLowerCase()}`)
  }, [setPrefs, showFlash])

  // Leaving: full screen goes back to where the player was opened from; minimised, the bar just closes.
  const exit = useCallback(() => { if (miniRef.current) closeMini(); else navigate(-1) }, [navigate, closeMini])
  const leaveOrExit = roomCtl ? roomCtl.askLeave : exit
  const togglePlay = () => { if (roomCtl) { roomCtl.toggle(); return } const v = videoRef.current; if (!v) return; if (v.paused) pb.resume(); else pb.pause() }
  // OK on Play in the bar: once it plays again the remote is done there, so focus goes back to the picture and the bar may hide.
  const playFromBar = () => {
    const resuming = !!videoRef.current?.paused
    togglePlay()
    if (resuming && overlayRef.current === 'bar') { closeOverlay(); poke() }
  }
  const openMenu = useCallback((section: MenuSection) => { setOpenSetting(null); setMenuSection(section); setOverlay('menu') }, [setOverlay])
  // Offered for a film this player resolves itself: a room's stream is the room's, a channel comes as it is.
  const qualities = (!live || desc?.canvas) && !room && desc?.id === id ? qualityOptions(desc.media_info, !!desc.canvas) : []
  const chooseQuality = (height: QualityHeight | null, label: string) => {
    setQualityState(height)
    saveQuality(dataSaver, height)
    if (height !== chosenQuality(qualities, quality)) {
      // The new stream starts where this one is: show that place, not zero, while it comes.
      if (!live) seek.setHeading(position)
      pb.setMaxHeight(height)
      showFlash(`Quality: ${label}`)
    }
    closeOverlay()
  }
  const chooseSubtitle = (trackId: number, label?: string) => {
    pb.setSubtitle(trackId)
    if (trackId >= 0 && label) setPrefs({ subtitle: label })
  }
  // C: off when they are on, else the track used last (by its name, across titles), else the first.
  const toggleSubtitles = () => {
    const subs = pb.tracks().subs
    if (subs.some((t) => t.active)) { pb.setSubtitle(-1); showFlash('Subtitles off'); return }
    const wanted = subs.find((t) => t.label === prefsRef.current.subtitle) ?? subs[0]
    if (!wanted) { showFlash('No subtitles in this stream'); return }
    chooseSubtitle(wanted.id, wanted.label)
    showFlash(`Subtitles: ${wanted.label}`)
  }
  const startTogether = async () => {
    if (startingRoom) return
    setStartingRoom(true)
    try {
      setTogether(await createRoom({ id, variant_id: variantId ?? null, audio_track: desc?.id === id && desc.audio_track != null ? desc.audio_track : audioTrack }))
      setOverlay(null)
    } catch (e) { toast(e instanceof Error ? e.message : 'Could not start a room.', 'error') } finally { setStartingRoom(false) }
  }
  const pip = useCallback(async () => {
    const v = videoRef.current
    if (!v) return
    try {
      if (document.pictureInPictureElement) await document.exitPictureInPicture()
      else if (v instanceof HTMLVideoElement && document.pictureInPictureEnabled) await v.requestPictureInPicture()
      else toast('Picture-in-picture is not supported in this browser.', 'error')
    } catch { toast('Picture-in-picture could not start.', 'error') }
  }, [toast, videoRef])
  const fullscreen = useCallback(() => {
    if (document.fullscreenElement) void document.exitFullscreen()
    else void document.documentElement.requestFullscreen?.().catch(() => undefined)
  }, [])

  /** `from`: a feed failover's switch, which names the channel it leaves; any other change of channel clears that. */
  const zapTo = useCallback((cid: string, from?: string) => {
    const previous = activeId.current
    if (cid === previous) return
    activeId.current = cid
    blockingRef.current = true
    setLast(previous)
    setReplacing(from ? { to: cid, from } : null)
    replacePlay(`/play/${encodeURIComponent(cid)}`)
  }, [replacePlay, setLast])
  const zap = useCallback((d: number) => {
    if (!list.length) return
    const currentIndex = list.findIndex((c) => c.id === activeId.current)
    const i = currentIndex < 0 ? 0 : (currentIndex + d + list.length) % list.length
    const c = list[i]
    if (c) zapTo(c.id)
  }, [list, zapTo])
  // ---- feed failover: a live game channel that stops moves to another feed of the same game ----
  const shownName = desc?.id === id ? desc.title : channel?.name
  const nameRef = useRef(shownName)
  nameRef.current = shownName
  useFeedFailover(videoRef, {
    // Live at its edge only: not catch-up, a rewind, the local buffer's past, nor a room's one stream.
    enabled: zappable && live && !catchup && !rewindAt && !pb.timeshifted,
    channel: id, state, held: audio.blocked, refused: pb.refused,
    onSwitch: (to, from) => {
      if (activeId.current !== from) return  // the viewer moved on meanwhile
      zapTo(to.channel_id, from)
      toast(switchNotice(nameRef.current ?? 'This channel', to.channel_name))
    },
  })

  // The controls stay while they are in use: paused, a remote inside the bar, a menu open, a seek not landed yet.
  const seeking = seek.pending !== null || seek.heading !== null
  const showChrome = ui || paused || overlay === 'bar' || overlay === 'menu' || seeking
  const chromeRef = useRef(false)
  chromeRef.current = showChrome
  const pausedRef = useRef(false)
  pausedRef.current = paused
  // What held the controls has ended: they get the usual few seconds, not none.
  const held = overlay === 'menu' || seeking
  const wasHeld = useRef(false)
  useEffect(() => {
    if (wasHeld.current && !held) poke()
    wasHeld.current = held
  }, [held, poke])

  // A committed seek shows where it is headed, not where the old stream still is.
  const position = seek.heading ?? offset + time.cur

  // ---- skip intro / credits, Up next, Still watching (the rules are player/upNext.ts) ----
  const autoplayPref = useProfilePreference<boolean>('autoplay_next', true, (raw) => (typeof raw === 'boolean' ? raw : null))
  const autoplay = autoplayPref.value
  const autoplayRef = useRef(autoplay)
  autoplayRef.current = autoplay
  // Back closes the player unless this profile chose to have it shrink to the mini player (`back_minimises`, missing = off).
  const backMinimisesPref = useProfilePreference<boolean>('back_minimises', false, (raw) => (typeof raw === 'boolean' ? raw : null))
  const backMinimisesRef = useRef(backMinimisesPref.value)
  backMinimisesRef.current = backMinimisesPref.value
  const current = desc?.id === id ? desc : null
  // Only a title this player resolves itself: never in a room, on a channel, in catch-up or a recording.
  const extras = !!current && !room && !current.live && !isChannel && !isRecording && !catchup && !rewindAt
  const markers = useMemo(() => (extras && current ? current.markers ?? [] : []), [extras, current])
  useDownloadNextEpisode(!room && !previewScene && !pb.error ? current?.download_next_id : null)
  const nextEp = extras ? current?.next ?? null : null
  const prevEp = extras ? current?.previous ?? null : null
  const episodic = !!nextEp || !!prevEp || (extras && current?.episode_number != null)
  const positionMs = position * 1000
  const upStart = nextEp ? upNextStart(markers, duration > 0 ? duration * 1000 : current?.duration_ms) : null
  const [card, dispatchCard] = useReducer(upNextReducer, UP_NEXT_IDLE)
  useEffect(() => { dispatchCard({ type: 'reset' }) }, [id])
  const positionStep = Math.floor(positionMs / 250)
  useEffect(() => { dispatchCard({ type: 'position', positionMs: positionStep * 250, startMs: upStart }) }, [positionStep, upStart])
  const cardShown = !!nextEp && card.phase !== 'hidden'
  useEffect(() => {
    if (!cardShown) return
    const tick = window.setInterval(() => dispatchCard({ type: 'tick', ms: 250, playing: videoRef.current ? !videoRef.current.paused : false, autoplay: autoplayRef.current }), 250)
    return () => window.clearInterval(tick)
  }, [cardShown, videoRef])
  // The card's own clock follows the picture's end and every seek.
  const hasNext = !!nextEp
  const offsetRef = useRef(offset)
  offsetRef.current = offset
  const upStartRef = useRef(upStart)
  upStartRef.current = upStart
  useEffect(() => {
    const v = videoRef.current
    if (!v || !hasNext) return
    const ended = () => dispatchCard({ type: 'ended', autoplay: autoplayRef.current })
    const seeking = () => dispatchCard({ type: 'seek', toMs: (offsetRef.current + v.currentTime) * 1000, startMs: upStartRef.current })
    v.addEventListener('ended', ended)
    v.addEventListener('seeking', seeking)
    return () => { v.removeEventListener('ended', ended); v.removeEventListener('seeking', seeking) }
  }, [hasNext, videoRef])
  // A restart-at-offset seek starts a new stream instead of seeking the element.
  useEffect(() => { if (seek.heading !== null) dispatchCard({ type: 'seek', toMs: seek.heading * 1000, startMs: upStartRef.current }) }, [seek.heading])
  // Still watching: autoplays in a row with nobody pressing, clicking or touching anything.
  const streak = useRef(0)
  const [still, setStill] = useState(false)
  // The prompt is a dialog: its buttons have the keys, not the player's shortcuts.
  if (still) blockingRef.current = true
  useEffect(() => {
    const input = () => { streak.current = streakAfterInput() }
    window.addEventListener('keydown', input, true)
    window.addEventListener('pointerdown', input, true)
    return () => { window.removeEventListener('keydown', input, true); window.removeEventListener('pointerdown', input, true) }
  }, [])
  // The audio language chosen for this episode is asked for again in the next one.
  const carryLanguage = useRef<string | null>(null)
  const languageNow = (): string | null => {
    if (current?.audio_track != null) return current.audio_tracks?.find((t) => t.index === current.audio_track)?.language ?? null
    return pb.tracks().audio.find((t) => t.active)?.language ?? null
  }
  const audioLanguages = pb.tracks().audio.map((t) => t.language ?? '').join(',')
  useEffect(() => {
    const wanted = carryLanguage.current
    if (!wanted || !current) return
    if (current.audio_track != null) {
      carryLanguage.current = null
      const track = (current.audio_tracks ?? []).find((t) => t.language === wanted)
      if (track && track.index !== current.audio_track) pb.selectAudioTrack(track.index)
      return
    }
    const tracks = pb.tracks().audio
    if (!tracks.length) return
    carryLanguage.current = null
    const track = tracks.find((t) => t.language === wanted)
    if (track && !track.active) pb.setAudio(track.id)
    // pb's functions are new every render; the descriptor and the tracks are what this follows.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [current, audioLanguages])
  /** `auto`: the countdown ran out. `manual`: Skip credits, Play next, the next-episode button. */
  const goNext = (how: 'auto' | 'manual') => {
    if (!nextEp) return
    if (how === 'auto' && asksStillWatching(streak.current)) {
      pb.pause()
      dispatchCard({ type: 'dismiss' })
      setStill(true)
      return
    }
    streak.current = how === 'auto' ? streakAfterAutoplay(streak.current) : streakAfterInput()
    carryLanguage.current = languageNow()
    pb.markCompleted()
    dispatchCard({ type: 'reset' })
    setStill(false)
    replacePlay(`/play/${encodeURIComponent(nextEp.id)}`)
  }
  const goPrevious = () => { if (prevEp) { dispatchCard({ type: 'reset' }); replacePlay(`/play/${encodeURIComponent(prevEp.id)}`) } }
  const goNextRef = useRef(goNext)
  goNextRef.current = goNext
  useEffect(() => { if (card.fire) goNextRef.current('auto') }, [card.fire])
  // A film's (or a last episode's) Skip credits: it was watched to the end, and the player closes.
  const finish = () => { pb.markCompleted(); exit() }
  // The same when its picture runs out: nothing follows it, so the screen goes back to the page it was
  // played from instead of holding the last frame until Back is pressed. A stream cut short is not the end.
  const finishRef = useRef(finish)
  finishRef.current = finish
  const endsPlayback = extras && !hasNext && !previewScene
  const totalMsRef = useRef<number | null>(null)
  totalMsRef.current = duration > 0 ? duration * 1000 : current?.duration_ms ?? null
  useEffect(() => {
    const v = videoRef.current
    if (!v || !endsPlayback) return
    const ended = () => { if (reachedEnd((offsetRef.current + v.currentTime) * 1000, totalMsRef.current)) finishRef.current() }
    v.addEventListener('ended', ended)
    return () => v.removeEventListener('ended', ended)
  }, [endsPlayback, videoRef])
  const intro = extras ? introAt(markers, positionMs) : null
  const credits = extras && !nextEp ? creditsAt(markers, positionMs) : null
  const skip = still ? null
    : intro ? { label: 'Skip intro', testId: 'skip-intro', run: () => seek.seekNow(intro.end_ms / 1000) }
    : cardShown || credits ? { label: 'Skip credits', testId: 'skip-credits', run: () => (nextEp ? goNext('manual') : finish()) }
    : null
  const showPage = current?.show ? `/title/${encodeURIComponent(current.show.id)}` : null
  const backToShow = () => {
    setStill(false)
    if (miniRef.current) { closeMini(); if (showPage) navigate(showPage); return }
    if (showPage) navigate(showPage, { replace: true }); else exit()
  }
  const preview = useMemo(() => {
    const t = extras ? current?.thumbnails : null
    return t ? (seconds: number) => thumbnailAt(t.url, t.interval_ms, seconds * 1000) : null
  }, [extras, current])
  const marks = useMemo(() => markers.map((m) => ({ type: m.type, from: m.start_ms / 1000, to: m.end_ms / 1000 })), [markers])

  // ---- minimise / expand ----
  const canMinimise = !room && !tv && state !== 'handoff'
  const minimise = () => {
    if (!canMinimise) return
    useDock.getState().minimise({ id: activeId.current, search: sp.toString() ? `?${sp}` : '' })
    setOverlay(null); setInfo(false); setHelp(false)
    if (Number(window.history.state?.idx) > 0) navigate(-1)
    else navigate(showPage ?? '/', { replace: true })
  }
  const expand = useCallback(() => navigate(`/play/${encodeURIComponent(activeId.current)}${sp.toString() ? `?${sp}` : ''}`, { state: EXPAND_STATE }), [navigate, sp])

  // ---- what a shortcut does (shortcuts.ts decides which key means what) ----
  const run = (action: ShortcutAction, repeat = false) => {
    const v = videoRef.current
    switch (action.type) {
      case 'toggle-play': togglePlay(); break
      case 'play': if (v?.paused) togglePlay(); break
      case 'pause': if (v && !v.paused) togglePlay(); break
      case 'stop': leaveOrExit(); break
      case 'seek-step': seek.step(action.dir, { held: repeat, big: action.big, stepS: action.stepS }); break
      case 'channel': zap(action.dir); showOsd(); break
      case 'seek-fraction': seek.jumpTo(fractionTarget(action.digit, duration)); break
      case 'seek-start': seek.jumpTo(0); break
      case 'seek-end': seek.jumpTo(endTarget(duration)); break
      case 'speed': changeSpeed(nextSpeed(prefsRef.current.speed, action.dir)); break
      case 'mute': toggleMute(); break
      case 'volume': changeVolume(nextVolume(prefsRef.current.muted ? 0 : prefsRef.current.volume, action.dir)); break
      case 'subtitles': toggleSubtitles(); break
      case 'menu': openMenu(action.section); break
      case 'fullscreen': fullscreen(); break
      case 'pip': void pip(); break
      // On a channel I has always shown what is on; it still does, beside how it is delivered.
      case 'info': setInfo((shown) => !shown); showOsd(); break
      case 'help': setHelp(true); break
    }
  }

  // ---- keyboard (capture so it wins over spatial navigation while nothing modal is open) ----
  // Live: controls hidden -> Up/Down zap, OK opens the channel list, Left/Right reveal the controls.
  //       controls visible -> Down or OK moves focus into the control bar; Up still zaps.
  // A film: Left/Right add up to one seek, Up/Down are the volume, OK pauses and puts focus on the scrubber.
  // In the bar: the arrows move between controls (Left/Right on the scrubber seek), OK activates, Up goes to the
  // scrubber and then back to the picture, Back hides the controls. Letter keys work there as anywhere.
  // The handler is registered once and reads the latest callbacks through a ref, so a key pressed right after a
  // zap never sees stale state.
  // zapping with the controls hidden keeps them hidden (poke() runs on every key)
  const hideIfHidden = useCallback((visible: boolean) => { if (!visible) hideChrome() }, [hideChrome])
  // A room never zaps: its live channel takes the keys a title does.
  const handlers = { id, locked, live: live && !room, titleLive: live, inRoom: !!room, canSeek, isChannel, zap, zapTo, togglePlay, run, seek, poke, showOsd, toast, hideIfHidden, mini, skip: skip?.run ?? null }
  const apiRef = useRef(handlers)
  apiRef.current = handlers
  useEffect(() => {
    let timer = 0
    const onKey = (e: KeyboardEvent) => {
      const a = apiRef.current
      // Minimised, the keys are the page's: the bar is reached and used like any other control.
      if (a.mini || a.locked || document.querySelector('[data-testid="recording-issue"], [data-testid="scene-editor"]')) return
      // Back keys go to the back stack (useBackHandler below) and must not re-show the controls they are hiding
      if (isBackKey(e)) return
      // A real volume key has set the device's volume already: the player's as well would count it twice.
      // The same keys sent by nav/gamepad.ts for a controller's right stick (untrusted) set the player's.
      if (e.isTrusted && (e.key === 'AudioVolumeUp' || e.key === 'AudioVolumeDown')) return
      // A text field keeps its keys.
      if (isTyping(e.target)) return
      const handled = () => { e.preventDefault(); e.stopImmediatePropagation() }
      if (chromeRef.current && document.activeElement?.closest('[data-testid="rewind-controls"], [data-testid="local-buffer-controls"]')) { a.poke(); return }
      // A zap updates the URL before React commits the next player. Keep the
      // keyboard last-channel shortcut out of the global Back stack in that gap.
      // Real remote Back still follows isBackKey above; open overlays keep Back.
      if (e.key === 'Backspace' && a.live && activeId.current !== a.id && overlayRef.current === null && !e.ctrlKey && !e.metaKey && !e.altKey) {
        handled()
        const last = useUi.getState().lastChannelId
        if (last) a.zapTo(last)
        return
      }
      const inBar = overlayRef.current === 'bar'
      if (inBar && e.key === 'ArrowUp' && !blockingRef.current) {
        a.poke()
        const row = barRow()
        // A second row of the bar (a phone, a channel's archive controls) is left by spatial navigation.
        if (row === 'lower') return
        handled()
        // The TV layout: Up from the timeline's line reaches the round buttons, Up from those the picture.
        if (row === 'line') { void setFocus('pb:subs'); return }
        if (row === 'actions') { setOverlay(null); return }
        if (row === 'first' && (a.canSeek || liveSeek.current?.available)) void setFocus('pb:scrub'); else setOverlay(null)
        return
      }
      const visible = chromeRef.current
      a.poke()
      if (blockingRef.current || e.ctrlKey || e.metaKey || e.altKey) return
      // OK goes to a pending seek target now instead of when the presses pause.
      if (e.key === 'Enter' && a.seek.hasPending()) { handled(); a.seek.commit(); return }
      if (/^[0-9]$/.test(e.key) && a.live) {
        handled()
        digitsRef.current = (digitsRef.current + e.key).slice(-4)
        setDigits(digitsRef.current)
        window.clearTimeout(timer)
        timer = window.setTimeout(() => {
          const n = Number(digitsRef.current)
          digitsRef.current = ''; setDigits('')
          const c = useUi.getState().channelList.channels.find((x) => x.number === n)
          if (c) apiRef.current.zapTo(c.id); else apiRef.current.toast(`No channel ${n}.`)
        }, 2000)
        return
      }
      if (a.live && liveSeek.current?.available) {
        if (!inBar && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) {
          handled(); liveSeek.current.step(e.key === 'ArrowLeft' ? -10 : 10); setOverlay('bar', 'pb:scrub'); return
        }
        if (['j', 'J', 'MediaRewind', 'l', 'L', 'MediaFastForward'].includes(e.key)) {
          handled(); liveSeek.current.step(['j', 'J', 'MediaRewind'].includes(e.key) ? -10 : 10); return
        }
      }
      const action = shortcutFor(e, { live: a.titleLive, room: a.inRoom, navigating: inBar, scrubbing: inBar && getCurrentFocusKey() === 'pb:scrub' })
      if (action) {
        handled()
        // A zap with the controls hidden keeps them hidden, as Up/Down's do.
        if (action.type === 'channel') a.hideIfHidden(visible)
        // A held key repeats a step, a zap or a volume change, never a toggle.
        if (!e.repeat || action.type === 'seek-step' || action.type === 'volume' || action.type === 'channel') a.run(action, e.repeat)
        return
      }
      // Inside the bar the arrows and OK belong to spatial navigation.
      if (inBar) return
      switch (e.key) {
        case 'ArrowUp': handled(); if (a.live) { a.hideIfHidden(visible); a.zap(1); a.showOsd() } else setOverlay('bar'); break
        case 'ArrowDown': handled()
          if (!a.live || visible) setOverlay('bar')
          else { a.hideIfHidden(visible); a.zap(-1); a.showOsd() }
          break
        case 'ArrowLeft': case 'ArrowRight': handled(); a.showOsd(); break
        case 'Backspace': if (a.live) {
          handled()
          const last = useUi.getState().lastChannelId
          if (last) a.zapTo(last); else a.toast('No previous channel yet.')
        } break
        case 'Enter': handled()
          if (a.live) setOverlay(visible ? 'bar' : 'list')
          else if (!visible && a.skip) a.skip()  // OK with the controls hidden takes a skip that is offered (Netflix-style)
          else {
            // OK pauses, and a remote then stands on the scrubber: Left/Right to look for a place, Down for the buttons.
            const pausing = !a.titleLive && videoRef.current?.paused === false
            a.togglePlay()
            if (pausing) setOverlay('bar', a.canSeek ? 'pb:scrub' : 'pb:play')
          }
          break
      }
    }
    window.addEventListener('keydown', onKey, true)
    return () => { window.removeEventListener('keydown', onKey, true); window.clearTimeout(timer) }
  }, [setOverlay, videoRef])

  // ---- media keys and the lock screen (Media Session) ----
  useEffect(() => {
    if (!('mediaSession' in navigator)) return
    const set = (action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
      try { navigator.mediaSession.setActionHandler(action, handler) } catch { /* an action this browser does not know */ }
    }
    const steps = live ? null : (dir: -1 | 1) => () => apiRef.current.run({ type: 'seek-step', dir, big: false })
    set('play', () => apiRef.current.run({ type: 'play' }))
    set('pause', () => apiRef.current.run({ type: 'pause' }))
    set('seekbackward', steps && steps(-1))
    set('seekforward', steps && steps(1))
    set('seekto', live ? null : (details) => { if (details.seekTime != null) apiRef.current.seek.seekNow(details.seekTime) })
    return () => { for (const action of ['play', 'pause', 'seekbackward', 'seekforward', 'seekto'] as const) set(action, null) }
  }, [live])
  const artwork = desc?.poster ?? channel?.logo ?? null
  const sessionTitle = desc?.title ?? channel?.name ?? ''
  const sessionSubtitle = desc?.subtitle ?? ''
  useEffect(() => {
    if (!('mediaSession' in navigator) || typeof MediaMetadata === 'undefined' || !sessionTitle) return
    try {
      navigator.mediaSession.metadata = new MediaMetadata({ title: sessionTitle, artist: sessionSubtitle, artwork: artwork ? [{ src: new URL(artwork, window.location.href).href }] : [] })
    } catch { /* artwork this browser will not take */ }
    return () => { navigator.mediaSession.metadata = null }
  }, [sessionTitle, sessionSubtitle, artwork])
  // Another of this account's devices may have started this here and drive it as a remote (cast/WebReceiver).
  useRemotePlayerHandle({
    snapshot: () => ({
      id: activeId.current, title: sessionTitle, poster: artwork, playing: !!videoRef.current && !videoRef.current.paused,
      position_ms: Math.max(0, Math.round(positionMs)), duration_ms: !live && duration > 0 ? Math.round(duration * 1000) : null, live, state,
    }),
    play: () => apiRef.current.run({ type: 'play' }),
    pause: () => apiRef.current.run({ type: 'pause' }),
    seek: (ms) => { if (!live) apiRef.current.seek.seekNow(ms / 1000) },
    stop: () => exit(),
  })

  // Back: close an overlay (leaving the control bar also hides it), then hide the controls, then leave.
  // Live with a previous channel: a second Back within BACK_TWICE_MS returns to that channel instead of leaving.
  const backTimer = useRef(0)
  useEffect(() => () => window.clearTimeout(backTimer.current), [])
  useBackHandler(() => {
    if (locked) { unlock(); return true }
    if (audio.blocked || activeId.current !== id) { cancelPending(); return true }
    // A seek that has not been made yet is the first thing Back takes away.
    if (seek.cancel()) return true
    // Still watching? Back goes back to the show; the Up next card is put away, and the episode plays on.
    if (still) { backToShow(); return true }
    if (cardShown && overlayRef.current !== 'menu' && overlayRef.current !== 'list') { dispatchCard({ type: 'dismiss' }); return true }
    // Then whatever is open, topmost first: a menu, the information panel, the control bar.
    const o = overlayRef.current
    if (o === 'menu' && openSetting) {
      void setFocus(`pm:${openSetting}`)
      setOpenSetting(null)
      return true
    }
    if (o === 'menu' || o === 'list') { closeOverlay(); return true }
    if (infoRef.current) { setInfo(false); return true }
    if (o) { closeOverlay(); hideChrome(); return true }
    if (chromeRef.current && !pausedRef.current) { hideChrome(); return true }
    // Back out of a room asks first: leaving gives the seat up.
    if (roomCtl) { roomCtl.askLeave(); return true }
    // Back while a film or an episode plays keeps it playing, minimised, when the profile asked for that; else it leaves.
    if (backMinimisesRef.current && !live && canMinimise && !pausedRef.current && state === 'playing') { minimise(); return true }
    const last = useUi.getState().lastChannelId
    if (!live || !last || last === activeId.current) return false
    if (backTimer.current) {
      window.clearTimeout(backTimer.current); backTimer.current = 0; setBackHint(false)
      zapTo(last); showOsd()
      return true
    }
    setBackHint(true)
    backTimer.current = window.setTimeout(() => { backTimer.current = 0; setBackHint(false); exit() }, BACK_TWICE_MS)
    return true
  }, !mini)
  // menu and list remember and restore the focused control; the bar moves focus itself (setOverlay)
  const tr = pb.tracks()
  // The server encoded one track of the file: the others are a new stream away, not a player switch.
  const fileTracks = desc?.id === id && desc.audio_track != null ? desc.audio_tracks ?? [] : []
  // The audio menu of a stream that names no tracks has nothing to choose: focus starts on what it does have.
  const menuFirst = menuSection === 'settings' ? (!live && !room ? 'pm:speed' : 'pm:aspect')
    : menuSection === 'audio' && !fileTracks.length && !tr.audio.length ? (pb.audioBlocked ? 'pm:consent' : 'pm:close') : 'pm:first'
  useOverlayFocus(overlay === 'menu' || overlay === 'list', overlay === 'list' ? 'pl:current' : menuFirst)
  const title = desc?.title ?? channel?.name ?? 'Loading…'
  // What the bar's audio and subtitle buttons say, and the lines of the top bar and the mini player.
  const fileTrack = fileTracks.find((t) => t.index === desc?.audio_track)
  const audioValue = fileTrack ? trackLabel(fileTrack) : tr.audio.find((t) => t.active)?.label ?? 'Default'
  const subsValue = tr.subs.find((t) => t.active)?.label ?? 'Off'
  // Under the title, as on the TV: how long it runs and what the picture is (HDR, 4K).
  const facts = [
    ...(!live && duration >= 60 ? [{ text: `${Math.round(duration / 60)} minutes`, chip: false }] : []),
    ...pictureChips(current?.media_info).map((text) => ({ text, chip: true })),
  ]
  const topLine = episodic ? episodeLine(current?.show?.title, current?.season_number, current?.episode_number) || null : null
  const miniTitle = current?.show?.title ?? (live ? channel?.name ?? title : title)
  const miniLine = episodic ? [episodeCode(current?.season_number, current?.episode_number), title].filter(Boolean).join(' · ') : live ? channel?.now?.title ?? null : null
  const mayTogether = mayStartRoom && !room && !catchup && !rewindAt && !isRecording
  // A screen with a finger can lock the controls against stray touches (a phone keeps the lock behind ⋯).
  const lockable = compact || (!tv && navigator.maxTouchPoints > 0)
  // Play on…: what plays here, from where it is, on another of this account's devices; this one becomes its remote.
  const mayPlayOn = canPlayOn() && !room && !previewScene && desc?.id === id && state !== 'error'
  const playOnElsewhere = () => openPlayOn({
    title,
    start: () => {
      // This device chosen: it already plays here.
      const target = playOnArmed()
      if (!target) return
      disarmPlayOn()
      const track = desc?.id === id && desc.audio_track != null ? desc.audio_track : audioTrack
      if (target.id === CHROMECAST_ID) {
        void chromecastLoad({
          id, sourceId, variantId, audioTrack: track, positionMs: live ? null : Math.max(0, Math.round(positionMs)),
          catchupProgrammeId: catchup, rewindAt,
        }).then((started) => { if (started) pb.pause() })
        return
      }
      void startPlayOn(target, {
        id, source_id: sourceId ?? undefined, variant_id: variantId, audio_track: track ?? undefined,
        position_ms: live ? undefined : Math.max(0, Math.round(positionMs)),
        catchup_programme_id: catchup ?? undefined, rewind_at: rewindAt ?? undefined, buffer_at: bufferAt ?? undefined,
      }).then((started) => { if (started) pb.pause() })
    },
  })
  // A phone's ⋯: what the transport row has no room for.
  const moreItems: OverflowItem[] = [
    ...(mayTogether ? [{ key: 'together', icon: 'people', label: 'Watch together', onEnter: () => void startTogether(), testId: 'player-together-btn', disabled: startingRoom } as OverflowItem] : []),
    ...(mayPlayOn ? [{ key: 'play-on', icon: 'tv', label: 'Play on…', onEnter: playOnElsewhere, testId: 'player-play-on' } as OverflowItem] : []),
    ...(lockable ? [{ key: 'lock', icon: 'lock', label: 'Lock player controls', onEnter: () => setLockId(id), testId: 'player-lock', group: 1 } as OverflowItem] : []),
    ...(!tv && !touchApp ? [{ key: 'fs', icon: 'fullscreen', label: 'Full screen', onEnter: fullscreen, group: 1 } as OverflowItem] : []),
  ]
  // Back to full screen from the mini player: the controls show, as on opening a film.
  const wasMini = useRef(mini)
  useEffect(() => {
    if (wasMini.current && !mini) poke()
    wasMini.current = mini
  }, [mini, poke])

  useEffect(() => { if (pb.audioBlocked) openMenu('audio') }, [pb.audioBlocked, openMenu])

  // ---- sleep timer ----
  const [sleepAt, setSleepAt] = useState<number | null>(null)
  useEffect(() => { setSleepAt(sleepMinutes ? Date.now() + sleepMinutes * 60_000 : null) }, [sleepMinutes])
  useEffect(() => {
    if (!sleepAt) return
    const id2 = window.setTimeout(() => {
      videoRef.current?.pause(); setSleep(null); toast('Sleep timer ended. Playback stopped.'); exit()
    }, Math.max(0, sleepAt - Date.now()))
    return () => window.clearTimeout(id2)
  }, [sleepAt, setSleep, toast, exit, videoRef])

  const savePlace = useRef<() => void>(() => {})
  savePlace.current = () => {
    const at = pb.programmeTime()
    if (pb.bufferWindow && pb.timeshifted && profileId && channel?.now && at != null && at >= Date.parse(channel.now.start) && at < Date.parse(channel.now.stop))
      saveLiveBookmark(profileId, id, channel.now.start, at)
  }
  useEffect(() => {
    const interval = window.setInterval(() => savePlace.current(), 5000)
    const save = () => savePlace.current()
    window.addEventListener('pagehide', save)
    return () => { save(); window.removeEventListener('pagehide', save); window.clearInterval(interval) }
  }, [])
  const pct = live && channel?.now ? progressOf(channel.now.start, channel.now.stop, now) : 0
  const loaded = (restartable ? time.produced : time.buffered).map(([from, to]): Range => [offset + from, offset + to])
  const hint = seek.pending ? seekHint(seek.pending.target - seek.pending.base) : null
  // Lock-screen and headset controls show the same place the bar does.
  const sessionAt = Math.floor(position / 5)
  useEffect(() => {
    if (!('mediaSession' in navigator) || live || !(duration > 0)) return
    try { navigator.mediaSession.setPositionState({ duration, position: Math.min(duration, Math.max(0, sessionAt * 5)), playbackRate: speed }) } catch { /* not supported, or a position it rejects */ }
  }, [live, duration, sessionAt, speed])

  // The channel banner, the skip button and the Up next card sit above the control bar, whose height depends on the screen and on what is offered.
  const rootRef = useRef<HTMLDivElement>(null)
  const bottomRef = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    const bar = bottomRef.current
    if (!bar || typeof ResizeObserver === 'undefined') return
    const measure = () => rootRef.current?.style.setProperty('--player-bar', `${bar.offsetHeight}px`)
    const watch = new ResizeObserver(measure)
    watch.observe(bar)
    measure()
    return () => watch.disconnect()
  }, [live, state, mini])

  // ---- pointer and touch on the picture ----
  // A mouse click plays or pauses and a double click is full screen. A finger shows or hides the controls,
  // and two taps on the left or right half skip ten seconds (more taps add up, like the keys).
  const pointer = useRef({ kind: 'mouse', shown: false })
  const lastTap = useRef({ side: 0, at: 0 })
  const onPictureClick = (e: MouseEvent<HTMLVideoElement>) => {
    if (pointer.current.kind !== 'touch') { togglePlay(); return }
    const box = e.currentTarget.getBoundingClientRect()
    const side = e.clientX < box.left + box.width / 2 ? -1 : 1
    const at = performance.now()
    const again = lastTap.current.side === side && at - lastTap.current.at < DOUBLE_TAP_MS
    lastTap.current = { side, at }
    if (again && liveSeek.current?.available) { liveSeek.current.step(side * 10); return }
    if (again && canSeek) { seek.step(side); return }
    if (pointer.current.shown && !paused) hideChrome(); else poke()
  }

  if (!audio.blocked && state === 'handoff' && desc?.handoff) {
    const h = desc.handoff
    return (
      <div className="player grid place-items-center p-6" data-testid="handoff" role="main">
        <FocusGroup focusKey="ho" className="flex flex-col gap-4 items-start" style={{ maxWidth: '34rem' }}>
          <h1 className="display">{desc.title}</h1>
          <p>This title plays in the {h.service_key} app. StreamHub opens it for you but cannot play it here.</p>
          <div className="flex gap-3">
            <Button focusKey="ho:open" primary icon="external" onEnter={() => window.open(h.web_url, '_blank', 'noopener')}>Open in app</Button>
            <Button focusKey="ho:back" onEnter={exit}>Back</Button>
          </div>
        </FocusGroup>
        <HandoffFocus />
      </div>
    )
  }

  return (
    <div className="player" ref={rootRef} data-testid="player" data-mini={mini || undefined} data-compact={compact || undefined} data-state={audio.blocked ? 'checking-audio' : state === 'playing' && desc?.id !== id ? 'resolving' : state} data-stream-start={restartable ? desc.start_position_ms ?? 0 : undefined} role="main"
      // A finger's taps are read on the picture (below); its drags on the controls keep them up through pointerdown.
      onPointerMove={(e) => { if (e.pointerType !== 'touch' && !mini) poke() }} onPointerDown={() => { if (!mini && !locked) poke() }} style={{ cursor: showChrome || mini ? 'default' : 'none' }}>
      {/* focus target for "the video itself": Up from the control bar lands here, so no hidden button keeps focus */}
      {!mini && !locked && <Focusable focusKey="pv:video" className="sr-only fx-none" scroll={false} label={title} role="presentation"><span /></Focusable>}
      {/* The same element full screen and minimised (it keeps its place among the children): the stream never restarts. */}
      <audio ref={canvasAudioRef} hidden />
      <video ref={pictureRef} playsInline poster={NO_POSTER} loop={live && desc?.mime === 'video/webm'} style={{ objectFit: mini ? 'cover' : aspect }} data-testid="video" aria-label={title}
        onPointerDown={(e) => { pointer.current = { kind: e.pointerType, shown: chromeRef.current } }}
        onDoubleClick={() => { if (pointer.current.kind !== 'touch' && !mini) fullscreen() }} onClick={(e) => { if (mini) expand(); else onPictureClick(e) }} />
      {canvas && !tv && !tr.subs.some(t => t.active) && <CanvasPicture key={id} videoRef={pictureRef} audioRef={desc?.canvas ? canvasAudioRef : undefined} fit={mini ? 'cover' : aspect} />}
      {mini && (
        <MiniBar title={miniTitle} line={miniLine} positionMs={position * 1000} durationMs={live ? null : duration > 0 ? duration * 1000 : null}
          playing={!paused} live={live} hasPrevious={!!prevEp} hasNext={!!nextEp} thumb={<span className="mini-video-slot" />}
          onPlayPause={togglePlay} onSeekBy={canSeek ? (delta) => seek.step(delta < 0 ? -1 : 1, { stepS: Math.abs(delta) / 1000 }) : undefined}
          onPrevious={goPrevious} onNext={() => goNext('manual')} onExpand={expand} onClose={exit}
          onTogether={mayTogether ? () => { expand(); void startTogether() } : undefined}
          onAudio={() => { expand(); openMenu('audio') }} />
      )}
      {locked && <div className="player-touch-lock" data-testid="touch-locked">
        <FocusGroup focusKey="pt:locked" boundary preferred="pt:unlock"><Button focusKey="pt:unlock" onEnter={unlock}>Unlock player controls</Button></FocusGroup>
      </div>}
      {!mini && !locked && <>

      {!audio.blocked && (state === 'resolving' || state === 'loading' || state === 'buffering' || state === 'reconnecting') && (
        <div className="grid place-items-center" style={{ position: 'absolute', inset: 0, zIndex: 2, pointerEvents: 'none' }} role="status">
          <div className="flex flex-col items-center gap-3">
            {/* Before the first frame the screen is the title's own artwork, not an empty black box. */}
            {(state === 'resolving' || state === 'loading') && artwork && <SafeImg className="player-splash-art" src={artwork} alt="" fallback={null} data-testid="player-splash-art" />}
            <span className="skel" style={{ width: 48, height: 48, borderRadius: 999 }} /><span>{state === 'reconnecting' ? 'Connection lost. Reconnecting…' : state === 'buffering' ? 'Buffering…' : 'Starting stream…'}</span>
          </div>
        </div>
      )}

      {!audio.blocked && state === 'error' && (
        <div className="grid place-items-center p-6" style={{ position: 'absolute', inset: 0, zIndex: 8, background: 'rgba(0,0,0,.8)' }} role="alert" data-testid="player-error">
          <FocusGroup focusKey="perr" className="flex flex-col gap-4 items-start" style={{ maxWidth: '34rem' }}>
            {pb.busy ? <>
              <h1 className="title-xl" data-testid="source-busy">{busyHeading(pb.busy)}</h1>
              {busyLines(pb.busy).map((line, i) => <p key={i}>{line}</p>)}
              <p className="muted">{pb.busy.active.length > 1 ? 'Try again once one of them has stopped.' : pb.busy.active.length ? 'Try again once that stream has stopped.' : 'Stop playback on another device, then try again.'}</p>
            </> : <>
              <h1 className="title-xl">Playback stopped</h1>
              <p>{pb.error ?? 'The stream could not be played.'}</p>
            </>}
            <div className="flex gap-3">
              {!pb.busy && !room && !isRecording && <Button focusKey="perr:source" onEnter={() => { if (audio.enabled) { setManualChoice(selectionKey); void audio.query.refetch() } else navigate(`/title/${encodeURIComponent(id)}?choose=1`) }}>Choose audio / source</Button>}
              <Button focusKey="perr:retry" primary icon="refresh" onEnter={pb.retryNow}>Try again</Button>
              <Button focusKey="perr:back" onEnter={leaveOrExit}>{room ? 'Leave room' : 'Back'}</Button>
            </div>
          </FocusGroup>
          <HandoffFocus keyName="perr:retry" />
        </div>
      )}

      {backHint && <div className="numpad label" role="status" aria-live="assertive" data-testid="back-hint" style={{ fontSize: 'var(--text-body)', color: '#fff' }}>Press Back again for the last channel</div>}
      {digits && <div className="numpad" role="status" aria-live="assertive" data-testid="digits">{digits}</div>}
      {seek.pending && hint && <SeekIndicator side={seek.pending.target < seek.pending.base ? 'left' : 'right'} hint={hint} />}
      {flash && <div className="player-flash" role="status" aria-live="polite" data-testid="player-flash">{flash}</div>}
      {sleepAt && <div className="label" style={{ position: 'absolute', zIndex: 4, top: '1rem', right: 'var(--safe-x)', background: 'rgba(8,10,16,.7)', padding: '0.25rem 0.75rem', borderRadius: 999, color: '#fff' }}>Sleep in {Math.max(1, Math.round((sleepAt - now) / 60_000))} min</div>}

      {/* the Up next card, Skip intro / Skip credits, Still watching: over the picture, above the controls */}
      {cardShown && !still && nextEp && (
        <div className="pextras-card" data-chrome={showChrome}>
          <UpNextCard next={nextEp} remainingMs={card.remainingMs} autoplay={autoplay} tv={tv || padRecent}
            onPlay={() => goNext('manual')} onKeepWatching={() => dispatchCard({ type: 'dismiss' })} />
        </div>
      )}
      {skip && <div className="pextras-skip" data-chrome={showChrome}><SkipButton label={skip.label} testId={skip.testId} onSkip={skip.run} /></div>}
      {still && nextEp && (
        <StillWatching title={current?.show?.title ?? title} image={nextEp.image} onContinue={() => goNext('manual')}
          onLeave={backToShow} leaveLabel={showPage ? 'Back to the show' : 'Back'} />
      )}

      {/* The controls over the picture, laid out as a web player's: the top bar (leave, the titles, minimise),
          then the timeline with its times and the transport row along the bottom. A phone has the transport
          in the middle of the picture and the seldom-used actions behind ⋯. */}
      <div className="player-ui" data-show={showChrome} data-testid="player-ui" data-compact={compact || undefined}>
        <div className="top">
          <FocusGroup focusKey="ptl" className="ptop-lead">
            <GlassButton focusKey="pt:back" icon={room ? 'exit' : 'back'} label={room ? 'Leave room' : 'Close player'} onEnter={leaveOrExit} testId="player-close" className="pbtn" />
          </FocusGroup>
          <div className="ptitle min-w-0">
            <h1 className="ptitle-main truncate" data-testid="player-title">{title}</h1>
            {topLine && <p className="ptitle-line truncate" data-testid="player-line">{topLine}</p>}
            {!topLine && desc?.subtitle && <p className="ptitle-line truncate">{desc.subtitle}</p>}
            {!compact && facts.length > 0 && <p className="ptitle-facts truncate" data-testid="player-facts">{facts.map((f) => <span key={f.text} data-chip={f.chip || undefined}>{f.text}</span>)}</p>}
          </div>
          {roomCtl?.top}
          <FocusGroup focusKey="pt" className="ptop-actions">
            {!live && !room && !previewScene && current?.progress_session_id && <SaveSceneButton key={current.progress_session_id} session={current.progress_session_id} position={positionMs} video={pictureRef} />}
            {lockable && !compact && <GlassButton focusKey="pt:lock" icon="lock" label="Lock player controls" onEnter={() => setLockId(id)} testId="player-lock" className="pbtn" />}
            {canMinimise && <GlassButton focusKey="pt:mini" icon="chevD" label="Minimise" title="Minimise: keep playing while you browse" onEnter={minimise} testId="player-minimise" className="pbtn" />}
          </FocusGroup>
          {!compact && <PlayerClock endsInS={!live && duration > 0 && state !== 'error' ? Math.max(0, duration - position) / speed : null} />}
        </div>
        <div className="bottom" ref={bottomRef} onPointerEnter={(e) => { if (e.pointerType === 'mouse') overChrome.current = true }} onPointerLeave={() => { overChrome.current = false }}>
          {zappable && live && !previewScene && desc?.id === id && !pb.audioBlocked && state !== 'error' &&
            <LocalBufferControls key={desc.url ?? id} window={pb.bufferWindow} media={videoRef} programmeTime={pb.programmeTime}
              playbackAt={pb.bufferPlaybackAt} seekServer={pb.seekBuffer} resume={pb.resume} control={liveSeek} timeshifted={pb.timeshifted} markLocalSeek={pb.markLocalSeek} livePosition={pb.livePosition} />}
          {/* A phone keeps its own bar: the timeline, then the transport in the middle of the picture and the rest in a row. */}
          {compact && !live && (
            <div className="ptimeline">
              <span className="ptime-el" data-testid="player-elapsed">{fmtDuration(position)}</span>
              <Scrubber position={position} duration={duration} loaded={loaded} target={seek.pending?.target ?? null} hint={hint}
                busy={seek.heading !== null} disabled={!canSeek} onSeek={seek.seekNow} onStep={(dir) => seek.step(dir)}
                onEnter={() => { if (seek.hasPending()) seek.commit(); else playFromBar() }} marks={marks} preview={preview} />
              <span role="button" tabIndex={-1} className="ptime" data-testid="player-time" onClick={() => setPrefs({ remaining: !prefs.remaining })}
                aria-label={`${fmtDuration(position)} of ${fmtDuration(duration)}. Select to show ${prefs.remaining ? 'the length' : 'the time remaining'}.`}
                title={prefs.remaining ? 'Show the length' : 'Show the time remaining'}>
                {prefs.remaining ? `−${fmtDuration(Math.max(0, duration - position))}` : fmtDuration(duration)}
              </span>
            </div>
          )}

          <FocusGroup focusKey="pb" className="pbar" data-testid="player-bar" preferred="pb:play">
            {compact ? (
              <div className="pbar-row">
                <div className="pbar-group pbar-start">
                {!touchOnly && <div className="pvol">
                  <GlassButton focusKey="pb:mute" icon={prefs.muted || prefs.volume === 0 ? 'mute' : 'volume'} pressed={prefs.muted} label={prefs.muted ? 'Unmute' : 'Mute'} title={`${prefs.muted ? 'Unmute' : 'Mute'} (M)`} onEnter={toggleMute} testId="player-mute" className="pbtn" />
                  <input type="range" className="pvol-slider" min={0} max={100} step={5} tabIndex={-1} aria-label="Volume" data-testid="player-volume"
                    value={prefs.muted ? 0 : Math.round(prefs.volume * 100)} onChange={(e) => changeVolume(Number(e.target.value) / 100)}
                    style={{ '--pvol': `${prefs.muted ? 0 : Math.round(prefs.volume * 100)}%` } as CSSProperties}
                    // The arrows are seek and volume keys, not this slider's: give the keyboard back once the mouse lets go.
                    onPointerUp={(e) => e.currentTarget.blur()} />
                </div>}
                {live && <span className="plive" data-behind={pb.timeshifted || undefined} data-testid="player-live">{pb.timeshifted ? 'Behind live' : 'Live'}</span>}
                </div>
                <div className="pbar-group pbar-center">
                {episodic && <GlassButton focusKey="pb:prev" icon="prev" label="Previous episode" disabled={!prevEp} onEnter={goPrevious} testId="player-prev" className="pbtn pbtn-ep" />}
                {!live && <HoldSkip focusKey="pb:back10" disabled={!canSeek} icon="back10" label="Back 10 seconds" title="Back 10 seconds (←, hold to go faster)" onStep={(held) => seek.step(-1, { held })} />}
                {zappable && <GlassButton focusKey="pb:ch-" icon="chevD" label="Channel down" title="Channel down (↓)" onEnter={() => zap(-1)} className="pbtn" />}
                <GlassButton focusKey="pb:play" icon={paused ? 'play' : 'pause'} label={paused ? 'Play' : 'Pause'} title={`${paused ? 'Play' : 'Pause'} (Space)`} onEnter={playFromBar} testId="player-play" className="pbtn pbtn-play" />
                {zappable && <GlassButton focusKey="pb:ch+" icon="up" label="Channel up" title="Channel up (↑)" onEnter={() => zap(1)} className="pbtn" />}
                {!live && <HoldSkip focusKey="pb:fwd30" disabled={!canSeek} icon="fwd30" label="Forward 30 seconds" title="Forward 30 seconds (Shift+→, hold to go faster)" onStep={(held) => seek.step(1, { stepS: 30, held })} />}
                {episodic && <GlassButton focusKey="pb:next" icon="next" label="Next episode" disabled={!nextEp} onEnter={() => goNext('manual')} testId="player-next" className="pbtn pbtn-ep" />}
                </div>
                <div className="pbar-group pbar-end">
                <GlassButton focusKey="pb:subs" icon="cc" pressed={tr.subs.some((t) => t.active)} label="Audio and subtitles" title={`Audio and subtitles · ${audioValue} · Subtitles ${subsValue.toLowerCase() === 'off' ? 'off' : subsValue} (A, C)`} onEnter={() => openMenu('tracks')} testId="player-subs-btn" className="pbtn" />
                <GlassButton focusKey="pb:menu" icon="gear" label="Settings" title="Settings (S)" onEnter={() => openMenu('settings')} testId="player-menu-btn" className="pbtn" />
                {zappable && <GlassButton focusKey="pb:list" icon="episodes" label="Channels" title="Channels (OK)" onEnter={() => setOverlay('list')} testId="player-list-btn" className="pbtn" />}
                {!compact && <>
                  {mayTogether && <GlassButton focusKey="pb:together" icon="people" disabled={startingRoom} label="Watch together" onEnter={() => void startTogether()} testId="player-together-btn" className="pbtn" />}
                  {mayPlayOn && <GlassButton focusKey="pb:playon" icon="tv" label="Play on…" title="Play on another of your devices" onEnter={playOnElsewhere} testId="player-play-on" className="pbtn" />}
                  {roomCtl?.bar}
                  {!tv && !touchApp && <GlassButton focusKey="pb:fs" icon="fullscreen" label="Full screen" title="Full screen (F)" onEnter={fullscreen} className="pbtn" />}
                </>}
                {compact && <OverflowMenu focusKey="pb:more" menuKey="pmore" items={moreItems} title={title} label="More playback actions" tip={false}
                  testId="player-more" menuTestId="player-more-menu" onOpenChange={setMoreOpen} />}
                {compact && roomCtl?.bar}
                </div>
              </div>
            ) : <>
              {/* Everywhere else, the TV player's layout: a row of round buttons above the right end of the
                  timeline, and one line under it with the transport, the elapsed time, the timeline and what is left. */}
              <div className="pbar-actions" data-testid="player-actions">
                {!touchOnly && <div className="pvol">
                  <GlassButton focusKey="pb:mute" icon={prefs.muted || prefs.volume === 0 ? 'mute' : 'volume'} pressed={prefs.muted} label={prefs.muted ? 'Unmute' : 'Mute'} title={`${prefs.muted ? 'Unmute' : 'Mute'} (M)`} onEnter={toggleMute} testId="player-mute" className="pbtn" />
                  <input type="range" className="pvol-slider" min={0} max={100} step={5} tabIndex={-1} aria-label="Volume" data-testid="player-volume"
                    value={prefs.muted ? 0 : Math.round(prefs.volume * 100)} onChange={(e) => changeVolume(Number(e.target.value) / 100)}
                    style={{ '--pvol': `${prefs.muted ? 0 : Math.round(prefs.volume * 100)}%` } as CSSProperties}
                    // The arrows are seek and volume keys, not this slider's: give the keyboard back once the mouse lets go.
                    onPointerUp={(e) => e.currentTarget.blur()} />
                </div>}
                {episodic && <GlassButton focusKey="pb:prev" icon="prev" label="Previous episode" disabled={!prevEp} onEnter={goPrevious} testId="player-prev" className="pbtn pbtn-ep" />}
                {episodic && <GlassButton focusKey="pb:next" icon="next" label="Next episode" disabled={!nextEp} onEnter={() => goNext('manual')} testId="player-next" className="pbtn pbtn-ep" />}
                <GlassButton focusKey="pb:subs" icon="cc" pressed={tr.subs.some((t) => t.active)} label="Audio and subtitles" title={`Audio and subtitles · ${audioValue} · Subtitles ${subsValue.toLowerCase() === 'off' ? 'off' : subsValue} (A, C)`} onEnter={() => openMenu('tracks')} testId="player-subs-btn" className="pbtn" />
                <GlassButton focusKey="pb:menu" icon="gear" label="Settings" title="Settings (S)" onEnter={() => openMenu('settings')} testId="player-menu-btn" className="pbtn" />
                {zappable && <GlassButton focusKey="pb:list" icon="episodes" label="Channels" title="Channels (OK)" onEnter={() => setOverlay('list')} testId="player-list-btn" className="pbtn" />}
                {!compact && <>
                  {mayTogether && <GlassButton focusKey="pb:together" icon="people" disabled={startingRoom} label="Watch together" onEnter={() => void startTogether()} testId="player-together-btn" className="pbtn" />}
                  {mayPlayOn && <GlassButton focusKey="pb:playon" icon="tv" label="Play on…" title="Play on another of your devices" onEnter={playOnElsewhere} testId="player-play-on" className="pbtn" />}
                  {roomCtl?.bar}
                  {!tv && !touchApp && <GlassButton focusKey="pb:fs" icon="fullscreen" label="Full screen" title="Full screen (F)" onEnter={fullscreen} className="pbtn" />}
                </>}
                {compact && <OverflowMenu focusKey="pb:more" menuKey="pmore" items={moreItems} title={title} label="More playback actions" tip={false}
                  testId="player-more" menuTestId="player-more-menu" onOpenChange={setMoreOpen} />}
                {compact && roomCtl?.bar}
              </div>
              <div className="pbar-line">
                <div className="pbar-transport">
                {!live && <HoldSkip focusKey="pb:back10" disabled={!canSeek} icon="back10" label="Back 10 seconds" title="Back 10 seconds (←, hold to go faster)" onStep={(held) => seek.step(-1, { held })} />}
                {zappable && <GlassButton focusKey="pb:ch-" icon="chevD" label="Channel down" title="Channel down (↓)" onEnter={() => zap(-1)} className="pbtn" />}
                <GlassButton focusKey="pb:play" icon={paused ? 'play' : 'pause'} label={paused ? 'Play' : 'Pause'} title={`${paused ? 'Play' : 'Pause'} (Space)`} onEnter={playFromBar} testId="player-play" className="pbtn pbtn-play" />
                {zappable && <GlassButton focusKey="pb:ch+" icon="up" label="Channel up" title="Channel up (↑)" onEnter={() => zap(1)} className="pbtn" />}
                {!live && <HoldSkip focusKey="pb:fwd30" disabled={!canSeek} icon="fwd30" label="Forward 30 seconds" title="Forward 30 seconds (Shift+→, hold to go faster)" onStep={(held) => seek.step(1, { stepS: 30, held })} />}
                </div>
                {live && <span className="plive" data-behind={pb.timeshifted || undefined} data-testid="player-live">{pb.timeshifted ? 'Behind live' : 'Live'}</span>}
                {!live && <>
              <span className="ptime-el" data-testid="player-elapsed">{fmtDuration(position)}</span>
              <Scrubber position={position} duration={duration} loaded={loaded} target={seek.pending?.target ?? null} hint={hint}
                busy={seek.heading !== null} disabled={!canSeek} onSeek={seek.seekNow} onStep={(dir) => seek.step(dir)}
                onEnter={() => { if (seek.hasPending()) seek.commit(); else playFromBar() }} marks={marks} preview={preview} onDown={() => void setFocus('pb:play')} />
              <span role="button" tabIndex={-1} className="ptime" data-testid="player-time" onClick={() => setPrefs({ remaining: !prefs.remaining })}
                aria-label={`${fmtDuration(position)} of ${fmtDuration(duration)}. Select to show ${prefs.remaining ? 'the length' : 'the time remaining'}.`}
                title={prefs.remaining ? 'Show the length' : 'Show the time remaining'}>
                {prefs.remaining ? `−${fmtDuration(Math.max(0, duration - position))}` : fmtDuration(duration)}
              </span>
                </>}
              </div>
            </>}
            {(pb.bufferWindow || pb.bufferIssue || zappable) && (
              <div className="pbar-extra">
                {pb.bufferIssue && <span role="status">{pb.bufferIssue}</span>}
                {zappable && !live && !pb.bufferWindow && <RewindControls key={id} id={id} archived={!live} onSeek={(at) => {
                  const next = new URLSearchParams(sp); next.delete("catchup");
                  if (at) next.set("rewind", at); else next.delete("rewind");
                  replacePlay(`/play/${encodeURIComponent(id)}?${next}`);
                }} />}
              </div>
            )}
          </FocusGroup>
          {padRecent && showChrome && <PadHintRow hints={padHints({ live, zappable, room: !!room, canSeek, paused })} />}
        </div>
      </div>
      <ChannelAudioPrompt audio={audio} onCancel={cancelPending} onChoose={(option, explicit) => {
        const next = new URLSearchParams(sp)
        next.set('variant', option.variant_id)
        if (explicit) next.set('audio_choice', grantAudioConsent(id, option.variant_id, { sourceId, catchupProgrammeId: catchup, rewindAt }))
        else next.delete('audio_choice')
        replacePlay(`/play/${encodeURIComponent(id)}?${next}`)
      }} />

      {/* channel OSD */}
      {live && (
        <div className="osd" data-show={(osd || ui) && !(pb.bufferWindow && showChrome)} data-testid="osd">
          <div className="flex items-center gap-4">
            <span className="osd-num">{channel?.number ?? ''}</span>
            <div className="min-w-0 flex-1">
              <div className="heading truncate">{channel?.name ?? title}</div>
              <div className="truncate">{channel?.now ? `${channel.now.title}  ${fmtTime(channel.now.start)} to ${fmtTime(channel.now.stop)}` : 'No programme data'}</div>
              {channel?.next && <div className="label truncate" style={{ color: 'rgba(255,255,255,.7)' }}>Next · {channel.next.title} at {fmtTime(channel.next.start)}</div>}
              {!showChrome && !room && !padRecent && <div className="label truncate" style={{ color: 'rgba(255,255,255,.7)' }}>▲▼ change channel · ◀ ▶ show controls · OK channel list</div>}
              {!showChrome && padRecent && <PadHintRow hints={padHints({ live, zappable, room: !!room, canSeek, paused })} />}
            </div>
          </div>
          {channel?.now && <ProgressBar label={`Programme progress · ${channel.now.title}`} pct={pct} />}
        </div>
      )}

      {/* audio / subtitles / settings menu: one panel, opened on the part its button named */}
      {overlay === 'menu' && (() => {
        const shows = (section: MenuSection) => menuSection === 'all' || menuSection === section || (menuSection === 'tracks' && (section === 'audio' || section === 'subs'))
        // Focus starts on the first choice of whichever part is showing.
        let given = false
        const first = (key: string) => { if (given) return key; given = true; return 'pm:first' }
        return (
          <div className="scrim pm-scrim" onMouseDown={(e) => e.target === e.currentTarget && closeOverlay()}>
            <FocusGroup focusKey="pm" boundary className="pm-drawer" role="dialog" label={MENU_TITLE[menuSection]} data-testid="player-menu" data={{ section: menuSection }}>
              <header className="pm-header"><h2>{MENU_TITLE[menuSection]}</h2>
                <Focusable focusKey="pm:close" className="pm-close" label="Close" onEnter={closeOverlay}><Icon name="x" size={20} /></Focusable>
              </header>
              <div className="pm-body">
              {shows('audio') && (
                <MenuSection title="Audio">
                  {pb.audioBlocked && <p role="alert" data-testid="runtime-audio-blocked">Playback paused: the selected audio language is unknown or does not match your preferences. Choose an audio track, or explicitly continue with the current audio.</p>}
                  {pb.audioBlocked && <Button focusKey="pm:consent" onEnter={pb.consentToCurrentAudio}>Continue with current audio</Button>}
                  {fileTracks.length > 0 ? fileTracks.map((t) => (
                    <Chip key={t.index} focusKey={first(`pm:f${t.index}`)} pressed={t.index === desc?.audio_track} onEnter={() => { if (t.index !== desc?.audio_track) { seek.setHeading(position); pb.selectAudioTrack(t.index) } closeOverlay() }}>{trackLabel(t)}</Chip>
                  )) : tr.audio.length === 0 ? <span className="muted label pmenu-note">Audio track language is not exposed by this player.</span> : tr.audio.map((t) => (
                    <Chip key={t.id} focusKey={first(`pm:a${t.id}`)} pressed={t.active} onEnter={() => pb.setAudio(t.id)}>{t.label}{!t.language || t.language === 'und' ? ' · language unknown' : ` · ${t.language}`}</Chip>
                  ))}
                </MenuSection>
              )}
              {shows('subs') && (
                <MenuSection title="Subtitles">
                  <Chip focusKey={first('pm:s-off')} pressed={!tr.subs.some((t) => t.active)} onEnter={() => chooseSubtitle(-1)}>Off</Chip>
                  {tr.subs.map((t) => <Chip key={t.id} focusKey={`pm:s${t.id}`} pressed={t.active} onEnter={() => chooseSubtitle(t.id, t.label)}>{t.label}</Chip>)}
                  {tr.subs.length === 0 && <span className="muted label pmenu-note">No subtitle tracks in this stream.</span>}
                </MenuSection>
              )}
              {shows('settings') && <>
                <div className="pm-settings">
                  {!live && !room && <PlayerSettingPicker id="speed" title="Speed" value={prefs.speed}
                    choices={SPEEDS.map(value => ({ value, label: speedLabel(value) }))} open={openSetting} onOpen={setOpenSetting} onChange={changeSpeed} />}
                  {qualities.length > 1 && <PlayerSettingPicker id="quality" title="Quality" value={chosenQuality(qualities, quality)}
                    choices={qualities.map(q => ({ value: q.height, label: q.label, detail: q.rate }))} open={openSetting} onOpen={setOpenSetting}
                    onChange={chooseQuality} note={dataSaver ? 'Your browser asks to save data. This quality is saved separately.' : undefined} />}
                  <PlayerSettingPicker id="aspect" title="Aspect ratio" value={aspect} choices={ASPECTS.map(a => ({ value: a.id, label: a.label }))}
                    open={openSetting} onOpen={setOpenSetting} onChange={setAspect} />
                  {!tv && <Focusable focusKey="pm:canvas" className="pm-row" role="switch" aria={{ checked: canvas }} label="Canvas streaming"
                    onEnter={() => setCanvas(!canvas)}>
                    <span>Canvas streaming</span><span className="pm-value">{canvas ? 'On' : 'Off'}</span>
                    <span className="pm-switch" aria-hidden="true" />
                  </Focusable>}
                  <PlayerSettingPicker id="sleep" title="Sleep timer" value={sleepMinutes}
                    choices={SLEEP.map(value => ({ value, label: value ? `${value} min` : 'Off' }))} open={openSetting} onOpen={setOpenSetting}
                    onChange={m => { setSleep(m); if (m) toast(`Sleep timer set for ${m} minutes.`) }} />
                </div>
                <div className="pm-actions">
                  {mayTogether && <Focusable focusKey="pm:together" className="pm-action" disabled={startingRoom} onEnter={() => void startTogether()} data-testid="player-together">
                    <Icon name="people" size={18} />Watch together
                  </Focusable>}
                  {isRecording && <Focusable focusKey="pm:report" className="pm-action" onEnter={() => {
                    setReport({ id, position: Math.max(0, Math.round((offset + (videoRef.current?.currentTime ?? 0)) * 1000)), playing: videoRef.current?.paused === false })
                    pb.pause(); closeOverlay()
                  }}>Report a recording issue</Focusable>}
                  <Focusable focusKey="pm:info" className="pm-action" onEnter={() => { closeOverlay(); setInfo(true) }} data-testid="player-info-btn">
                    <Icon name="info" size={18} />Stream information
                  </Focusable>
                  {!tv && !touchApp && !desc?.canvas && <Focusable focusKey="pm:pip" className="pm-action" onEnter={() => { closeOverlay(); void pip() }} data-testid="player-pip">
                    <Icon name="pip" size={18} />Picture in picture
                  </Focusable>}
                  <Focusable focusKey="pm:keys" className="pm-action" onEnter={() => { closeOverlay(); setHelp(true) }} data-testid="player-keys-btn">
                    <Icon name="list" size={18} />{helpTitle()}
                  </Focusable>
                </div>
              </>}
              </div>
            </FocusGroup>
          </div>
        )
      })()}
      <ShortcutHelp open={help} live={live} onClose={() => setHelp(false)} />
      {report?.id === id && <RecordingIssueDialog id={id.slice(4)} positionMs={report.position} onClose={() => {
        setReport(null); if (report.playing) pb.resume(); void setFocus('pb:menu')
      }} />}
      {info && desc?.id === id && <InfoPanel info={desc.media_info} videoRef={videoRef} streamStartS={restartable ? offset : null} downloadKbps={pb.downloadKbps} onClose={() => setInfo(false)} />}

      {roomCtl?.layers}
      <ShareSheet room={together} onClose={() => setTogether(null)}
        onStart={() => together && navigate(`/room/${together.code}?start=1${live ? '' : `&at=${Math.floor(position * 1000)}`}`, { replace: true })} />

      {/* OK on live: mini channel list */}
      {overlay === 'list' && (
        <div className="scrim" style={{ justifyItems: 'start', alignItems: 'stretch', padding: 0, background: 'rgba(0,0,0,.35)' }} onMouseDown={(e) => e.target === e.currentTarget && closeOverlay()}>
          <FocusGroup focusKey="pl" boundary className="dialog player-list" role="dialog" label="Channels" data-testid="player-list" style={{ borderRadius: 0, width: 'min(26rem, 100%)', maxHeight: '100dvh', background: 'var(--t-surface)', color: 'var(--t-text)' }}>
            {/* On a phone the list is as wide as the screen: nothing of the player is left to tap, so it has a close button. */}
            <div className="player-list-head">
              <h2 className="title-xl">Channels</h2>
              {lockable && <Focusable focusKey="pl:close" className="pm-close" label="Close" onEnter={closeOverlay} data-testid="player-list-close"><Icon name="x" size={20} /></Focusable>}
            </div>
            <div className="flex flex-col gap-2">
              {list.map((c) => (
                <ChannelRow key={c.id} focusKey={c.id === id ? 'pl:current' : `pl::${c.id}`} channel={c} compact onEnter={() => { closeOverlay(); zapTo(c.id) }} />
              ))}
              {list.length === 0 && <p className="muted">No channel list loaded.</p>}
            </div>
          </FocusGroup>
        </div>
      )}
      </>}
    </div>
  )
}

const MENU_TITLE: Record<MenuSection, string> = { all: 'Playback', tracks: 'Audio & subtitles', audio: 'Audio', subs: 'Subtitles', settings: 'Settings' }

/** Where remote focus is in the control bar: on the scrubber, in the first row of buttons, in a row below it, or elsewhere. */
function barRow(): 'scrub' | 'first' | 'lower' | 'out' | 'line' | 'actions' {
  const focused = document.querySelector<HTMLElement>('.player-ui .bottom .fx[data-focused="true"]')
  if (!focused) return 'out'
  // Everywhere but a phone: the round buttons, and under them the line with the transport and the timeline.
  if (focused.closest('.pbar-actions')) return 'actions'
  if (focused.closest('.pbar-line')) return 'line'
  if (focused.closest('.scrub')) return 'scrub'
  const first = focused.closest('[data-testid="player-bar"]')?.querySelector<HTMLElement>('.fx')
  if (!first) return 'out'
  return focused.getBoundingClientRect().top < first.getBoundingClientRect().bottom - 4 ? 'first' : 'lower'
}

function isTyping(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false
  if (target instanceof HTMLTextAreaElement || target.isContentEditable) return true
  // A range or a checkbox is not a place to type.
  return target instanceof HTMLInputElement && !['range', 'checkbox', 'radio', 'button'].includes(target.type)
}

const BACK_TWICE_MS = 750
const BACK_KEYS = new Set(['Escape', 'BrowserBack', 'GoBack', 'XF86Back'])
const BACK_CODES = new Set([27, 10009, 461, 166]) // Esc, Tizen, webOS, Android
function isBackKey(e: KeyboardEvent): boolean {
  return BACK_KEYS.has(e.key) || BACK_CODES.has(e.keyCode)
}

function MenuSection({ title, children }: { title: string; children: React.ReactNode }) {
  return <section className="flex flex-col gap-2"><h3 className="label">{title}</h3><div className="flex gap-2 flex-wrap">{children}</div></section>
}

function HandoffFocus({ keyName = 'ho:open' }: { keyName?: string }) {
  useEffect(() => { const t = window.setTimeout(() => void setFocus(keyName), 50); return () => window.clearTimeout(t) }, [keyName])
  return null
}

/** The time of day and, for a title, when it ends at the speed it is playing: the top right of the player, as on the TV. */
function PlayerClock({ endsInS }: { endsInS: number | null }) {
  const now = useNow(15_000)
  return (
    <div className="pclock" data-testid="player-clock">
      <b>{fmtTime(now)}</b>
      {endsInS !== null && <span data-testid="player-ends">Ends at {fmtTime(now + endsInS * 1000)}</span>}
    </div>
  )
}
