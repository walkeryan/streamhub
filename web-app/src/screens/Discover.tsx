import { useMemo } from 'react'
import { HomeTabs } from '../ds/HomeTabs'
import { useInfiniteQuery } from '@tanstack/react-query'
import { useParams } from 'react-router'
import { z } from 'zod'
import { api, unwrap } from '../api/client'
import type { paths } from '../api/types'
import { useProfilePreference } from '../api/profilePreferences'
import { useSources } from '../api/hooks'
import { useSession } from '../store/session'
import { useRestoreFocus } from '../nav/back'
import { setFocus } from '../nav/spatial'
import { FocusGroup } from '../nav/Focusable'
import { MediaTile } from '../components/Tile'
import { useSentinel } from '../components/BrowseGrid'
import { CatalogPicker } from '../components/CatalogPicker'
import { CatalogMode } from '../components/CatalogMode'
import { Button, Empty, ErrorState, Icon, PageHeader, Skeleton } from '../ds'
import type { Tile } from '../api/types'

// Any year, then this year back to the first films. A list, not a text field: a remote picks, it does not type.
const THIS_YEAR = new Date().getFullYear()
const YEARS = [{ id: '', label: 'Any year' }, ...Array.from({ length: THIS_YEAR + 1 - 1900 + 1 }, (_, i) => ({ id: String(THIS_YEAR + 1 - i), label: String(THIS_YEAR + 1 - i) }))]
const SORTS = [{ id: 'popular', label: 'Popular' }, { id: 'rating', label: 'Top rated' }, { id: 'newest', label: 'Newest' }]
const LANGUAGES = [{ id: 'mine', label: 'My languages' }, { id: 'all', label: 'All languages' }]
// A restricted profile can be served pages with nothing it may see. After this many in a row the
// list stops reaching for more by itself and offers a button instead.
const EMPTY_RUN = 3
const LAST_PAGE = 500
const skeleton = <div className="grid-tiles" aria-hidden="true">{Array.from({ length: 12 }, (_, i) => <Skeleton key={i} className="ds-skel-tile" style={{ aspectRatio: '2/3' }} />)}</div>

type DiscoveryPage=paths['/discover/{section}']['get']['responses']['200']['content']['application/json']
const schema=z.object({sort:z.enum(['popular','rating','newest']),year:z.string().regex(/^\d{0,4}$/),page:z.number().int().min(1).max(500),source:z.string().max(256),language:z.enum(['mine','all'])})
type Filters=z.infer<typeof schema>
const validate=(raw:unknown)=>{const result=schema.safeParse(raw);return result.success?result.data:null}
const defaults:Filters={sort:'popular',year:'',page:1,source:'',language:'mine'}

export function Discover() {
  const section = useParams().section === 'shows' ? 'shows' : 'movies'
  const profile = useSession(s => s.profile)
  const saved = useProfilePreference(`discoverFilters.v1.${section}`, defaults, validate)
  const { sort, source, language } = saved.value
  // A year saved half-typed by the old text field is no year.
  const year = YEARS.some(y => y.id === saved.value.year) ? saved.value.year : ''
  const preferred = language === 'mine' ? profile?.languages.join(',') || 'all' : 'all'
  const sources = useSources()
  // No pages to turn: the list grows as it is scrolled, like the library's.
  const query = useInfiniteQuery({
    queryKey: ['discover', profile?.id, profile?.content_restricted, section, sort, year, source, preferred],
    enabled: saved.ready, staleTime: 30_000, initialPageParam: 1,
    queryFn: ({ signal, pageParam }) => unwrap<DiscoveryPage>(api.GET('/discover/{section}', { signal, params: { path: { section }, query: { page: pageParam, sort, year: year ? +year : undefined, source_id: source || undefined, language: preferred } } })),
    getNextPageParam: (last) => last.has_more && last.page < LAST_PAGE ? last.page + 1 : undefined,
  })
  const pages = useMemo(() => query.data?.pages ?? [], [query.data])
  // A title that moved between pages while they loaded is shown once.
  const tiles = useMemo(() => {
    const seen = new Set<string>(), out: Tile[] = []
    for (const page of pages) for (const t of page.tiles) if (!seen.has(t.id)) { seen.add(t.id); out.push(t) }
    return out
  }, [pages])
  let emptyRun = 0
  for (let i = pages.length - 1; i >= 0 && !pages[i]!.tiles.length; i--) emptyRun++
  const { hasNextPage, isFetchingNextPage, isFetchNextPageError, fetchNextPage } = query
  const reaching = !!hasNextPage && !isFetchNextPageError && emptyRun < EMPTY_RUN
  const bottom = useSentinel(() => { if (reaching && !isFetchingNextPage) void fetchNextPage() }, reaching)
  const total = pages[0]?.total ?? null
  const update = (change: Partial<Filters>) => saved.update(current => ({ ...current, ...change, page: 1 }))
  useRestoreFocus(saved.ready, 'discover:sort:pick')
  const libs = (sources.data ?? []).filter(s => s.enabled && s.type !== 'streaming_service')
  const heading = section === 'movies' ? 'Movies' : 'Series'
  const changed = sort !== defaults.sort || year !== '' || source !== '' || language !== defaults.language
  const reset = () => { saved.update(defaults); void setFocus('discover:sort:pick') }
  return <div className="page-pad lib-page" data-testid="discover">
    <div className="page-tabs"><HomeTabs /></div>
    <PageHeader title={heading} meta={total !== null ? `${total.toLocaleString()} titles` : undefined} className="lib-head"><CatalogMode section={section} mode="discover" /></PageHeader>
    <p className="muted lib-intro">Titles from the wider catalog, including ones your sources do not have yet. Languages and Source only change which titles are marked as playable here.</p>
    {!saved.ready ? (saved.error ? <div className="ds-empty" role="alert">
      <span className="ds-empty-icon ds-empty-icon-alert" aria-hidden="true"><Icon name="alert" /></span>
      <p className="muted">{saved.error}</p>
      <FocusGroup className="ds-empty-actions"><Button focusKey="discover:prefs-retry" primary icon="refresh" onEnter={() => void saved.retry()}>Retry</Button></FocusGroup>
    </div> : <><p className="sr-only" role="status">Loading saved filters…</p>{skeleton}</>) : <>
      <FocusGroup focusKey="discover:filters" role="group" label="Filters" className="lib-chips">
        <CatalogPicker scope="discover:sort" label="Sort" value={sort} options={SORTS} onChange={value => update({ sort: value as Filters['sort'] })} />
        <CatalogPicker scope="discover:year" label="Year" value={year} options={YEARS} onChange={value => update({ year: value })} />
        <CatalogPicker scope="discover:language" label="Languages" value={language} options={LANGUAGES} onChange={value => update({ language: value as Filters['language'] })} />
        {!!libs.length && <CatalogPicker scope="discover:source" label="Source" value={source} options={[{ id: '', label: 'All sources' }, ...libs.map(s => ({ id: s.id, label: s.name }))]} onChange={value => update({ source: value })} />}
        {changed && <Button focusKey="discover:reset" ghost className="btn-chip" onEnter={reset}>Clear filters</Button>}
      </FocusGroup>
      {saved.error && <p className="lib-alert" role="alert">{saved.error}</p>}
      {query.error && !pages.length ? <ErrorState error={query.error} onRetry={() => void query.refetch()} /> : !query.data ? skeleton : <>
        {tiles.length ? <FocusGroup focusKey="discover:grid" className="grid-tiles">{tiles.map(tile => <MediaTile key={tile.id} tile={tile} scope="discover" titleAlways />)}</FocusGroup>
          : !reaching && !isFetchingNextPage && <Empty icon="film" title="Nothing to show yet" hint={hasNextPage ? 'This profile’s restrictions hide everything found so far.' : 'This profile’s restrictions can hide every title. Try other filters.'} />}
        {reaching && <div ref={bottom} className="browse-sentinel" aria-hidden="true" />}
        {/* An empty group would still be a stop for the arrows: Down from the last row put focus on nothing. */}
        {isFetchNextPageError || (hasNextPage && !reaching && !isFetchingNextPage) ? <FocusGroup focusKey="discover:more" className="browse-more browse-more-error" label="More titles">
          {isFetchNextPageError ? <><span className="label" role="alert">More titles could not be loaded.</span><Button focusKey="discover:retry-more" className="btn-chip" icon="refresh" onEnter={() => void fetchNextPage()}>Try again</Button></>
            : <Button focusKey="discover:further" className="btn-chip" icon="down" onEnter={() => void fetchNextPage()}>Look further</Button>}
        </FocusGroup> : isFetchingNextPage && <div className="browse-more browse-more-error"><p className="label" role="status">Loading more titles…</p></div>}
        {pages[0]?.coverage_note && <p className="label lib-note-line" role="status">{pages[0].coverage_note}</p>}
      </>}
    </>}
  </div>
}
