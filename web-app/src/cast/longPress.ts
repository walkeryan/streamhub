import { useEffect, useRef, type KeyboardEvent, type MouseEvent, type PointerEvent } from 'react'
import { HOLD_MS, swallowEnterUntilRelease } from '../nav/hold'

/** A finger or a mouse button held this long is a long press. */
export const LONG_PRESS_MS = 450
/** A finger that moves this far is scrolling, not holding. */
const SLOP_PX = 10

export interface LongPressProps {
  onPointerDown?: (e: PointerEvent<HTMLElement>) => void
  onPointerMove?: (e: PointerEvent<HTMLElement>) => void
  onPointerUp?: () => void
  onPointerCancel?: () => void
  onPointerLeave?: () => void
  onClickCapture?: (e: MouseEvent<HTMLElement>) => void
  onContextMenu?: (e: MouseEvent<HTMLElement>) => void
  onKeyDownCapture?: (e: KeyboardEvent<HTMLElement>) => void
  onKeyUpCapture?: (e: KeyboardEvent<HTMLElement>) => void
  onBlurCapture?: () => void
}

/**
 * Handlers for an element wrapping one control (a Play button): a plain press still activates the
 * control exactly as before, and a long press calls `onLong` instead. A long press is a finger or a
 * mouse button held LONG_PRESS_MS, OK / Enter / a controller's A held as long as a card's hold (nav/hold.ts),
 * a right click, or the Menu key. The click that follows a held finger or button is swallowed.
 *
 * OK is acted on when it comes up, as on a card (components/CardActions.tsx), so a hold can be told from a
 * press. Pass null to leave the control alone: no handler at all is attached then (inside the TV app, which
 * keeps its own hold behaviour).
 */
export function useLongPress(onLong: (() => void) | null): LongPressProps {
  const long = useRef(onLong)
  long.current = onLong
  const press = useRef<{ timer: number; x: number; y: number } | null>(null)
  const key = useRef<number | null>(null)
  const held = useRef(false)
  const lift = () => {
    if (press.current) window.clearTimeout(press.current.timer)
    press.current = null
  }
  const cancelKey = () => {
    if (key.current !== null) window.clearTimeout(key.current)
    key.current = null
  }
  useEffect(() => () => { lift(); cancelKey() }, [])
  if (!onLong) return {}
  const fire = () => long.current?.()
  const control = (target: EventTarget) => (target as HTMLElement).closest<HTMLElement>('[data-focus-key]')
  const plain = (e: { altKey: boolean; ctrlKey: boolean; metaKey: boolean; shiftKey: boolean }) => !e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey
  return {
    onPointerDown: (e) => {
      held.current = false
      if (e.pointerType === 'mouse' && e.button !== 0) return
      lift()
      const timer = window.setTimeout(() => { press.current = null; held.current = true; fire() }, LONG_PRESS_MS)
      press.current = { timer, x: e.clientX, y: e.clientY }
    },
    onPointerMove: (e) => {
      if (press.current && Math.hypot(e.clientX - press.current.x, e.clientY - press.current.y) > SLOP_PX) lift()
    },
    onPointerUp: lift,
    onPointerCancel: lift,
    onPointerLeave: lift,
    onClickCapture: (e) => {
      if (!held.current) return
      held.current = false
      e.preventDefault()
      e.stopPropagation()
    },
    // A right click, or a touch browser's own long-press menu: this menu instead of the browser's.
    onContextMenu: (e) => {
      e.preventDefault()
      if (held.current) return  // the held finger or button already opened it
      if (press.current) { lift(); held.current = true }  // the browser's menu came first: its click is not a tap either
      fire()
    },
    onKeyDownCapture: (e) => {
      if (!control(e.target)) return
      if (e.key === 'ContextMenu' || (e.key === 'F10' && e.shiftKey)) {
        e.preventDefault()
        e.stopPropagation()
        fire()
        return
      }
      if (e.key !== 'Enter' || !plain(e)) return
      // Kept from the spatial navigation, which would activate the control on the way down.
      e.preventDefault()
      e.stopPropagation()
      if (e.repeat || key.current !== null) return
      key.current = window.setTimeout(() => {
        key.current = null
        swallowEnterUntilRelease()
        fire()
      }, HOLD_MS)
    },
    onKeyUpCapture: (e) => {
      // Only a press that began here activates it: an OK that came down on another screen does not.
      if (e.key !== 'Enter' || key.current === null) return
      cancelKey()
      e.stopPropagation()
      control(e.target)?.click()
    },
    onBlurCapture: cancelKey,
  }
}
