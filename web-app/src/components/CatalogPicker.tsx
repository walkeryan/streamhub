import { useMemo, useState } from 'react'
import { Button, Modal } from './ui'
import { Icon } from './Icon'
import { GlassIconButton } from '../ds/GlassIconButton'
import { FocusGroup, Focusable, FocusableInput } from '../nav/Focusable'

export interface CatalogOption { id: string; label: string; count?: number }
const PAGE_SIZE = 40
// A list that fits on the screen is read, not searched: the field appears once the list is longer.
const SEARCH_FROM = 9

/**
 * One choice from a list that may be long (categories, genres, sources, years). The control is a chip
 * naming the choice, like its neighbours in a filter row; OK opens the list with the choice ticked and
 * under focus, so a remote picks with Up, Down and OK. Long lists are searched and paged instead of
 * mounting hundreds of rows.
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
  const [page, setPage] = useState(0)
  const matches = useMemo(() => options.filter((o) => o.label.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase())), [options, query])
  const pages = Math.max(1, Math.ceil(matches.length / PAGE_SIZE))
  const pageIndex = Math.min(page, pages - 1)
  const shown = matches.slice(pageIndex * PAGE_SIZE, (pageIndex + 1) * PAGE_SIZE)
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
  // The list opens on the page that holds the choice.
  const show = () => { setQuery(''); setPage(selected ? Math.floor(options.indexOf(selected) / PAGE_SIZE) : 0); setOpen(true) }
  const first = selected ? `${scope}:option:${selected.id}` : options[0] ? `${scope}:option:${options[0].id}` : `${scope}:close`
  return <>
    {search
      ? <Focusable focusKey={`${scope}:pick`} className="chip fx-flat" aria-pressed={lit} label={name} data-testid={testId}
        aria={{ haspopup: 'dialog', expanded: open }} onEnter={show}>
        {label}{detail && <span className="chip-menu-choice"> · {detail}</span>}<Icon name="down" size={14} />
      </Focusable>
      : <Button focusKey={`${scope}:pick`} testId={testId} icon="down" onEnter={show} label={name}>{currentLabel ?? 'Choose'}</Button>}
    <Modal open={open} onClose={close} title={label} firstFocusKey={first}>
      {searchable && <FocusableInput focusKey={`${scope}:search`} label={`Search ${label.toLowerCase()}`} placeholder={`Search ${options.length.toLocaleString()} options`} value={query} onChange={(v) => { setQuery(v); setPage(0) }} />}
      {/* Above the list: a remote reaches the pages from its top, not past forty rows. */}
      {pages > 1 && <FocusGroup focusKey={`${scope}:pages`} className="lib-pager pick-pager" label="Pages">
        <GlassIconButton focusKey={`${scope}:prev`} size="sm" icon="chevL" label="Previous page" disabled={pageIndex === 0} onEnter={() => setPage(pageIndex - 1)} />
        <span className="label lib-pager-text" aria-live="polite">Page {pageIndex + 1} of {pages} · {matches.length.toLocaleString()} matches</span>
        <GlassIconButton focusKey={`${scope}:next`} size="sm" icon="chevR" label="Next page" disabled={pageIndex >= pages - 1} onEnter={() => setPage(pageIndex + 1)} />
      </FocusGroup>}
      <FocusGroup focusKey={`${scope}:options`} className="chip-menu-list" role="group" label={label}>
        {shown.map((o) => <Focusable key={o.id} focusKey={`${scope}:option:${o.id}`} className="chip-menu-item fx-none" aria-pressed={o.id === value}
          label={o.count === undefined ? o.label : `${o.label} (${o.count.toLocaleString()})`} onEnter={() => { onChange(o.id); close() }}>
          <Icon name="check" size={16} />
          <span className="truncate">{o.label}</span>
          {o.count !== undefined && <span className="label">{o.count.toLocaleString()}</span>}
        </Focusable>)}
        {!matches.length && <p className="muted" role="status">No matches. Try a shorter name.</p>}
      </FocusGroup>
      <FocusGroup focusKey={`${scope}:foot`} className="lib-actions">
        <Button focusKey={`${scope}:close`} ghost onEnter={close}>Close</Button>
      </FocusGroup>
    </Modal>
  </>
}
