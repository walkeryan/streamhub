import { useEffect } from 'react'
import { queryClient } from './api/queryClient'
import { currentAccessToken } from './api/client'
import { hasAudioConsent } from './player/audioConsent'
import { useSession } from './store/session'
import { useUi } from './store/ui'
import { useDock } from './player/dock'
import { useVoice } from './lib/voiceSearch'
import { guardFocus, reassertFocus } from './nav/focusGuard'
import { bridgeOf, hostOf, IME_HIDDEN_EVENT, keepClearMessage, miniPlayerCommand, parseShellMessage, prepareMessage, shellViewport, titlePlay, TOUCH_SHELL_VIEWPORT, webPlayerMessage, type CssRect, type MiniPlayerCommandName, type ShellHost, type ShellPlay, type StreamHubTVBridge } from './shellProtocol'

/*
 * Shell mode: this web app inside the Android TV app (see shellProtocol.ts for the bridge). Every
 * function here first looks for the bridge; an ordinary browser has none and none of this runs.
 */

export const shellBridge = (): StreamHubTVBridge | null => (typeof window === 'undefined' ? null : bridgeOf(window))
export const inShell = (): boolean => shellBridge() !== null

let host: ShellHost | undefined
/** What the Android app runs on (null in a browser). Read once: it does not change while the page lives. */
export function shellHost(): ShellHost | null {
  const bridge = shellBridge()
  if (!bridge) return null
  if (host === undefined) { try { host = hostOf(bridge.capabilities()) } catch { host = 'tv' } }
  return host
}
/** Inside the app on a TV: the remote, the TV's own player, phone control as a receiver. */
export const inTvShell = (): boolean => shellHost() === 'tv'
/**
 * Inside the app on a phone or tablet: the touch layouts and the web player, as in the phone's browser,
 * while the app keeps the session, Back, voice search and the system bars (see shellProtocol.ts).
 */
export const inTouchShell = (): boolean => { const h = shellHost(); return h === 'phone' || h === 'tablet' }

/** On a phone or tablet: tells the app the web player went full screen or left it, started or stopped. */
export function reportWebPlayer(active: boolean, playing: boolean): void {
  const bridge = shellBridge()
  if (!bridge || !inTouchShell() || typeof bridge.message !== 'function') return
  try { bridge.message(webPlayerMessage(active, playing)) } catch { /* an older app: nothing to turn */ }
}

/** Asks the TV to play. True when the TV took it (its player opens over this page). */
export function handOff(play: ShellPlay): boolean {
  const bridge = shellBridge()
  if (!bridge || !inTvShell()) return false
  let taken: boolean
  try { taken = bridge.play(JSON.stringify(play)) === true } catch { taken = false }
  if (!taken) useUi.getState().toast('The TV could not start this.', 'error')
  return taken
}

/**
 * A player address (`/play/…`) in shell mode: handed to the TV instead of opening the web player.
 * True when it was taken care of (handed over, or refused with a message); false outside the shell.
 */
export function handOffUrl(to: string): boolean {
  if (!inTvShell()) return false
  const play = titlePlay(to, hasAudioConsent)
  if (!play) return false
  handOff(play)
  return true
}

/** How long a title must keep focus before the TV is asked to get ready for it (scrolling past a row asks nothing). */
export const PREPARE_AFTER_MS = 350
let prepareTimer: ReturnType<typeof setTimeout> | undefined

/**
 * Instant start: a title (a tile, the title page) that keeps focus for PREPARE_AFTER_MS is passed to
 * the TV's prepare(), so a press of Play has less to wait for. Only ever a hint: nothing plays, nothing
 * is counted. No-op outside the shell and on TVs without prepare().
 */
export function prepareNativePlayback(id: string, sourceId?: string | null): void {
  const bridge = shellBridge()
  if (!bridge || !inTvShell() || typeof bridge.prepare !== 'function') return
  const json = prepareMessage(id, sourceId)
  clearTimeout(prepareTimer)
  if (!json) return
  prepareTimer = setTimeout(() => { try { bridge.prepare?.(json) } catch { /* only a hint */ } }, PREPARE_AFTER_MS)
}

/** Drives the TV's player while it is in picture-in-picture (the mini player bar). False when the TV did not take it. */
/** Tell the TV what its picture-in-picture window should stay off (see keepClearMessage). */
export function sendKeepClear(rects: readonly CssRect[], viewportWidth: number): boolean {
  const bridge = shellBridge()
  if (!bridge || typeof bridge.message !== 'function') return false
  try { return bridge.message(keepClearMessage(rects, viewportWidth)) !== false } catch { return false }
}

export function sendMiniPlayerCommand(command: MiniPlayerCommandName, deltaMs?: number): boolean {
  const bridge = shellBridge()
  if (!bridge || typeof bridge.message !== 'function') return false
  try { return bridge.message(miniPlayerCommand(command, deltaMs)) !== false } catch { return false }
}

/** What Back does in the page, registered by nav/back.tsx (the same handling as Escape and Backspace). */
let back: (() => boolean) | null = null
export function setShellBack(handler: (() => boolean) | null): void { back = handler }

declare global {
  interface Window {
    streamhubShell?: {
      back: () => boolean; token: (id: string, rejected: string | null) => void; playbackEnded: () => void
      /** A TV → page message envelope (shellProtocol.ts parseShellMessage). True when it was understood. */
      message: (json: unknown) => boolean
    }
  }
}

/** Called once, before the app renders. Does nothing in an ordinary browser. */
/** Queries whose answers carry progress or watch state: read again after the TV's player closes. */
const WATCH_STATE_KEYS = new Set([
  'home', 'history', 'title', 'title-activity', 'playback-options', 'for-you', 'for-you-together',
  'favorites', 'watchlist', 'browse', 'browse-shelves', 'search', 'channels', 'live-entry', 'rewind',
])

export function installShell(): void {
  const bridge = shellBridge()
  if (!bridge) return
  const root = document.documentElement
  const tv = inTvShell()
  // A phone or tablet: the touch layouts (lib/layout.ts reads this) at the device's own width.
  root.dataset.shell = tv ? 'android-tv' : 'android-touch'
  if (!tv) root.dataset.shellHost = shellHost() ?? 'phone'
  // The layout a 1920×1080 desktop browser gets, whatever CSS width the TV's WebView reports.
  let meta = document.querySelector<HTMLMetaElement>('meta[name="viewport"]')
  if (!meta) { meta = document.createElement('meta'); meta.name = 'viewport'; document.head.appendChild(meta) }
  // The narrower of the two: a WebView that reports physical pixels for one of them still gets the right scale.
  const widths = [window.screen?.width, window.innerWidth].filter((w): w is number => typeof w === 'number' && w > 0)
  meta.content = tv ? shellViewport(widths.length ? Math.min(...widths) : 0) : TOUCH_SHELL_VIEWPORT

  window.streamhubShell = {
    // false only on the home screen with nothing to close: the TV then leaves the app.
    back: () => back?.() ?? false,
    token: (id, rejected) => {
      void currentAccessToken(typeof rejected === 'string' ? rejected : null).then((access) => {
        const profile = useSession.getState().profile
        bridge.deliverToken(String(id), JSON.stringify(access && profile ? { access, profile } : null))
      }, () => bridge.deliverToken(String(id), 'null'))
    },
    // The TV's player closed: what shows progress or watch state is read again (Continue Watching,
    // history, the title and its resume point, tiles' progress bars), not every query the app holds;
    // the screen stays, and the control under focus takes the keys again.
    // A mini player bar it had is gone with it.
    playbackEnded: () => {
      useDock.getState().setShell(null)
      void queryClient.invalidateQueries({ predicate: (query) => WATCH_STATE_KEYS.has(String(query.queryKey[0])) })
      reassertFocus()
    },
    message: (json) => {
      const m = parseShellMessage(json)
      if (!m) return false
      if (m.kind === 'mini_player') useDock.getState().setShell(m.state)
      // Voice search: the TV's recogniser (started from the page's microphone or the remote's search key).
      else if (m.kind === 'voice') useVoice.getState().receive(m)
      // The on-screen keyboard closed (Back on it, its Done key): the field being typed in stops editing.
      else if (m.kind === 'ime' && !m.visible) window.dispatchEvent(new Event(IME_HIDDEN_EVENT))
      return true
    },
  }

  // A remote always has a cursor (nav/focusGuard.ts); a finger does not need one.
  if (tv) guardFocus()

  // The TV signs in through its own pairing screen: a page with no session hands back to it.
  const signedOut = () => window.setTimeout(() => {
    if (!useSession.getState().profile) bridge.signedOut(useSession.getState().notice ?? '')
  }, 0)
  if (!useSession.getState().profile) signedOut()
  useSession.subscribe((next, previous) => { if (previous.profile && !next.profile) signedOut() })
}

/** Whether the TV itself is the phone-control receiver now (native browsing shows): this page's receiver stands down. */
export function nativeReceiverActive(): boolean {
  try { return shellBridge()?.castReceiverNative?.() === true } catch { return false }
}

/** Whether this TV app can open its own screens from here (openNativeScreen). */
export const tvAppScreens = (): boolean => typeof shellBridge()?.openNative === 'function'

/** Opens a screen of the TV app's own (TV settings, phone control); false on TV apps without it. */
export function openNativeScreen(kind: 'tv_settings' | 'phone_control'): boolean {
  try { return shellBridge()?.openNative?.(kind) === true } catch { return false }
}

/** Tells the TV this page must be in front of its native screens while `on` (and when that ends). */
export function useShellAttention(kind: 'gate', on: boolean): void {
  useEffect(() => {
    const b = shellBridge()
    if (!b?.attention) return
    try { b.attention(kind, on) } catch { /* an older TV app */ }
  }, [kind, on])
}
