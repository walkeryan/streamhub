import { doesFocusableExist, getCurrentFocusKey, setFocus } from './spatial'

/*
 * A remote has no pointer: with no control under focus the arrows have nothing to move from, and the
 * screen cannot be used until Back leaves it. Every screen puts focus somewhere when it opens; this is
 * the net under them for what they miss (a list rebuilt under the cursor, the TV's player closing over
 * a page that changed meanwhile). It runs only inside the TV app, where the remote is the only input.
 */
const TICK_MS = 400
// Focus may be nowhere for a moment while a screen loads: only a gap this long is put right.
const MISSING_TICKS = 3
const TRIES = 12

const leaf = (): HTMLElement | null => document.querySelector<HTMLElement>('.fx[data-focused="true"], [data-text-entry][data-focused="true"]')

/** Puts focus back: on the control that had it when that is still there, else on the first one of the open dialog or the screen. */
export async function restoreFocus(last: string | null): Promise<void> {
  if (last && doesFocusableExist(last)) { await setFocus(last); if (leaf()) return }
  const dialogs = document.querySelectorAll<HTMLElement>('.scrim, .chip-menu-scrim')
  const scope: ParentNode = dialogs[dialogs.length - 1] ?? document
  const all = [...scope.querySelectorAll<HTMLElement>('.fx[data-focus-key]:not([aria-disabled="true"])')].filter((el) => el.offsetParent !== null)
  // The screen's own controls before the bar's: the viewer was in the screen.
  const order = [...all.filter((el) => !el.dataset.focusKey!.startsWith('rail:')), ...all.filter((el) => el.dataset.focusKey!.startsWith('rail:'))]
  for (const el of order.slice(0, TRIES)) {
    await setFocus(el.dataset.focusKey!)
    if (leaf()) return
  }
}

/** The control under focus is asked to take focus again: the page was behind the TV's player and may have lost the keys. */
export function reassertFocus(): void {
  const key = getCurrentFocusKey()
  if (key && doesFocusableExist(key)) void setFocus(key)
}

let started = false
export function guardFocus(): void {
  if (started) return
  started = true
  let last: string | null = null
  let missing = 0
  window.setInterval(() => {
    if (document.hidden) { missing = 0; return }
    if (leaf()) { last = getCurrentFocusKey() || last; missing = 0; return }
    if (++missing < MISSING_TICKS) return
    missing = 0
    void restoreFocus(last)
  }, TICK_MS)
}
