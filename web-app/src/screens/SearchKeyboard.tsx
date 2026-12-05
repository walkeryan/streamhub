import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useNavigate } from 'react-router'
import { useInfiniteQuery } from '@tanstack/react-query'
import { api, unwrap } from '../api/client'
import type { paths } from '../api/types'
import { Button, Icon, MediaTile } from '../ds'
import { PosterGridSkeleton } from '../ds/Plex'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { useGo } from '../nav/back'
import { searchPath } from '../lib/searchQuery'
import { useVoice, voiceSource } from '../lib/voiceSearch'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'

const KEYS = 'abcdefghijklmnopqrstuvwxyz1234567890'.split('')

// Where focus was when the last arrow was pressed (read before the move): Down from the top bar lands on
// the keyboard by geometry, but with results on screen it is the results the viewer is after.
let fromKey: string | null = null
if (typeof window !== 'undefined') window.addEventListener('keydown', (e) => { if (e.key.startsWith('Arrow')) fromKey = getCurrentFocusKey() ?? null }, true)

/**
 * The TV's own keyboard, left of the results: the query, a grid of letters and digits, then space, delete,
 * clear and the microphone. Every key types into the address (the query is the URL), so Back, the top bar's
 * field and voice all agree with it.
 */
export function SearchKeyboard({ q, results, field }: { q: string; results?: boolean; field?: ReactNode }) {
  const onFocusKey = () => { const from = fromKey; fromKey = null; if (results && from?.startsWith('rail:') && doesFocusableExist('search:results')) void setFocus('search:results') }
  const navigate = useNavigate()
  // What is typed, trailing space and all (the address keeps only the trimmed words).
  const [text, setText] = useState(q)
  // A query set elsewhere (the top bar, a recent search, Back) replaces what was typed here.
  const [lastQ, setLastQ] = useState(q)
  if (q !== lastQ) { setLastQ(q); if (q !== text.trim()) setText(q) }
  const type = (next: string) => { setText(next); navigate(searchPath(next), { replace: true }) }
  const voice = useVoice()
  const canSpeak = voiceSource() !== null
  // A final hearing is the query. (The top bar's field does the same when it is on screen; the address is one.)
  const seen = useRef(voice.final?.seq ?? 0)
  const askedHere = useRef(false)
  useEffect(() => {
    if (voice.final && voice.final.seq !== seen.current) { seen.current = voice.final.seq; if (askedHere.current) { askedHere.current = false; type(voice.final.text) } }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [voice.final])
  const listening = voice.status === 'listening'
  return <div className="px-kb" data-testid="search-keyboard">
    {/* The page's search box (typing on a keyboard, the TV's own text entry) stands where the query line would. */}
    {field ?? <p className="px-kb-query" aria-live="polite" data-testid="search-keyboard-query">
      <Icon name="search" size={18} />
      {text ? <span className="px-kb-text">{text}<i className="px-kb-caret" aria-hidden="true" /></span> : <span className="px-kb-placeholder">{listening ? 'Listening…' : 'Search'}</span>}
    </p>}
    <FocusGroup focusKey="search:keys" className="px-kb-grid" role="group" label="Keyboard" preferred="search:key:a">
      {KEYS.map((k) => <Focusable key={k} focusKey={`search:key:${k}`} className="px-kb-key fx-none" role="button" label={k.toUpperCase()} data={{ 'text-entry': true }} scroll={false} onFocus={onFocusKey} onEnter={() => type(text + k)}>{k}</Focusable>)}
    </FocusGroup>
    <FocusGroup focusKey="search:keyacts" className="px-kb-acts" role="group" label="Keyboard actions">
      <Focusable focusKey="search:key:space" className="px-kb-key px-kb-wide fx-none" role="button" label="Space" data={{ 'text-entry': true }} scroll={false} onEnter={() => { if (text && !text.endsWith(' ')) type(text + ' ') }}>space</Focusable>
      <Focusable focusKey="search:key:delete" className="px-kb-key fx-none" role="button" label="Delete" data={{ 'text-entry': true }} scroll={false} onEnter={() => type(text.slice(0, -1))}><Icon name="delete" size={18} /></Focusable>
      <Focusable focusKey="search:key:clear" className="px-kb-key fx-none" role="button" label="Clear" data={{ 'text-entry': true }} scroll={false} onEnter={() => type('')}><Icon name="x" size={18} /></Focusable>
      {canSpeak && <Focusable focusKey="search:key:mic" className="px-kb-key fx-none" role="button" label={listening ? 'Stop voice search' : 'Speak a search'} aria-pressed={listening} scroll={false} data-testid="search-keyboard-mic"
        onEnter={() => { if (listening) voice.stop(); else { askedHere.current = true; voice.start() } }}><Icon name="mic" size={18} /></Focusable>}
    </FocusGroup>
  </div>
}

/** Recent searches as a list under the keyboard: OK searches again, the × forgets one (with Undo), Clear forgets all. */
export function RecentSearches() {
  const go = useGo()
  const recents = useUi((s) => s.recentSearches)
  const clearSearches = useUi((s) => s.clearSearches)
  const [removed, setRemoved] = useState<{ term: string; index: number } | null>(null)
  const forget = (term: string, index: number) => {
    useUi.getState().removeSearch(term)
    setRemoved({ term, index })
    requestAnimationFrame(() => void setFocus('search:recent:undo'))
  }
  const undo = () => {
    if (!removed) return
    useUi.getState().restoreSearch(removed.term, removed.index)
    setRemoved(null)
    requestAnimationFrame(() => void setFocus(`search:recent:${removed.term}`))
  }
  if (!recents.length && !removed) return null
  return <section className="px-recents" aria-label="Recent searches">
    <div className="px-recents-head"><h2 className="px-list-head">Recent searches</h2>
      {recents.length > 0 && <FocusGroup focusKey="search:recent:clear-group"><Button focusKey="search:recent:clear" ghost className="btn-chip" icon="x" onEnter={() => { setRemoved(null); clearSearches() }} testId="search-recent-clear">Clear</Button></FocusGroup>}
    </div>
    <FocusGroup focusKey="search:recent" className="px-list" role="group" label="Recent searches">
      {recents.map((r, index) => <div key={r} className="px-recent">
        <Focusable focusKey={`search:recent:${r}`} className="px-row-item fx-none" role="button" label={r} onEnter={() => go(searchPath(r), { replace: true })}>
          <span className="truncate"><Icon name="restart" size={14} /> {r}</span></Focusable>
        <Focusable focusKey={`search:forget:${r}`} className="px-recent-forget fx-none" role="button" label={`Remove ${r} from recent searches`} onEnter={() => forget(r, index)}><Icon name="x" size={14} /></Focusable>
      </div>)}
    </FocusGroup>
    {removed && <div className="recent-undo"><span role="status">Removed “{removed.term}”.</span><FocusGroup focusKey="search:recent:undo-group"><Button focusKey="search:recent:undo" ghost onEnter={undo}>Undo</Button></FocusGroup></div>}
  </section>
}

type DiscoveryPage = paths['/discover/{section}']['get']['responses']['200']['content']['application/json']

/** Before anything is typed, beside the keyboard: what the box finds, and the titles people search for most. */
export function PopularSearches() {
  const go = useGo()
  const profile = useSession((s) => s.profile?.id)
  const popular = useInfiniteQuery({
    queryKey: ['discover', profile, 'search-popular', 'movies'],
    initialPageParam: 1, getNextPageParam: () => undefined,
    queryFn: ({ signal, pageParam }) => unwrap<DiscoveryPage>(api.GET('/discover/{section}', { signal, params: { path: { section: 'movies' }, query: { page: pageParam } } })),
  })
  const tiles = (popular.data?.pages[0]?.tiles ?? []).slice(0, 18)
  return <div className="px-popular">
    <p className="px-search-prompt">You can search titles, people, genres and more…</p>
    <h2 className="px-row-title">Popular Searches</h2>
    {popular.isPending ? <PosterGridSkeleton count={12} /> : tiles.length > 0 && <FocusGroup focusKey="search:popular" className="px-grid">
      {tiles.map((t) => <MediaTile key={t.id} tile={t} scope="search-popular" captionBelow />)}
    </FocusGroup>}
    <FocusGroup focusKey="search:discover" className="px-chips px-popular-more">
      <Button focusKey="search:discover:movies" className="btn-chip" icon="film" onEnter={() => go('/discover/movies')}>Popular movies</Button>
      <Button focusKey="search:discover:shows" className="btn-chip" icon="shows" onEnter={() => go('/discover/shows')}>Popular shows</Button>
    </FocusGroup>
  </div>
}
