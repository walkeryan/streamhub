import { useEffect, useRef } from 'react'
import type { IconName } from '../ds'
import { GlassButton } from './MiniBar'

/** A held skip button starts repeating after this long, then steps this often (the presses add up, as a held key's do). */
const HOLD_START_MS = 450
const HOLD_EVERY_MS = 160

/**
 * Skip back / skip forward in the transport row. A press is one step of the button's size; a finger or
 * a mouse held on it keeps stepping, faster the longer it is held (seekSteps.ts), exactly as a held arrow
 * key does. The steps add up to one seek, shown by the skip indicator in the middle of the picture.
 */
export function HoldSkip({ focusKey, icon, label, title, disabled, onStep, testId }: {
  focusKey: string; icon: IconName; label: string; title?: string; disabled?: boolean; testId?: string
  /** `held`: a repeat while the button is held. */
  onStep: (held: boolean) => void
}) {
  const timer = useRef(0)
  // A hold has stepped already: the click that ends it (which may come after the finger has left) is not another press.
  const repeated = useRef(false)
  const heldUntil = useRef(0)
  const stop = () => {
    window.clearTimeout(timer.current); window.clearInterval(timer.current); timer.current = 0
    if (repeated.current) { repeated.current = false; heldUntil.current = performance.now() }
  }
  useEffect(() => stop, [])
  return (
    <span className="pbtn-hold"
      onPointerDown={(e) => {
        if (disabled || (e.pointerType === 'mouse' && e.button !== 0)) return
        repeated.current = false
        stop()
        timer.current = window.setTimeout(() => {
          repeated.current = true
          onStep(true)
          timer.current = window.setInterval(() => onStep(true), HOLD_EVERY_MS)
        }, HOLD_START_MS)
      }}
      onPointerUp={stop} onPointerCancel={stop} onPointerLeave={stop}
      // A long press on a phone would open the page's context menu over the player.
      onContextMenu={(e) => e.preventDefault()}>
      <GlassButton focusKey={focusKey} icon={icon} label={label} title={title} disabled={disabled} testId={testId} className="pbtn"
        onEnter={() => { if (repeated.current || performance.now() - heldUntil.current < 500) return; onStep(false) }} />
    </span>
  )
}

/**
 * The skip indicator: a circular arrow that turns once per press (forward clockwise, back the other
 * way) with the run's total under it, "+30 s" or "−1:30" (the native TV player's indicator). It sits on
 * the side the skip goes to and stays while the presses add up.
 */
export function SeekIndicator({ side, hint }: { side: 'left' | 'right'; hint: string }) {
  return (
    <div className="seek-hint" data-side={side} role="status" data-testid="seek-hint">
      {/* Keyed by the total, so each press starts the turn again. */}
      <span className="seek-ring" key={hint} aria-hidden="true">
        <svg viewBox="0 0 48 48" width="48" height="48">
          <path d="M24 8a16 16 0 1 0 13.86 8" fill="none" stroke="currentColor" strokeWidth="3.6" strokeLinecap="round" />
          <path d="M24 2.5 31 8l-7 5.5z" fill="currentColor" />
        </svg>
      </span>
      <b>{hint}</b>
    </div>
  )
}
