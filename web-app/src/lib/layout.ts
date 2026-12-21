import { useSyncExternalStore } from 'react'

// Same breakpoints as base.css. Below PHONE the bottom bar replaces the left rail; from WIDE up the
// Live TV header has room beside it for the guide's programme details.
const PHONE = '(max-width: 720px)'
const WIDE = '(min-width: 1100px)'
const watch = (media: string) => (notify: () => void) => {
  const query = window.matchMedia(media)
  query.addEventListener('change', notify)
  return () => query.removeEventListener('change', notify)
}
const watchPhone = watch(PHONE), watchWide = watch(WIDE)

/** Phone layout. Screens use it to leave out controls a phone has no room for, not merely hide them:
 *  a hidden control would still take remote focus. */
export const usePhone = (): boolean => useSyncExternalStore(watchPhone, () => window.matchMedia(PHONE).matches)

/** Wide layout: likewise, the details panel is left out below it, and a one-line summary takes its place. */
export const useWide = (): boolean => useSyncExternalStore(watchWide, () => window.matchMedia(WIDE).matches)

/* ------------------------------------------------------------------------------------------------------
 * Which navigation the app wears, by input as well as size (html[data-layout], html[data-nav]):
 *  - phone:  up to 720 css px, whatever the input: the bar of five along the bottom (components/Rail.tsx).
 *  - tablet: wider, in a browser on a touch screen (a tablet, an unfolded foldable, a touch laptop): a
 *            labelled side navigation, kept open on a landscape screen of 1024 px and more ('side'), else a
 *            drawer behind a menu button that stays open until it is answered ('drawer'). ds/TouchNav.tsx.
 *  - tv:     everything else, and always inside the Android app on a TV: the slim rail that opens on focus
 *            (ds/NavRail.tsx), driven by a remote, a keyboard or a mouse. The same app on a phone or tablet
 *            (html[data-shell='android-touch'], shell.ts) is a touch screen like any other.
 * ---------------------------------------------------------------------------------------------------- */
export type Layout = 'phone' | 'tablet' | 'tv'
export type TouchNavMode = 'side' | 'drawer'
const TOUCH = '(any-pointer: coarse)'
const SIDE = '(min-width: 1024px) and (orientation: landscape)'
// A mouse or trackpad as the main pointer (a desktop or laptop browser).
const FINE = '(pointer: fine) and (hover: hover)'

const inTvApp = () => document.documentElement.dataset.shell === 'android-tv'
const inTouchApp = () => document.documentElement.dataset.shell === 'android-touch'
function layoutNow(): Layout {
  if (window.matchMedia(PHONE).matches) return 'phone'
  if (inTouchApp()) return 'tablet'
  return !inTvApp() && window.matchMedia(TOUCH).matches ? 'tablet' : 'tv'
}
const navNow = (): TouchNavMode => (window.matchMedia(SIDE).matches ? 'side' : 'drawer')
/** A mouse in a browser, never inside the TV app: the remote's layout is kept, its hover habits are not (pointerFine). */
const fineNow = (): boolean => !inTvApp() && !inTouchApp() && window.matchMedia(FINE).matches

const listeners = new Set<() => void>()
function apply() {
  const root = document.documentElement
  const layout = layoutNow()
  root.dataset.layout = layout
  if (layout === 'tablet') root.dataset.nav = navNow(); else delete root.dataset.nav
  if (fineNow()) root.dataset.pointer = 'fine'; else delete root.dataset.pointer
  for (const notify of listeners) notify()
}
let installed = false

/**
 * Called once at boot, after the TV app's shell has marked the page: keeps html[data-layout], html[data-nav],
 * html[data-pointer] and html[data-input] current. data-pointer='fine' is a browser whose main pointer is a mouse:
 * its rows show scrollbars and hovering moves neither focus nor rows (core.css, nav/Focusable.tsx). data-input
 * says what was used last ('touch', 'mouse' or 'keys'): a finger sees no remote focus ring on what it tapped
 * (core.css), a keyboard on the same tablet does.
 */
export function installLayout(): void {
  if (installed || typeof window === 'undefined') return
  installed = true
  apply()
  for (const media of [PHONE, TOUCH, SIDE, FINE]) window.matchMedia(media).addEventListener('change', apply)
  const root = document.documentElement
  const input = (value: string) => { if (root.dataset.input !== value) root.dataset.input = value }
  if (inTouchApp() || (!inTvApp() && window.matchMedia('(pointer: coarse)').matches)) input('touch')
  window.addEventListener('pointerdown', (e) => input(e.pointerType === 'mouse' ? 'mouse' : 'touch'), { capture: true, passive: true })
  window.addEventListener('keydown', (e) => { if (!['Shift', 'Control', 'Alt', 'Meta', 'CapsLock'].includes(e.key)) input('keys') }, { capture: true, passive: true })
}

const subscribe = (notify: () => void) => { listeners.add(notify); return () => { listeners.delete(notify) } }
/** The navigation the app wears (see above). */
export const useLayout = (): Layout => useSyncExternalStore(subscribe, () => (installed ? (document.documentElement.dataset.layout as Layout) : layoutNow()))
/** A mouse in a browser (html[data-pointer='fine']): hovering a control does not move the remote's focus to it. */
export const pointerFine = (): boolean => (installed ? document.documentElement.dataset.pointer === 'fine' : typeof window !== 'undefined' && fineNow())
/** On a tablet: whether the side navigation stays open beside the page or opens as a drawer. */
export const useTouchNavMode = (): TouchNavMode => useSyncExternalStore(subscribe, () => (installed ? ((document.documentElement.dataset.nav as TouchNavMode | undefined) ?? 'drawer') : navNow()))
