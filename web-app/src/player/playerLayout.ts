import { useSyncExternalStore } from 'react'

/*
 * The player's own layout questions, beside lib/layout.ts (whose PHONE breakpoint it reuses):
 *
 * - compact: a phone, upright or on its side. The transport moves to the middle of the picture, as a
 *   phone player's does, and the seldom-used actions go behind ⋯. A phone on its side is wider than the
 *   phone breakpoint but too short for the desktop bar, so a short touch screen counts as well.
 * - touchOnly: nothing but a finger to point with. There is no volume control then: the device's own
 *   buttons are the volume, and a slider that only opens on hover would never open.
 */
const COMPACT = '(max-width: 720px), (max-height: 500px) and (pointer: coarse)'
const TOUCH_ONLY = '(pointer: coarse) and (hover: none)'

const subscribe = (media: string) => (notify: () => void) => {
  const query = window.matchMedia(media)
  query.addEventListener('change', notify)
  return () => query.removeEventListener('change', notify)
}
const watchCompact = subscribe(COMPACT), watchTouch = subscribe(TOUCH_ONLY)

export const usePlayerCompact = (): boolean => useSyncExternalStore(watchCompact, () => window.matchMedia(COMPACT).matches)
export const useTouchOnly = (): boolean => useSyncExternalStore(watchTouch, () => window.matchMedia(TOUCH_ONLY).matches)
