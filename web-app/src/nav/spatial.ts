import { init, setFocus, getCurrentFocusKey, doesFocusableExist } from '@noriginmedia/norigin-spatial-navigation-core'
import { watchHeldEnter } from './hold'

let started = false

function preserveBrowserHistoryShortcut(event: KeyboardEvent): void {
  if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
      (event.key === 'ArrowLeft' || event.key === 'ArrowRight')) {
    // Norigin's window listener treats modified arrows like D-pad input and
    // prevents their default action. Stop app handlers, but leave Chrome's
    // native Back/Forward action intact (including while an input is focused).
    event.stopImmediatePropagation()
  }
}

/** Leaf controls carry their focus key (see Focusable); a control inside a hidden parent has no box. */
function tabStops(): HTMLElement[] {
  // An open dialog, or a chip's open menu, keeps Tab to itself, the last one opened on top.
  const dialogs = document.querySelectorAll<HTMLElement>('[role="dialog"], [role="menu"]')
  const scope: ParentNode = dialogs.length ? dialogs[dialogs.length - 1]! : document
  const stops = [...scope.querySelectorAll<HTMLElement>('[data-focus-key]')]
    .filter((el) => el.getAttribute('aria-disabled') !== 'true' && el.getClientRects().length > 0)
  // A grid of cells (the guide) is one stop, or Tab would take hundreds of presses to cross it. Its cells
  // share a data-tab-group: the stop is the focused one, else the one marked data-tab-current, else the first.
  const rank = (el: HTMLElement) => (el.dataset.focused === 'true' ? 2 : el.dataset.tabCurrent === 'true' ? 1 : 0)
  const kept = new Map<string, HTMLElement>()
  for (const el of stops) {
    const group = el.dataset.tabGroup, held = group ? kept.get(group) : undefined
    if (group && (!held || rank(el) > rank(held))) kept.set(group, el)
  }
  return stops.filter((el) => !el.dataset.tabGroup || kept.get(el.dataset.tabGroup) === el)
}

/** The "Skip to content" link (App.tsx): the one stop before the app's own, where Tab enters the page. */
export const SKIP_LINK = 'skip-link'

/**
 * Tab and Shift+Tab walk the controls in page order. Every control is tabindex -1 so that the
 * remote's arrows, not the browser, decide where focus goes; without this a keyboard user
 * pressing Tab in a text box left the page instead of reaching the next box.
 *
 * In a browser, Tab past the last control and Shift+Tab before the first are left to the browser, so the
 * keys can leave the page for its address bar and come back in at the skip link. An open dialog keeps Tab
 * inside it, and inside the TV app (no address bar to reach) Tab goes round, as it always did.
 */
function tabThroughControls(event: KeyboardEvent): void {
  if (event.key !== 'Tab' || event.altKey || event.ctrlKey || event.metaKey) return
  const stops = tabStops()
  if (!stops.length) return
  const onSkipLink = document.activeElement instanceof HTMLElement && document.activeElement.id === SKIP_LINK
  const at = onSkipLink ? -1 : stops.findIndex((el) => el.dataset.focused === 'true' || el.contains(document.activeElement))
  const step = event.shiftKey ? -1 : 1
  const wraps = document.documentElement.dataset.shell === 'android-tv' || !!document.querySelector('[role="dialog"], [role="menu"]')
  // From the skip link backwards, or off either end: the browser's own Tab (the skip link, the address bar).
  if (!wraps && ((onSkipLink && step < 0) || (at === stops.length - 1 && step > 0) || (at === 0 && step < 0))) return
  const next = stops[at < 0 ? (step > 0 ? 0 : stops.length - 1) : (at + step + stops.length) % stops.length]!
  event.preventDefault()
  event.stopImmediatePropagation()
  setFocus(next.dataset.focusKey!)
}

export function startSpatialNavigation(): void {
  if (started) return
  started = true
  watchHeldEnter()
  window.addEventListener('keydown', preserveBrowserHistoryShortcut, true)
  window.addEventListener('keydown', tabThroughControls, true)
  window.addEventListener('keyup', preserveBrowserHistoryShortcut, true)
  init({
    shouldFocusDOMNode: true,
    domNodeFocusOptions: { preventScroll: true },
    throttle: 0,
    throttleKeypresses: false,
  })
}

/** "Who's watching?" (components/WhoIsWatching.tsx): it covers the whole screen, over whatever screen is open. */
export const PICKER_LAYER = '.who-screen'

export { setFocus, getCurrentFocusKey, doesFocusableExist }
export {
  pause as pauseNav, resume as resumeNav, navigateByDirection,
} from '@noriginmedia/norigin-spatial-navigation-core'
