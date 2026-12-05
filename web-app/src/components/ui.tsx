import { useEffect, useRef, useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useBackHandler, useOverlayFocus } from '../nav/back'
import { Icon } from './Icon'
import { Initials, SafeImg } from './SafeImg'
import { cn, reducedMotion } from '../lib/util'
import { useUi } from '../store/ui'
import type { SourceBadge, Tile } from '../api/types'

/**
 * A button with words. `primary` is the screen's one main action (the orange button); plain is a
 * secondary text button (glass); `ghost` is the quietest (Cancel, Close). `lg` is the hero/title size.
 * For an icon-only secondary action use the design system's GlassIconButton instead of `iconOnly`.
 */
export function Button(p: {
  focusKey?: string; icon?: string; children?: ReactNode; onEnter?: () => void; primary?: boolean; ghost?: boolean; danger?: boolean
  disabled?: boolean; pressed?: boolean; label?: string; className?: string; testId?: string; onFocus?: () => void; onBlur?: () => void
  iconOnly?: boolean; scroll?: boolean; title?: string; lg?: boolean
}) {
  return (
    <Focusable
      focusKey={p.focusKey}
      onEnter={p.onEnter}
      disabled={p.disabled}
      label={p.label}
      aria-pressed={p.pressed}
      data-testid={p.testId}
      scroll={p.scroll}
      title={p.title}
      onFocus={p.onFocus}
      onBlur={p.onBlur}
      className={cn('btn', p.primary && 'btn-primary', p.ghost && 'btn-ghost', p.danger && 'btn-danger', p.iconOnly && 'btn-icon', p.lg && 'btn-lg', p.className)}
    >
      {p.icon && <Icon name={p.icon} size={20} />}
      {p.children}
    </Focusable>
  )
}

export function Chip(p: { tab?: boolean; focusKey?: string; children: ReactNode; pressed?: boolean; onEnter: () => void; testId?: string; label?: string }) {
  return (
    <Focusable focusKey={p.focusKey} id={p.tab ? p.focusKey : undefined} role={p.tab ? 'tab' : 'button'}
      aria={p.tab ? { selected: !!p.pressed, controls: `${p.focusKey}:panel` } : undefined}
      onEnter={p.onEnter} aria-pressed={p.tab ? undefined : p.pressed} data-testid={p.testId} label={p.label} className="chip fx-flat">
      {p.children}
    </Focusable>
  )
}

/** Inactive tabs keep a named panel while only the active screen loads its contents. */
export function TabPanels({ tabs, active, className, children }: { tabs: string[]; active: string; className?: string; children: ReactNode }) {
  return <>{tabs.map(key => <div key={key} id={`${key}:panel`} role="tabpanel" aria-labelledby={key}
    hidden={key !== active} className={key === active ? className : undefined}>{key === active ? children : null}</div>)}</>
}

export function ProgressBar({ pct, label, className }: { pct: number; label: string; className?: string }) {
  const value = Math.min(100, Math.max(0, pct))
  return (
    <div className={cn('bar', className)} role="progressbar" aria-label={label} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(value)}>
      <i style={{ width: `${value}%` }} />
    </div>
  )
}

export function SourceChips({ sources, max = 2 }: { sources: SourceBadge[]; max?: number }) {
  const seen = new Set<string>()
  const uniq = sources.filter((s) => (seen.has(s.name) ? false : (seen.add(s.name), true)))
  const inApp = uniq.filter((s) => s.playable_in_app)
  const hand = uniq.filter((s) => !s.playable_in_app)
  const shown = [...inApp, ...hand].slice(0, max)
  return (
    <>
      {shown.map((s) => (
        <span key={s.source_id + s.name} className={cn('badge', s.playable_in_app && 'badge-play')}>
          {s.playable_in_app ? 'Available' : 'Open'} · {s.name}
        </span>
      ))}
    </>
  )
}

export function Meta({ items }: { items: Array<string | number | null | undefined | false> }) {
  const list = items.filter((x): x is string | number => x !== null && x !== undefined && x !== false && x !== '')
  return (
    <p className="muted flex flex-wrap items-center" style={{ gap: '0.25rem 0.875rem' }}>
      {list.map((x, i) => (
        <span key={i} style={i ? { paddingLeft: '0.875rem', borderLeft: '1px solid color-mix(in srgb, var(--t-text) 28%, transparent)' } : undefined}>{x}</span>
      ))}
    </p>
  )
}

export function Skeleton({ className, style }: { className?: string; style?: React.CSSProperties }) {
  return <div className={cn('skel', className)} style={style} aria-hidden="true" />
}

/** Nothing here (yet): a glass disc with an icon, the title, a hint, then the way forward (children: buttons). */
export function Empty({ title, hint, children, icon, compact }: { title: string; hint?: string; children?: ReactNode; icon?: string; compact?: boolean }) {
  return (
    <div className={cn('ds-empty', compact && 'ds-empty-compact')} role="status">
      {icon && <span className="ds-empty-icon" aria-hidden="true"><Icon name={icon} /></span>}
      <h2 className="title-xl">{title}</h2>
      {hint && <p className="muted max-w-prose">{hint}</p>}
      {children && <div className="ds-empty-actions">{children}</div>}
    </div>
  )
}

export function ErrorState({ error, onRetry, children }: { error: unknown; onRetry?: () => void; children?: ReactNode }) {
  const msg = error instanceof Error ? error.message : 'Something went wrong.'
  return (
    <div className="ds-empty" role="alert">
      <span className="ds-empty-icon ds-empty-icon-alert" aria-hidden="true"><Icon name="alert" /></span>
      <h2 className="title-xl">Could not load this screen</h2>
      <p className="muted">{msg}</p>
      <FocusGroup className="ds-empty-actions">
        {onRetry && <Button focusKey="retry" primary icon="refresh" onEnter={onRetry}>Try again</Button>}
        {children}
      </FocusGroup>
    </div>
  )
}

export function Attribution({ text = 'Availability data by JustWatch' }: { text?: string }) {
  return <p className="label" data-testid="justwatch-attribution">{text}</p>
}

let modalSeq = 0
/** Modal dialog: traps Back, restores focus to the opener on close. Children should contain Focusables.
 *  `sheet` rises from the bottom edge on a phone; `panel` does too, and docks to the right on wide screens. */
export function Modal(p: {
  open: boolean; onClose: () => void; title: string; children: ReactNode; firstFocusKey: string; wide?: boolean
  variant?: 'sheet' | 'panel'; testId?: string; className?: string
}) {
  const [id] = useState(() => `modal-${++modalSeq}`)
  useBackHandler(() => { p.onClose() }, p.open)
  useOverlayFocus(p.open, p.firstFocusKey)
  useEffect(() => {
    if (!p.open) return
    document.body.classList.add('no-scroll')
    return () => document.body.classList.remove('no-scroll')
  }, [p.open])
  if (!p.open) return null
  return createPortal(
    <div className={cn('scrim', p.variant && `scrim-${p.variant}`)} role="presentation" onMouseDown={(e) => e.target === e.currentTarget && p.onClose()}>
      <FocusGroup focusKey={id} boundary className={cn('dialog', p.variant && `dialog-${p.variant}`, p.className)} role="dialog" label={p.title} data-testid={p.testId}
        style={p.wide ? { width: 'min(46rem,100%)' } : undefined}>
        <h2 className="title-xl">{p.title}</h2>
        {p.children}
      </FocusGroup>
    </div>,
    document.body,
  )
}

export function Toasts() {
  const toasts = useUi((s) => s.toasts)
  return (
    <div className="toasts" aria-live="polite">
      {toasts.map((t) => (
        <div key={t.id} className="toast" data-tone={t.tone} role="status">
          <Icon name={t.tone === 'error' ? 'alert' : t.tone === 'success' ? 'check' : 'info'} size={18} className="toast-icon" />
          <span>{t.text}</span>
          {t.action && <Button ghost focusKey={'toast:action:' + t.id} onEnter={() => {
            useUi.getState().dismissToast(t.id)
            t.action?.onSelect()
          }}>{t.action.label}</Button>}
        </div>
      ))}
    </div>
  )
}

/** Resolves to the URL once it has loaded, or null when it is empty or fails (404, blocked, bad host). */
export function useLoadedImage(src: string | null | undefined, priority = false): { url: string | null; settled: boolean } {
  const [state, setState] = useState<{ src: string | null | undefined; ok: boolean | null }>({ src, ok: src ? null : false })
  useEffect(() => {
    if (!src) { setState({ src, ok: false }); return }
    let live = true
    setState({ src, ok: null })
    const img = new Image()
    img.onload = () => { if (live) setState({ src, ok: true }) }
    img.onerror = () => { if (live) setState({ src, ok: false }) }
    // The billboard's art is the first thing on screen: ahead of the posters below it.
    if (priority) img.fetchPriority = 'high'
    img.src = src
    return () => { live = false; img.onload = null; img.onerror = null }
  }, [src, priority])
  const current = state.src === src
  return { url: current && state.ok ? (src ?? null) : null, settled: current ? state.ok !== null : !src }
}

/** Crossfading backdrop (hero / title detail). Missing or broken art falls back to a token gradient, never a blank band. */
export function Crossfade({ src: raw, className, priority }: { src: string | null | undefined; className?: string; priority?: boolean }) {
  const { url, settled } = useLoadedImage(raw, priority)
  // keep the previous layer while the next image is still loading, so the crossfade starts from a loaded image
  const src = settled ? url : undefined
  const [layers, setLayers] = useState<{ src: string | null | undefined; key: number }[]>([{ src, key: 0 }])
  const seq = useRef(0)
  useEffect(() => {
    if (src === undefined) return
    setLayers((l) => (l[l.length - 1]?.src === src ? l : [...l.slice(-1), { src, key: ++seq.current }]))
    const t = window.setTimeout(() => setLayers((l) => l.slice(-1)), reducedMotion() ? 20 : 600)
    return () => window.clearTimeout(t)
  }, [src])
  const last = layers[layers.length - 1]?.key
  return (
    <>
      {layers.map((l) => (
        <div key={l.key} className={cn('hero-layer', className)} data-on={l.key === last}
          data-art={!!l.src}
          style={l.src ? { backgroundImage: `url("${l.src}")` } : { background: FALLBACK_BACKDROP }} />
      ))}
    </>
  )
}

/** Backdrop used when a title has no usable art: built only from theme tokens, so it follows every theme. */
export const FALLBACK_BACKDROP =
  'radial-gradient(120% 90% at 85% 10%, color-mix(in srgb, var(--t-accent) 38%, transparent), transparent 60%), ' +
  'linear-gradient(160deg, var(--t-surface-alt), var(--t-surface) 55%, var(--t-bg))'

export function LogoBlock({ name, logo }: { name: string; logo?: string | null }) {
  return (
    <div className="logo-block" style={{ position: 'relative' }}>
      <SafeImg src={logo} alt="" loading="lazy" fallback={<Initials name={name} />} />
    </div>
  )
}

export function tileHasArt(t: Tile) {
  return !!(t.poster || t.backdrop)
}
