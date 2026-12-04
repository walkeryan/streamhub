import type { ReactNode, Ref } from 'react'
import { Focusable, type FocusableHandle } from '../nav/Focusable'
import { cn } from '../lib/util'
import { Icon, type IconName } from './icons'
import './circleAction.css'

/**
 * A round action that opens into a pill with its words while it has focus (the remote, a keyboard, the
 * pointer): the title page's secondary actions. Unfocused it is a disc of the page's own colour, lightened;
 * focused it is white with dark ink, and the label slides out beside the icon. The row around it reflows as
 * it widens, so neighbours glide aside. `label` is also what assistive tech reads.
 *
 * `pill` keeps the words showing all the time (the Resume/Play button); `lead` replaces the icon with any
 * mark (a progress ring). Phones never widen: the words would push the row off the screen.
 */
export function CircleAction(p: {
  focusKey: string; icon?: IconName; lead?: ReactNode; label: string; text?: string; onEnter: () => void
  pressed?: boolean; fillWhenPressed?: boolean; disabled?: boolean; testId?: string; className?: string
  pill?: boolean; expanded?: boolean; popup?: 'menu' | 'dialog'; buttonRef?: Ref<FocusableHandle>
}) {
  return (
    <Focusable ref={p.buttonRef} focusKey={p.focusKey} onEnter={p.onEnter} disabled={p.disabled} label={p.label} aria-pressed={p.pressed}
      data-testid={p.testId} className={cn('ds-circle', p.pill && 'ds-circle-pill', p.className)}
      aria={p.expanded === undefined ? undefined : { haspopup: p.popup ?? 'dialog', expanded: p.expanded }}>
      <span className="ds-circle-icon" aria-hidden="true">{p.lead ?? (p.icon && <Icon name={p.icon} filled={p.fillWhenPressed && p.pressed ? true : undefined} />)}</span>
      <span className="ds-circle-label" aria-hidden="true"><span>{p.text ?? p.label}</span></span>
    </Focusable>
  )
}

/** A small ring that fills to `pct` (the Resume button's mark). */
export function ProgressRing({ pct }: { pct: number }) {
  const r = 9, c = 2 * Math.PI * r
  const done = Math.max(0.04, Math.min(1, pct / 100))
  return (
    <svg viewBox="0 0 24 24" className="ds-ring" aria-hidden="true">
      <circle cx="12" cy="12" r={r} fill="none" stroke="currentColor" strokeOpacity="0.28" strokeWidth="2.6" />
      <circle cx="12" cy="12" r={r} fill="none" stroke="currentColor" strokeWidth="2.6" strokeLinecap="round"
        strokeDasharray={`${c * done} ${c}`} transform="rotate(-90 12 12)" />
    </svg>
  )
}
