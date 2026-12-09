import { useEffect, useRef, type CSSProperties, type ReactNode, type Ref } from 'react'
import { Focusable, type FocusableHandle } from '../nav/Focusable'
import { cn } from '../lib/util'
import { Icon, type IconName } from './icons'
import './circleAction.css'

/**
 * A round action that opens into a pill with its words while it has focus (the remote, a keyboard, the
 * pointer): the title page's secondary actions. Unfocused it is a disc of the page's own colour, lightened;
 * focused it is white with dark ink, and the label slides out beside the icon while the actions after it
 * glide aside. `label` is also what assistive tech reads.
 *
 * Only transform and opacity move, so a TV's compositor does the work and nothing is laid out again: the
 * white pill is two caps and a middle that grows to the label's width (scaleX), the words fade in, and the row's later
 * actions slide by the label's width (put the actions in a `.ds-circle-row`). The label's width is
 * measured once, after the font is in.
 *
 * `pill` keeps the words showing all the time (the Resume/Play button), laid out as an ordinary pill; `lead`
 * replaces the icon with any mark (a progress ring). Phones never widen: the words would push the row off
 * the screen.
 */
/**
 * The labels' widths, read by one ResizeObserver for every disc on the page: it reports after layout, in one
 * batch, without forcing a layout of its own (reading offsetWidth while the page is being built did, once per
 * disc), and again when Inter arrives and the words change width.
 */
const labelWidths = new Map<Element, { current: number }>()
let observer: ResizeObserver | null = null
function labels(): ResizeObserver {
  return observer ??= new ResizeObserver((entries) => {
    for (const entry of entries) {
      const w = Math.ceil(entry.borderBoxSize?.[0]?.inlineSize ?? (entry.target as HTMLElement).offsetWidth)
      const ref = labelWidths.get(entry.target)
      if (!ref || ref.current === w) continue
      ref.current = w
      const host = entry.target.parentElement
      host?.style.setProperty('--lw', `${w}px`)
      // Measured while it already has focus (the page had only just appeared): the row slides aside now.
      if (host?.dataset.focused === 'true' && !host.classList.contains('ds-circle-pill')) host.parentElement?.style.setProperty('--shift', `${w}px`)
    }
  })
}

export function CircleAction(p: {
  focusKey: string; icon?: IconName; lead?: ReactNode; label: string; text?: string; onEnter: () => void
  pressed?: boolean; fillWhenPressed?: boolean; disabled?: boolean; testId?: string; className?: string
  pill?: boolean; expanded?: boolean; popup?: 'menu' | 'dialog'; buttonRef?: Ref<FocusableHandle>
}) {
  const words = p.text ?? p.label
  const labelRef = useRef<HTMLSpanElement>(null)
  const width = useRef(0)
  const host = useRef<FocusableHandle | null>(null)
  useEffect(() => {
    const el = labelRef.current
    if (p.pill || !el) return
    labelWidths.set(el, width)
    labels().observe(el)
    return () => { labels().unobserve(el); labelWidths.delete(el) }
  }, [p.pill])
  const setRef = (h: FocusableHandle | null) => {
    host.current = h
    if (typeof p.buttonRef === 'function') p.buttonRef(h)
    else if (p.buttonRef) (p.buttonRef as { current: FocusableHandle | null }).current = h
  }
  return (
    <Focusable ref={setRef} focusKey={p.focusKey} onEnter={p.onEnter} disabled={p.disabled} label={p.label} aria-pressed={p.pressed}
      data-testid={p.testId} className={cn('ds-circle', p.pill && 'ds-circle-pill', p.className)}
      // The row's later actions slide aside by this one's label (ds-circle-row reads --shift).
      onFocus={() => {
        if (p.pill) return
        const el = host.current?.el
        // Focus can come before the observer's first report (a page that has just appeared, focus put back
        // after a dialog): the label is read once here, or the pill would open over the actions after it.
        if (!width.current && labelRef.current) {
          width.current = Math.ceil(labelRef.current.offsetWidth)
          el?.style.setProperty('--lw', `${width.current}px`)
        }
        el?.parentElement?.style.setProperty('--shift', `${width.current}px`)
      }}
      aria={p.expanded === undefined ? undefined : { haspopup: p.popup ?? 'dialog', expanded: p.expanded }}>
      {!p.pill && <span className="ds-circle-fill" aria-hidden="true"><i /><i /><i /></span>}
      <span className="ds-circle-icon" aria-hidden="true">{p.lead ?? (p.icon && <Icon name={p.icon} filled={p.fillWhenPressed && p.pressed ? true : undefined} />)}</span>
      <span ref={labelRef} className="ds-circle-label" aria-hidden="true">{words}</span>
    </Focusable>
  )
}

/** A small ring that fills to `pct` (the Resume button's mark). */
export function ProgressRing({ pct, style }: { pct: number; style?: CSSProperties }) {
  const r = 9, c = 2 * Math.PI * r
  const done = Math.max(0.04, Math.min(1, pct / 100))
  return (
    <svg viewBox="0 0 24 24" className="ds-ring" aria-hidden="true" style={style}>
      <circle cx="12" cy="12" r={r} fill="none" stroke="currentColor" strokeOpacity="0.28" strokeWidth="2.6" />
      <circle cx="12" cy="12" r={r} fill="none" stroke="currentColor" strokeWidth="2.6" strokeLinecap="round"
        strokeDasharray={`${c * done} ${c}`} transform="rotate(-90 12 12)" />
    </svg>
  )
}
