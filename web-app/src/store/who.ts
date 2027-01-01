import { create } from 'zustand'
import { idleSessionId } from '../session/idleClock'
import { bridgeOf } from '../shellProtocol'
import { storedSession, useSession } from './session'

/*
 * Inside the Android app the page is loaded again for reasons nobody watching chose: "Switch Profile"
 * in the TV's own menu hands the page its new session that way, and a page that stopped answering is
 * started again. A page that forgot the answer then asked "Who's watching?" a second time, PIN and
 * all, straight after the person had chosen themselves on the TV.
 *
 * So inside the app the answer is kept for as long as the app's web view lives (sessionStorage), under
 * the device's session: the one thing that stays the same whoever the device is handed to. A start of
 * the app makes a new web view, and a device paired again has a new session: both ask.
 */
const KEY = 'sh.who.picked'
const inApp = (): boolean => typeof window !== 'undefined' && bridgeOf(window) !== null
const device = (): string | null => idleSessionId(useSession.getState().access ?? storedSession().access)

function remembered(): boolean {
  if (!inApp()) return false
  try {
    const sid = device()
    return sid !== null && sessionStorage.getItem(KEY) === sid
  } catch { return false }
}

function remember(picked: boolean): void {
  if (!inApp()) return
  try {
    const sid = picked ? device() : null
    if (sid) sessionStorage.setItem(KEY, sid)
    else sessionStorage.removeItem(KEY)
  } catch { /* storage is optional: this page load still knows */ }
}

/**
 * "Who's watching?" on a shared household device. `picked` is false when the page loads, so the
 * picker opens the app; it stays true across a switch. `open` is the picker asked for again from
 * the profile entry. Memory only in a browser: every start of the app asks. Inside the Android app
 * see above.
 */
export const useWho = create<{ picked: boolean; open: boolean; pick: () => void; reset: () => void; show: () => void; hide: () => void }>((set) => ({
  picked: remembered(),
  open: false,
  pick: () => { remember(true); set({ picked: true, open: false }) },
  /** Lock a shared device back to its mandatory picker without discarding its paired session. */
  reset: () => { remember(false); set({ picked: false, open: false }) },
  show: () => set({ open: true }),
  hide: () => set({ open: false }),
}))
