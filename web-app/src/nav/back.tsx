import { dispatchCastPlay } from '../cast/controller'
import { useEffect, useRef } from 'react'
import { useSession } from '../store/session'
import { useLocation, useNavigate } from 'react-router'
import { doesFocusableExist, getCurrentFocusKey, PICKER_LAYER, setFocus } from './spatial'
import { handOffUrl, inShell, setShellBack } from '../shell'

/* ---------------- Back stack: Escape / Backspace / platform Back ---------------- */
type BackHandler = () => boolean | void
const stack: BackHandler[] = []

/** Register a handler for Back while mounted/active. Last registered wins. Return false to fall through. */
export function useBackHandler(handler: BackHandler, active = true): void {
  const ref = useRef(handler)
  ref.current = handler
  useEffect(() => {
    if (!active) return
    const h: BackHandler = () => ref.current()
    stack.push(h)
    return () => {
      const i = stack.lastIndexOf(h)
      if (i >= 0) stack.splice(i, 1)
    }
  }, [active])
}

export function runBack(): boolean {
  for (let i = stack.length - 1; i >= 0; i--) {
    const h = stack[i]
    if (h && h() !== false) return true
  }
  return false
}

const BACK_KEYS = new Set(['Escape', 'BrowserBack', 'GoBack', 'XF86Back'])
const BACK_CODES = new Set([27, 10009, 461, 166]) // Esc, Tizen, webOS, Android

export function useGlobalBack(): void {
  const navigate = useNavigate()
  const loc = useLocation()
  const atRoot = useRef(true)
  atRoot.current = loc.key === 'default'
  useEffect(() => {
    /** One press of Back. False only on the home screen with nothing to close. */
    const handle = (): boolean => {
      if (runBack()) return true
      // In the Android TV app the first entry of this page's history is the bottom: going back from it
      // would leave the app's page (an entry replaced at start has a key, so the key alone cannot say).
      const bottom = atRoot.current || (inShell() && !Number((window.history.state as { idx?: unknown } | null)?.idx))
      if (!bottom) navigate(-1)
      else if (location.pathname !== '/') navigate('/', { replace: true })
      else return false
      return true
    }
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement | null
      const typing = !!t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)
      const isBack = BACK_KEYS.has(e.key) || BACK_CODES.has(e.keyCode) || (e.key === 'Backspace' && !typing)
      if (!isBack) return
      if (e.defaultPrevented) return
      e.preventDefault()
      handle()
    }
    window.addEventListener('keydown', onKey)
    // The Android TV app's Back key asks the same question (window.streamhubShell.back()).
    setShellBack(handle)
    return () => { window.removeEventListener('keydown', onKey); setShellBack(null) }
  }, [navigate])
}

/* ---------------- Focus memory: Back restores the element that opened the screen ---------------- */
const memory = new Map<string, string>()
// Ephemeral navigation provenance, not a credential or a return URL. Reloads,
// profile/session changes and player replacements cannot reuse an entry.
const playbackEntries = new Map<number, {profile:string;generation:number;url:string;index:number}>()
let playbackEntrySequence = 0
export function hasPlaybackEntry(state: unknown, url: string): boolean {
  const token = state && typeof state === 'object' ? (state as {playbackEntry?:unknown}).playbackEntry : undefined
  const entry = typeof token === 'number' ? playbackEntries.get(token) : undefined
  const session = useSession.getState()
  return !!entry && entry.profile === session.profile?.id && entry.generation === session.generation && entry.url === url && window.history.state?.idx === entry.index + 1
}
useSession.subscribe((session, previous) => {
  if (session.profile?.id !== previous.profile?.id) memory.clear()
  if (session.profile?.id !== previous.profile?.id || session.generation !== previous.generation) playbackEntries.clear()
})

export function useGo() {
  const navigate = useNavigate()
  const loc = useLocation()
  // `state.from` records the screen that was left, so a screen can tell where Back would take it (see Title).
  return (to: string, opts?: { replace?: boolean; state?: Record<string, unknown> }) => {
    // Inside the Android TV app its own player plays: this screen stays as it is, focus included.
    if (dispatchCastPlay(to)) return
    if (to.startsWith('/play/') && handOffUrl(to)) return
    // Leaving by the left rail's menu: Back returns to the screen's own focus, not to the rail (focus there
    // would open the menu again over the screen).
    const from = getCurrentFocusKey()
    if (from?.startsWith('rail:') || from === 'RAIL') memory.delete(loc.key)
    else memory.set(loc.key, from)
    const session = useSession.getState()
    const index = window.history.state?.idx
    if (to.startsWith('/play/') && !loc.pathname.startsWith('/play/') && !opts?.replace && session.profile && Number.isInteger(index)) {
      const token = ++playbackEntrySequence
      playbackEntries.set(token, {profile:session.profile.id,generation:session.generation,url:to,index})
      if (playbackEntries.size > 100) playbackEntries.delete(playbackEntries.keys().next().value!)
      navigate(to, {...opts,state:{from:loc.pathname + loc.search,...opts?.state,playbackEntry:token}})
    } else navigate(to, {...opts,state:{from:loc.pathname + loc.search,...opts?.state}})
  }
}

/** Call once per screen. When `ready`, restores remembered focus for this history entry, else focuses `fallback`. */
export function useRestoreFocus(ready: boolean, fallback: string): void {
  const loc = useLocation()
  const done = useRef<string | null>(null)
  useEffect(() => {
    if (!ready || done.current === loc.key) return
    const id = window.setTimeout(() => {
      done.current = loc.key
      const saved = memory.get(loc.key)
      // "Who's watching?" covers the screen (the TV's menu opens it by a route, which is a new entry here):
      // the screen behind it leaves the cursor on the picker.
      if (document.querySelector(PICKER_LAYER)) return
      // The viewer got ahead of the screen while it was loading: a field already tapped keeps the caret,
      // a text field the remote is on keeps focus (on the TV it has no caret until OK), an open dialog keeps
      // focus inside it.
      const active = document.activeElement
      const onField = !!document.querySelector('[data-text-entry][data-focused="true"]')
      if (!saved && (active instanceof HTMLInputElement || active instanceof HTMLTextAreaElement || onField || document.querySelector('.scrim, .chip-menu-scrim'))) return
      const target = saved && doesFocusableExist(saved) ? saved : fallback
      void setFocus(target)
    }, 30)
    return () => window.clearTimeout(id)
  }, [ready, loc.key, fallback])
}

/** Remember the focused element before opening an overlay and put focus back when it closes. */
export function useOverlayFocus(open: boolean, firstKey: string): void {
  useEffect(() => {
    if (!open) return
    // Loading or toggling an item can change firstKey while the same menu is open.
    const opener = getCurrentFocusKey()
    return () => {
      // Cleanup runs after the closing render. Restore now: a delayed restore
      // can steal focus from the user's next D-pad action after dismissal.
      if (opener && doesFocusableExist(opener)) void setFocus(opener)
    }
  }, [open])
  useEffect(() => {
    if (!open) return
    const id = window.setTimeout(() => void setFocus(firstKey), 20)
    return () => window.clearTimeout(id)
  }, [open, firstKey])
}
