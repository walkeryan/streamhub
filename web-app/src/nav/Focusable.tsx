import { forwardRef, useImperativeHandle, useRef, type CSSProperties, type KeyboardEvent, type ReactNode } from 'react'
import { FocusContext, useFocusable } from '@noriginmedia/norigin-spatial-navigation-react'
import type { FocusableComponentLayout } from '@noriginmedia/norigin-spatial-navigation-core'
import { cn } from '../lib/util'
import { pointerFine } from '../lib/layout'
import { setFocus } from './spatial'
import { useTextEntry } from './textEntry'

export interface FocusableProps {
  id?: string
  /** A real browser destination. Plain activation still uses onEnter so app history/focus are preserved. */
  href?: string
  focusKey?: string
  className?: string
  style?: CSSProperties
  children: ReactNode | ((s: { focused: boolean }) => ReactNode)
  onEnter?: () => void
  onFocus?: (layout: FocusableComponentLayout) => void
  onBlur?: () => void
  onArrow?: (direction: string) => boolean
  label?: string
  role?: string
  disabled?: boolean
  /** Only a pointer reaches it: the arrows never land here (a card's corner button; the remote holds OK instead). */
  pointerOnly?: boolean
  /** scroll the element into view when it receives focus (default true) */
  scroll?: boolean | ScrollLogicalPosition
  'aria-pressed'?: boolean
  'aria-current'?: 'page' | boolean
  'data-testid'?: string
  title?: string
  forceFocus?: boolean
  data?: Record<string, string | boolean | undefined>
  /** Further aria-* attributes (a slider's value, a menu button's state), without the prefix. */
  aria?: Record<string, string | number | boolean | undefined>
}

export interface FocusableHandle { focus: () => void; el: HTMLElement | null }

/**
 * A control on the page's opening screen is shown with the page at its top. Bringing the control
 * itself into view stops as soon as it clears the bar, and what sits above it (a title, the artwork,
 * a heading) has no control of its own for the arrows to land on: once the page had scrolled, the
 * remote could not bring that back.
 */
function showPageTop(el: HTMLElement): void {
  if (window.scrollY <= 0) return
  // A bar, a sheet, a rail that follows the scroll: not at a fixed place in the page.
  for (let node: Element | null = el; node instanceof HTMLElement; node = node.offsetParent) {
    const { position } = getComputedStyle(node)
    if (position === 'fixed' || position === 'sticky') return
  }
  const below = parseFloat(getComputedStyle(document.documentElement).scrollPaddingBottom) || 0
  if (el.getBoundingClientRect().bottom + window.scrollY <= window.innerHeight - below) window.scrollTo({ top: 0 })
}

/** Click, Enter and D-pad OK route to onEnter. Actual mouse movement changes focus (not with a desktop mouse, lib/layout.ts);
 * overlay removal beneath a stationary cursor must not steal restored D-pad focus. */
export const Focusable = forwardRef<FocusableHandle, FocusableProps>(function Focusable(p, outer) {
  const onEnterRef = useRef(p.onEnter)
  onEnterRef.current = p.onEnter
  const pointerPosition = useRef<{x:number;y:number}|null>(null)
  const disabledRef = useRef(p.disabled)
  disabledRef.current = p.disabled
  const { ref, focused, focusSelf, focusKey } = useFocusable({
    focusKey: p.focusKey,
    focusable: !p.disabled && !p.pointerOnly,
    autoRestoreFocus: false,
    forceFocus: p.forceFocus,
    onEnterPress: () => onEnterRef.current?.(),
    onFocus: (layout, _props, details) => {
      if (p.scroll !== false) {
        const el = ref.current as HTMLElement | null
        el?.scrollIntoView?.({
          block: p.scroll === true || p.scroll === undefined ? 'nearest' : p.scroll,
          inline: 'nearest',
          behavior: 'auto',
        })
        // Only for the arrows (they carry the key event): a pointer scrolls the page for itself.
        if (el && details?.event) showPageTop(el)
      }
      p.onFocus?.(layout)
    },
    onBlur: () => p.onBlur?.(),
    onArrowPress: p.onArrow ? (d) => p.onArrow!(d) : undefined,
    accessibilityLabel: p.label,
  })
  useImperativeHandle(outer, () => ({ focus: focusSelf, el: ref.current as HTMLElement | null }), [focusSelf, ref])
  const Tag = p.href ? 'a' : 'div'
  const role = p.role ?? (p.href ? undefined : 'button')
  return (
    <Tag
      id={p.id}
      href={p.href}
      ref={ref}
      role={role}
      tabIndex={-1}
      aria-label={p.label}
      aria-disabled={p.disabled || undefined}
      aria-pressed={p['aria-pressed']}
      aria-current={p['aria-current']}
      data-testid={p['data-testid']}
      title={p.title}
      data-focused={focused}
      data-focus-key={focusKey}
      {...Object.fromEntries(Object.entries(p.data ?? {}).map(([k, v]) => [`data-${k}`, v]))}
      {...Object.fromEntries(Object.entries(p.aria ?? {}).map(([k, v]) => [`aria-${k}`, v]))}
      className={cn('fx', p.className)}
      style={p.style}
      onKeyDown={(e) => {
        if (e.key !== ' ' || e.target !== e.currentTarget || e.altKey || e.ctrlKey || e.metaKey || e.defaultPrevented) return
        if (!['button', 'switch', 'radio', 'tab', 'menuitem'].includes(role ?? '')) return
        e.preventDefault()
        e.stopPropagation()
        if (!e.repeat && !disabledRef.current) onEnterRef.current?.()
      }}
      onClick={async (e) => {
        if (disabledRef.current) {
          e.preventDefault()
          return
        }
        // Real links keep the browser's modifier-click/new-tab and context-menu
        // behavior. Only an ordinary activation is routed through the app.
        if (p.href && (e.button !== 0 || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey)) return
        if (p.href) e.preventDefault()
        // A click (including touch or assistive activation) is deliberate, unlike
        // pointerenter caused by removing an overlay under a parked cursor.
        // Establish its opener before a dialog captures focus for restoration.
        if (!p.pointerOnly) await setFocus(focusKey)
        if ((ref.current as HTMLElement | null)?.isConnected && !disabledRef.current) onEnterRef.current?.()
      }}
      onPointerMove={(e) => {
        // A desktop mouse points without moving focus: the row stays put under it, and the keys carry on from
        // where they were. Hover is drawn by CSS (core.css). A mouse on the TV setup still moves focus.
        if (e.pointerType !== 'mouse' || pointerFine()) return
        const previous = pointerPosition.current
        pointerPosition.current = {x:e.clientX,y:e.clientY}
        // Absolute moves may report movementX/Y=0 (including the first hover).
        // Coordinate comparison still rejects repeated stationary events.
        if ((!previous || previous.x !== e.clientX || previous.y !== e.clientY) && !p.disabled && !p.pointerOnly) focusSelf()
      }}
    >
      {typeof p.children === 'function' ? p.children({ focused }) : p.children}
    </Tag>
  )
})

export interface FocusGroupProps {
  focusKey?: string
  className?: string
  style?: CSSProperties
  children: ReactNode
  /** remember the last focused child and restore it when focus re-enters */
  remember?: boolean
  preferred?: string
  boundary?: boolean
  onFocusChange?: (hasFocus: boolean) => void
  role?: string
  label?: string
  'data-testid'?: string
  as?: 'div' | 'section' | 'nav' | 'main' | 'ul'
  onArrow?: (direction: string) => boolean
  data?: Record<string, string | boolean | undefined>
}

/** A container: provides a FocusContext so descendant Focusables navigate within/around it. */
export function FocusGroup(p: FocusGroupProps) {
  const { ref, focusKey, hasFocusedChild } = useFocusable({
    focusKey: p.focusKey,
    saveLastFocusedChild: p.remember ?? true,
    autoRestoreFocus: false,
    trackChildren: true,
    preferredChildFocusKey: p.preferred,
    isFocusBoundary: p.boundary,
    onArrowPress: p.onArrow ? (d) => p.onArrow!(d) : undefined,
  })
  const prev = useRef(false)
  if (prev.current !== hasFocusedChild) {
    prev.current = hasFocusedChild
    queueMicrotask(() => p.onFocusChange?.(hasFocusedChild))
  }
  const Tag = (p.as ?? 'div') as 'div'
  const dataAttrs = Object.fromEntries(Object.entries(p.data ?? {}).map(([k, v]) => [`data-${k}`, v]))
  return (
    <FocusContext.Provider value={focusKey}>
      <Tag ref={ref} role={p.role} aria-label={p.label} data-testid={p['data-testid']} className={p.className} style={p.style} {...dataAttrs}>
        {p.children}
      </Tag>
    </FocusContext.Provider>
  )
}

/** Text input that takes DOM focus when spatially focused; Left/Right move the caret unless at an edge. */
export function FocusableInput(p: {
  id?: string
  invalid?: boolean
  describedBy?: string
  focusKey?: string
  value: string
  onChange: (v: string) => void
  onSubmit?: () => void
  placeholder?: string
  label: string
  type?: string
  className?: string
  inputMode?: 'text' | 'numeric' | 'search' | 'url'
  maxLength?: number
  autoCapitalize?: string
  autoComplete?: string
  readOnly?: boolean
  inputRef?: React.RefObject<HTMLInputElement | null>
  onFocused?: () => void
}) {
  const local = useRef<HTMLInputElement>(null)
  const inputRef = p.inputRef ?? local
  // In a browser the field takes the caret as focus lands on it; on the TV OK starts editing (textEntry.ts).
  const entry = useTextEntry(inputRef, { readOnly: p.readOnly, inputMode: p.inputMode })
  const { ref, focused, focusKey } = useFocusable({
    focusKey: p.focusKey,
    onFocus: () => {
      if (!entry.shell) inputRef.current?.focus({ preventScroll: true })
      ;(ref.current as HTMLElement | null)?.scrollIntoView?.({ block: 'nearest' })
      p.onFocused?.()
    },
    onEnterPress: entry.start,
    onBlur: entry.stop,
  })
  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    const el = e.currentTarget
    const atStart = el.selectionStart === 0 && el.selectionEnd === 0
    const atEnd = el.selectionStart === el.value.length && el.selectionEnd === el.value.length
    if ((e.key === 'ArrowLeft' && !atStart) || (e.key === 'ArrowRight' && !atEnd)) e.nativeEvent.stopPropagation()
    if (e.key === 'Enter') {
      e.nativeEvent.stopPropagation()
      // On the TV the keyboard's Go/Search/Done ends editing: the remote moves on from here.
      if (entry.shell) entry.stop()
      p.onSubmit?.()
    }
    if (e.key === 'Backspace') e.nativeEvent.stopPropagation()
  }
  return (
    <div ref={ref} data-focused={focused} data-focus-key={focusKey} data-text-entry={entry.editing ? 'editing' : 'idle'} tabIndex={entry.shell ? -1 : undefined}
      className={cn('fx field', p.className)}>
      <input
        ref={inputRef}
        id={p.id}
        aria-invalid={p.invalid || undefined}
        aria-describedby={p.describedBy}
        tabIndex={-1}
        aria-label={p.label}
        type={p.type ?? 'text'}
        maxLength={p.maxLength}
        autoCapitalize={p.autoCapitalize}
        autoComplete={p.autoComplete ?? "off"}
        {...entry.inputProps}
        spellCheck={false}
        placeholder={p.placeholder}
        value={p.value}
        onChange={(e) => p.onChange(e.target.value)}
        onKeyDown={onKeyDown}
      />
    </div>
  )
}
