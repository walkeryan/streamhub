import '../styles/px-mylist.css'
import { TabPanels } from '../components/ui'
import { useState, type CSSProperties } from 'react'
import { useSearchParams } from 'react-router'
import { useFavorites, useHistory, useWatchlist } from '../api/hooks'
import type { Tile } from '../api/types'
import { useMediaActions } from '../api/mediaActions'
import { Button, ChannelTile, Chip, Empty, ErrorState, GlassIconButton, Icon, MediaTile } from '../ds'
import { CardRowsSkeleton, PillTabs, PosterGridSkeleton, ScreenTop, tmdbSized } from '../ds/Plex'
import { Avatar } from '../components/Avatar'
import { MediaCardActions } from '../components/CardActions'
import { SafeImg } from '../components/SafeImg'
import { openPath, useOpenTile } from '../components/Tile'
import { FocusGroup, Focusable, FocusableInput } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { useSession } from '../store/session'
import { hueOf } from '../lib/util'

// My List: what this profile saved or watched, one tab each.
const TABS = [
  { id: 'favorites', label: 'Favorites', empty: 'No favorites yet', hint: 'Open any title or channel and choose Favorite. It will show up here and on Home.' },
  { id: 'watchlist', label: 'Watchlist', empty: 'Nothing on your watchlist yet', hint: 'Open a title and choose Watchlist to keep it for later.' },
  { id: 'history', label: 'History', empty: 'Nothing watched yet', hint: 'Titles and channels you play are listed here, most recent first.' },
] as const

// The filter chips under the pills: everything, or one kind of thing.
type Kind = 'all' | 'movies' | 'shows' | 'channels'
const KIND_OF: Record<Tile['kind'], Exclude<Kind, 'all'>> = { movie: 'movies', vod: 'movies', show: 'shows', series: 'shows', season: 'shows', episode: 'shows', channel: 'channels' }
const KINDS: Array<{ id: Exclude<Kind, 'all'>; label: string }> = [{ id: 'movies', label: 'Movies' }, { id: 'shows', label: 'Shows' }, { id: 'channels', label: 'Channels' }]
const PAGE = 80

export function Favorites() {
  const [sp, setSp] = useSearchParams()
  const tab = TABS.find((t) => t.id === sp.get('tab')) ?? TABS[0]
  const lists = { favorites: useFavorites(), watchlist: useWatchlist(), history: useHistory() }
  const { data, error, isLoading, refetch } = lists[tab.id]
  const go = useGo()
  const [search, setSearch] = useState('')
  const [kind, setKind] = useState<Kind>('all')
  const [page, setPage] = useState(0)
  const noun = tab.label.toLowerCase()
  const kinds = KINDS.filter((k) => (data ?? []).some((t) => KIND_OF[t.kind] === k.id))
  const shownKind = kinds.some((k) => k.id === kind) ? kind : 'all'
  const filtered = (data ?? []).filter((t) => (shownKind === 'all' || KIND_OF[t.kind] === shownKind) && t.title.toLowerCase().includes(search.trim().toLowerCase()))
  const pageIndex = Math.min(page, Math.max(0, Math.ceil(filtered.length / PAGE) - 1))
  const visible = filtered.slice(pageIndex * PAGE, (pageIndex + 1) * PAGE)
  useRestoreFocus(!!data || !!error, `fav:tab:${tab.id}`)
  const chans = visible.filter((t) => t.kind === 'channel')
  const rest = visible.filter((t) => t.kind !== 'channel')
  const pages = Math.max(1, Math.ceil(filtered.length / PAGE))
  const history = tab.id === 'history'
  const choose = (id: string) => { setSearch(''); setKind('all'); setPage(0); setSp(id === 'favorites' ? {} : { tab: id }, { replace: true }) }
  const pickKind = (k: Kind) => { setKind(k); setPage(0) }
  return (
    <div className="page-pad lib-page px-mylist" data-testid="favorites" data-tab={tab.id}>
      <ScreenTop className="px-mylist-top">
        <h1 className="px-title">My List</h1>
        <PillTabs focusKey="fav:tab" label="My List" panels value={tab.id} onChange={choose}
          tabs={TABS.map((t) => ({ id: t.id, label: t.label, testId: `mylist-${t.id}` }))} />
      </ScreenTop>
      <TabPanels tabs={TABS.map(t => `fav:tab:${t.id}`)} active={`fav:tab:${tab.id}`}>
      {error ? <ErrorState error={error} onRetry={() => void refetch()} /> : <>
        {(data?.length ?? 0) > 0 && <FocusGroup focusKey="fav:chips" className="px-chips px-mylist-chips" role="group" label={`Show ${noun}`}>
          <Chip focusKey="fav:kind:all" pressed={shownKind === 'all'} testId="mylist-kind-all" onEnter={() => pickKind('all')}>
            {history ? <><Icon name="filter" size={14} /> All Activity</> : 'All'}</Chip>
          {kinds.length > 1 && kinds.map((k) => <Chip key={k.id} focusKey={`fav:kind:${k.id}`} pressed={shownKind === k.id} testId={`mylist-kind-${k.id}`} onEnter={() => pickKind(k.id)}>{k.label}</Chip>)}
          <span className="px-count" aria-live="polite">{filtered.length.toLocaleString()} {filtered.length === 1 ? 'item' : 'items'}</span>
          {(data?.length ?? 0) > 12 && <div className="lib-search px-mylist-search"><FocusableInput focusKey="fav:search" label={`Search ${noun}`} placeholder={`Search your ${noun}`} value={search} onChange={(v) => { setSearch(v); setPage(0) }} /></div>}
        </FocusGroup>}
        {isLoading ? (history ? <CardRowsSkeleton rows={1} count={3} /> : <PosterGridSkeleton count={14} />) : !data?.length ? (
          <Empty icon="bookmark" title={tab.empty} hint={tab.hint}>
            <Button focusKey="fav:browse" primary icon="film" onEnter={() => go('/browse/movies')}>Browse movies</Button>
          </Empty>
        ) : (
          <div className="lib-sections px-mylist-body">
            {!filtered.length && <Empty icon="search" compact title={`No matching ${noun}`} hint="Try a shorter name, or All. Everything on this list is still saved." />}
            {history ? visible.length > 0 && <Activity tiles={visible} />
              : <>
                {chans.length > 0 && <section aria-label="Channels" className="px-mylist-section">
                  <h2 className="px-row-title">Channels <span className="px-dim" aria-hidden="true">{chans.length}</span></h2>
                  <FocusGroup focusKey="fav:channels" className="fav-channels">
                    {chans.map((t) => <ChannelTile key={t.id} tile={t} scope="fav-ch" />)}
                  </FocusGroup>
                </section>}
                {rest.length > 0 && <section aria-label="Movies and shows" className="px-mylist-section">
                  {chans.length > 0 && <h2 className="px-row-title">Movies and shows <span className="px-dim" aria-hidden="true">{rest.length}</span></h2>}
                  <FocusGroup focusKey="fav:titles" className="px-grid">
                    {rest.map((t) => <MediaTile key={t.id} tile={t} scope="fav" captionBelow />)}
                  </FocusGroup>
                </section>}
              </>}
            {filtered.length > PAGE && <FocusGroup focusKey="fav:pages" className="lib-pager">
              <GlassIconButton focusKey="fav:prev" icon="chevL" label="Previous page" tipAt="above" disabled={!pageIndex} onEnter={() => setPage(pageIndex - 1)} />
              <span className="label lib-pager-text">{filtered.length.toLocaleString()} {noun} · Page {pageIndex + 1} of {pages}</span>
              <GlassIconButton focusKey="fav:next" icon="chevR" label="Next page" tipAt="above" disabled={(pageIndex + 1) * PAGE >= filtered.length} onEnter={() => setPage(pageIndex + 1)} />
            </FocusGroup>}
          </div>
        )}
      </>}
      </TabPanels>
    </div>
  )
}

/** What a history entry says happened: watched to the end, started, or tuned in to (a channel). */
function happened(t: Tile): { verb: string; foot: string; done: boolean } {
  if (t.kind === 'channel') return { verb: 'You tuned in to', foot: 'Live channel', done: false }
  const pct = t.progress_pct ?? 0
  if (pct > 0 && pct < 92) return { verb: 'You started', foot: `${Math.round(pct)}% watched`, done: false }
  return { verb: 'You watched', foot: 'Watched', done: true }
}

/**
 * History as activity: a row of large cards, "You watched · title" over the art and "Watched" at the foot.
 * Under the row, for the card last in focus: thumbs up, My List and its page (the held-OK fan works too).
 */
function Activity({ tiles }: { tiles: Tile[] }) {
  const [current, setCurrent] = useState<Tile | null>(null)
  const shown = current && tiles.some((t) => t.id === current.id) ? current : tiles[0]!
  return <div className="px-activity">
    <FocusGroup focusKey="fav:activity" className="px-activity-track" role="list" label="Activity">
      {tiles.map((t) => <ActivityCard key={t.id} tile={t} onFocus={() => setCurrent(t)} />)}
    </FocusGroup>
    <ActivityActions key={shown.id} tile={shown} />
  </div>
}

function ActivityCard({ tile, onFocus }: { tile: Tile; onFocus: () => void }) {
  const open = useOpenTile()
  const profile = useSession((s) => s.profile) as ({ name: string; avatar?: string | null; picture?: string | null } | null)
  const what = happened(tile)
  const art = tmdbSized(tile.backdrop, 'w780') ?? tile.poster ?? tile.logo
  const h = hueOf(tile.title)
  const cardKey = `fav::${tile.id}`
  return <MediaCardActions tile={tile} cardKey={cardKey} menuKey={`fav:actions:${tile.id}`} className="px-activity-cell">
    <Focusable focusKey={cardKey} className="px-activity-card fx-none" role="link" href={openPath(tile)} data-testid="tile"
      label={`${what.verb} ${tile.title}. ${what.foot}`} scroll onEnter={() => open(tile)} onFocus={onFocus}
      style={{ '--px-act': `hsl(${h} 50% 30%)` } as CSSProperties}>
      <span className="px-activity-head">
        <Avatar name={profile?.name} avatar={profile?.avatar} picture={profile?.picture} size={2} />
        <span className="px-activity-who">
          <span className="px-activity-verb">{what.verb}{what.done && <Icon name="check" size={14} />}</span>
          <span className="px-activity-title truncate">{tile.title}</span>
          {(tile.subtitle || tile.year) && <span className="px-activity-when truncate">{tile.subtitle ?? tile.year}</span>}
        </span>
      </span>
      <span className="px-activity-art">
        {art ? <SafeImg src={art} alt="" loading="lazy" decoding="async" fallback={<span className="px-activity-name">{tile.title}</span>} /> : <span className="px-activity-name">{tile.title}</span>}
        {typeof tile.progress_pct === 'number' && tile.progress_pct > 0 && tile.progress_pct < 92 && <span className="px-livecard-bar" aria-hidden="true"><i style={{ width: `${tile.progress_pct}%` }} /></span>}
      </span>
      <span className="px-activity-foot">{what.done ? <Icon name="watched" size={18} /> : <Icon name={tile.kind === 'channel' ? 'tv' : 'play'} size={16} />}{what.foot}</span>
    </Focusable>
  </MediaCardActions>
}

function ActivityActions({ tile }: { tile: Tile }) {
  const actions = useMediaActions(tile, true)
  const open = useOpenTile()
  const ready = actions.ready && !actions.busy
  return <FocusGroup focusKey="fav:activity-actions" className="px-activity-actions" role="group" label={`Actions for ${tile.title}`}>
    <GlassIconButton focusKey="fav:act:up" icon="thumbUp" label={actions.vote === 'up' ? 'Remove thumbs up' : 'Thumbs up'} pressed={actions.vote === 'up'} tipAt="below"
      testId="activity-thumb-up" onEnter={() => { if (ready) void actions.rate(actions.vote === 'up' ? null : 'up') }} />
    <GlassIconButton focusKey="fav:act:down" icon="thumbDown" label={actions.vote === 'down' ? 'Remove thumbs down' : 'Thumbs down'} pressed={actions.vote === 'down'} tipAt="below"
      testId="activity-thumb-down" onEnter={() => { if (ready) void actions.rate(actions.vote === 'down' ? null : 'down') }} />
    {tile.kind !== 'channel' && <GlassIconButton focusKey="fav:act:list" icon="bookmark" label={actions.saved ? 'Remove from My List' : 'Add to My List'} pressed={actions.saved} tipAt="below"
      testId="activity-mylist" onEnter={() => { if (ready) void actions.setSaved(!actions.saved) }} />}
    <GlassIconButton focusKey="fav:act:open" icon="dots" label={tile.kind === 'channel' ? `Play ${tile.title}` : `Open ${tile.title}`} tipAt="below" testId="activity-open" onEnter={() => open(tile)} />
  </FocusGroup>
}
