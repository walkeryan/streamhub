import { create } from 'zustand'
import { useSession } from '../store/session'
import { guessDevice } from './deviceName'

/**
 * This browser as a receiver, per profile and kept on this device only: whether the account's other
 * devices may play here, whether each one asks first, and the name they see it by.
 */
export interface ReceiverPrefs {
  /** Advertise while the app is open here (default on). */
  enabled: boolean
  /** Ask before another device starts playback here (default off: the same account starts it directly). */
  ask: boolean
  /** Empty: the name guessed from the browser ("Xbox", "Ryan's iPhone"). */
  name: string
}
const DEFAULTS: ReceiverPrefs = { enabled: true, ask: false, name: '' }
const key = (profile: string) => 'sh.cast.web:' + profile

function load(profile: string | undefined): ReceiverPrefs {
  if (!profile) return DEFAULTS
  try {
    const raw = JSON.parse(localStorage.getItem(key(profile)) ?? 'null') as Partial<ReceiverPrefs> | null
    return { ...DEFAULTS, ...(raw && typeof raw === 'object' ? raw : {}) }
  } catch { return DEFAULTS }
}

interface Store { profile: string | undefined; prefs: ReceiverPrefs; set: (change: Partial<ReceiverPrefs>) => void }
export const useReceiverPrefs = create<Store>((set, get) => ({
  profile: useSession.getState().profile?.id,
  prefs: load(useSession.getState().profile?.id),
  set: (change) => {
    const { profile, prefs } = get()
    const next = { ...prefs, ...change, name: (change.name ?? prefs.name).slice(0, 64) }
    if (profile) { try { localStorage.setItem(key(profile), JSON.stringify(next)) } catch { /* Storage is optional. */ } }
    set({ prefs: next })
  },
}))
useSession.subscribe((next, prev) => {
  if (next.profile?.id !== prev.profile?.id) useReceiverPrefs.setState({ profile: next.profile?.id, prefs: load(next.profile?.id) })
})

/** The name this browser is shown by on the account's other devices. */
export function receiverName(guessed?: string): string {
  const custom = useReceiverPrefs.getState().prefs.name.trim()
  if (custom) return custom
  return guessed ?? guessDevice(navigator.userAgent, useSession.getState().profile?.name, navigator.maxTouchPoints).name
}
