import { useMemo, useState } from 'react'
import { Button, Modal } from './ui'
import { Icon } from './Icon'
import { useSentinel } from './BrowseGrid'
import { FocusGroup, Focusable, FocusableInput } from '../nav/Focusable'

export interface CatalogOption { id: string; label: string; count?: number }
// Rows drawn at first, and added each time the end of the list comes into view.
const STEP = 40
// A list that fits on the screen is read, not searched: the field appears once the list is longer.
const SEARCH_FROM = 9
// Focus on one of the last few rows draws the next stretch.
const NEAR_END = 8

/**
 * One choice from a list that may be long (categories, genres, sources, years). The control is a chip
 * naming the choice, like its neighbours in a filter row; OK opens the list with the choice ticked and
 * under focus, so a remote picks with Up, Down and OK. A long list is searched, and is drawn a stretch
 * at a time as it is scrolled: there are no pages to turn, and never hundreds of rows mounted at once
 * for a list nobody scrolls.
 */
export function CatalogPicker({ scope, label, value, options, selectedLabel, onChange, search = true, active, testId }: {
  scope: string; label: string; value: string; options: CatalogOption[]; selectedLabel?: string; onChange: (id: string) => void
  /** false for a short, ordered list (seasons): a button naming the choice, and never a search field. */
  search?: boolean
  /** Whether the chip is lit. By default it is lit while the choice is not the first option ("All …"). */
  active?: boolean
  testId?: string
}) {
  const [open, setOpen] = useState(false)
  const [query, setQuery] = useState('')
  const [limit, setLimit] = useState(STEP)
  const matches = useMemo(() => options.filter((o) => o.label.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase())), [options, query])
  const shown = matches.slice(0, limit)
  const more = matches.length > shown.length
  const end = useSentinel(() => setLimit((n) => n + STEP), open && more)
  const selected = options.find((o) => o.id === value)
  // Scoped facets may omit an active choice when another filter has no matches.
  // Callers may supply a display name; opaque source IDs must never become labels.
  const currentLabel = selected?.label ?? selectedLabel
  const name = currentLabel ? `${label}: ${currentLabel}` : label
  const searchable = search && options.length >= SEARCH_FROM
  const lit = active ?? (!!currentLabel && options[0]?.id !== value)
  // "All …" (the empty id) is the chip's own name; any other choice is named after it, as on a ChipMenu.
  const detail = value === '' && selected ? null : currentLabel
  const close = () => setOpen(false)
  // The list opens drawn as far as the choice, which takes focus.
  const show = () => { setQuery(''); setLimit(selected ? (Math.floor(options.indexOf(selected) / STEP) + 1) * STEP : STEP); setOpen(true) }
  const first = selected ? `${scope}:option:${selected.id}` : options[0] ? `${scope}:option:${options[0].id}` : `${scope}:close`
  return <>
    {search
      ? <Focusable focusKey={`${scope}:pick`} className="chip fx-flat" aria-pressed={lit} label={name} data-testid={testId}
        aria={{ haspopup: 'dialog', expanded: open }} onEnter={show}>
        {label}{detail && <span className="chip-menu-choice"> · {detail}</span>}<Icon name="down" size={14} />
      </Focusable>
      : <Button focusKey={`${scope}:pick`} testId={testId} icon="down" onEnter={show} label={name}>{currentLabel ?? 'Choose'}</Button>}
    <Modal open={open} onClose={close} title={label} firstFocusKey={first}>
      {searchable && <FocusableInput focusKey={`${scope}:search`} label={`Search ${label.toLowerCase()}`} placeholder={`Search ${options.length.toLocaleString()} options`} value={query} onChange={(v) => { setQuery(v); setLimit(STEP) }} />}
      <FocusGroup focusKey={`${scope}:options`} className="chip-menu-list" role="group" label={label}>
        {shown.map((o, i) => <Focusable key={o.id} focusKey={`${scope}:option:${o.id}`} className="chip-menu-item fx-none" aria-pressed={o.id === value}
          label={o.count === undefined ? o.label : `${o.label} (${o.count.toLocaleString()})`} onEnter={() => { onChange(o.id); close() }}
          // A remote held down outruns the scroll mark: the rows near the end ask for the next stretch themselves.
          onFocus={more && i >= shown.length - NEAR_END ? () => setLimit((n) => Math.max(n, shown.length + STEP)) : undefined}>
          <Icon name="check" size={16} />
          <span className="truncate">{o.label}</span>
          {o.count !== undefined && <span className="label">{o.count.toLocaleString()}</span>}
        </Focusable>)}
        {!matches.length && <p className="muted" role="status">No matches. Try a shorter name.</p>}
        {more && <div ref={end} className="pick-more" aria-hidden="true" />}
      </FocusGroup>
      <FocusGroup focusKey={`${scope}:foot`} className="lib-actions">
        <Button focusKey={`${scope}:close`} ghost onEnter={close}>Close</Button>
      </FocusGroup>
    </Modal>
  </>
}
