import '../styles/px-live.css'
import { ChannelLineup } from './ChannelLineup'
import { channelCountLabel } from './useChannelFeed'
import { lazy, Suspense, useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router'
import { z } from 'zod'
import { useProfilePreference } from '../api/profilePreferences'
import { useChannelGroups, useLanguages, useSources } from '../api/hooks'
import type { ChannelGroup } from '../api/types'
import { Button, Chip, ChipMenu, Empty, GlassIconButton, Icon, Modal } from '../ds'
import { AmbientBackdrop, HeroSkeleton, ListSkeleton, PillTabs, ScreenTop } from '../ds/Plex'
import { CatalogPicker } from '../components/CatalogPicker'
import { LanguageFilter, languageScope } from '../components/LanguageFilter'
import { FocusGroup, Focusable, FocusableInput } from '../nav/Focusable'
import { doesFocusableExist, setFocus } from '../nav/spatial'
import { useHistoryState } from '../nav/historyState'
import { useSession } from '../store/session'
import { usePhone, useWide } from '../lib/layout'
import { LANG_NAMES, useDebounced } from '../lib/util'
import { Channels } from './Channels'
import { WhatsOn } from './WhatsOn'
import { GuideSkeleton } from './GuideSkeleton'

type LiveView = 'channels' | 'guide' | 'whatson'

// Top-level groups shown as chips; a provider with more keeps the rest behind one searchable picker.
const GROUP_CHIPS = 24
const Guide = lazy(() => import('./Guide').then((m) => ({ default: m.Guide })))

const liveFilterSchema = z.object({
  language: z.string().max(256), country: z.enum(['US', 'all', 'und']),
  group: z.string().max(512), source: z.string().max(256), favorites: z.boolean(),
})
type SavedLiveFilters = z.infer<typeof liveFilterSchema>
// A parent's count already includes its children's.
const channelCount = (groups?: ChannelGroup[]) => groups?.reduce((sum, g) => sum + (g.parent ? 0 : g.channel_count), 0)
const validateLiveFilters = (raw: unknown) => { const parsed = liveFilterSchema.safeParse(raw); return parsed.success ? parsed.data : null }

export function LiveTV() {
  const location = useLocation()
  const asked = new URLSearchParams(location.search).get('view')
  const [view, setView] = useHistoryState<LiveView>('live:view', asked === 'guide' || asked === 'whatson' ? asked : 'channels')
  const profile = useSession((s) => s.profile)
  const defaults: SavedLiveFilters = { language: profile?.languages.length ? 'mine' : 'all', country: 'US', group: '', source: '', favorites: false }
  const saved = useProfilePreference('liveFilters.v1', defaults, validateLiveFilters)
  const { language: lang, country, group, source, favorites: favOnly } = saved.value
  const setLang = (language: string) => saved.update((v) => ({ ...v, language, group: '' }))
  const setCountry = (country: SavedLiveFilters['country']) => saved.update((v) => ({ ...v, country, group: '' }))
  // All, Favorites and each group are one row of choices: picking one replaces the others.
  // `group` is the id of the group filtered by, a parent's or a child's: the chip row works out the rest.
  const pick = (group: string, favorites = false) => saved.update((v) => ({ ...v, group, favorites }))
  const setSource = (source: string) => saved.update((v) => ({ ...v, source, group: '' }))
  const [search, setSearch] = useHistoryState('live:search', '')
  const term = useDebounced(search, 300)
  const [focusedId, setFocusedId] = useHistoryState<string | null>('live:selected-channel', null)
  const phone = usePhone()
  // The guide: its one rarely changed choice lives in Options with the others.
  const [scheduledOnly, setScheduledOnly] = useHistoryState('guide:scheduled', true)
  // What the filters match, as the view in front counts it: shown in the header.
  const [total, setTotal] = useState<number | null>(null)
  // Wide screens leave the guide room beside the header for the focused programme (see Guide).
  const wide = useWide()
  const [side, setSide] = useState<HTMLDivElement | null>(null)
  const [lineupOpen, setLineupOpen] = useState(false)
  const [optionsOpen, setOptionsOpen] = useState(false)
  // Search is an icon until it is asked for, and stays a field for as long as it holds text.
  const [searchOpen, setSearchOpen] = useState(false)
  const searching = searchOpen || search !== ''
  useEffect(() => { if (searchOpen) void setFocus('live:search') }, [searchOpen])
  // The × beside the field empties and closes it; focus goes to the icon that takes the field's place.
  const cleared = useRef(false)
  const clearSearch = () => { cleared.current = true; setSearch(''); setSearchOpen(false) }
  useEffect(() => { if (!searching && cleared.current) { cleared.current = false; void setFocus('live:search-open') } }, [searching])
  const languages = useLanguages()
  const { offered: languageOffered, language } = languageScope(languages.data, lang, profile?.languages.join(',') ?? '')
  // A region row is a choice only when United States is some, not all or none, of what is listed.
  // Group counts answer that without asking the server for (and having it remember) two more channel lists.
  const anywhere = channelCount(useChannelGroups({ language, country: 'all' }, saved.ready).data)
  const domestic = channelCount(useChannelGroups({ language, country: 'US' }, saved.ready).data)
  const regionKnown = anywhere != null && domestic != null
  const regionOffered = regionKnown && domestic > 0 && domestic < anywhere
  const region = !regionKnown || regionOffered || (country === 'US' && domestic === anywhere) ? country : 'all'
  const filters = { language, country: region, source_id: source || undefined, favorites: favOnly || undefined, q: term || undefined }
  // The chip row stays put while a search or Favorites narrows the list below it.
  const groups = useChannelGroups({ language, country: region, source_id: source || undefined }, saved.ready)
  const sources = useSources()

  // D-pad number entry searches the complete catalog, not just the channels loaded.
  const digits = useRef('')
  useEffect(() => {
    let timer = 0
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement | null
      if (t?.tagName === 'INPUT' || t?.tagName === 'TEXTAREA' || !/^[0-9]$/.test(e.key) || e.ctrlKey || e.metaKey || e.altKey) return
      digits.current = (digits.current + e.key).slice(-6)
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        setSearch(digits.current); digits.current = ''
        // The field is drawn by this update when search was still an icon: the effect above focuses it then.
        setSearchOpen(true)
        if (doesFocusableExist('live:search')) void setFocus('live:search')
      }, 700)
    }
    window.addEventListener('keydown', onKey)
    return () => { window.removeEventListener('keydown', onKey); window.clearTimeout(timer) }
  }, [setSearch])
  // The empty list's way out: every filter off, and focus on All, which is now the choice.
  // A group is a row of the list beside the guide on a TV, a chip in one scrolling line on a phone.
  const rowClass = phone ? 'chip fx-flat' : 'px-row-item'
  const reset = () => { saved.update((v) => ({ ...v, group: '', source: '', favorites: false })); setSearch(''); setSearchOpen(false); void setFocus('live:group:all') }
  const shownGroups = (groups.data ?? []).filter((g) => !g.hidden)
  // Chips are the top level. A group with children is one chip that drops them down and names the one in force.
  const topGroups = shownGroups.filter((g) => !g.parent)
  const childrenOf = (top: ChannelGroup) => shownGroups.filter((g) => g.parent === top.name && g.source_id === top.source_id)
  const chosen = shownGroups.find((g) => g.id === group)
  const chip = chosen?.parent ? topGroups.find((g) => g.name === chosen.parent && g.source_id === chosen.source_id) : chosen
  const chipGroups = topGroups.slice(0, GROUP_CHIPS)
  const chipInRow = chipGroups.some((g) => g.id === chip?.id)
  const sourceOptions = [{ id: '', label: 'All sources' }, ...(sources.data ?? []).filter((s) => s.type === 'm3u' || s.type === 'xtream').map((s) => ({ id: s.id, label: s.name }))]

  // A choice made in Options is named in the header only while it is not the usual one.
  const notes = [
    view === 'guide' && !scheduledOnly && 'All channels',
    !!source && (sources.data?.find((x) => x.id === source)?.name ?? 'One source'),
    languageOffered && lang !== defaults.language && (lang === 'mine' ? 'My languages' : lang === 'all' ? 'All languages' : LANG_NAMES[lang] ?? languages.data?.find((l) => l.code === lang)?.name ?? lang),
    regionOffered && country !== 'US' && (country === 'all' ? 'All regions' : 'Unknown region'),
  ].filter((n): n is string => !!n)
  const counted = total === null ? '' : channelCountLabel(total)
  const listed = { ...filters, group: group || undefined }

  const tools = <>
    <p className="label live-note" aria-live="polite" data-testid="live-note"><span>{counted}</span>{notes.map((n) => <span key={n} data-testid="live-choice">{n}</span>)}</p>
    <div className="live-tools" onBlur={(e) => { if (!search && !e.currentTarget.contains(e.relatedTarget)) setSearchOpen(false) }}>
      {searching
        ? <div className="live-search"><FocusableInput focusKey="live:search" label="Search channels or number" placeholder="Channel name or number" value={search} onChange={setSearch} inputMode="search" /></div>
        : <GlassIconButton focusKey="live:search-open" size="sm" icon="search" label="Search channels" tip="Search" onEnter={() => setSearchOpen(true)} testId="live-search-open" />}
      {/* The one ×: it clears the search. A group or Favorites is left by choosing All. */}
      {search !== '' && <GlassIconButton focusKey="live:search-clear" size="sm" icon="x" label="Clear search" onEnter={clearSearch} />}
      <GlassIconButton focusKey="live:options" size="sm" icon="filter" label="Options" className={notes.length ? 'live-changed' : undefined} expanded={optionsOpen} popup="dialog"
        onEnter={() => setOptionsOpen(true)} testId="live-options" />
    </div>
  </>
  const views = [{ id: 'guide', label: 'Guide' }, { id: 'whatson', label: phone ? 'On now' : "What's On", ariaLabel: "What's On", testId: 'live-view-whatson' }, { id: 'channels', label: 'Channels' }]
  if (!saved.ready) return <div className="live-screen px-live" data-testid="live">
    <h1 className="sr-only">Live TV</h1>
    <AmbientBackdrop seed="Live TV" />
    <ScreenTop><span className="px-title">Live TV</span></ScreenTop>
    {saved.error ? <div className="ds-empty" role="alert">
      <span className="ds-empty-icon ds-empty-icon-alert" aria-hidden="true"><Icon name="alert" /></span>
      <p className="muted">{saved.error}</p>
      <FocusGroup className="ds-empty-actions"><Button focusKey="live:retry-prefs" primary icon="refresh" onEnter={() => void saved.retry()}>Retry</Button></FocusGroup>
    </div>
      : <><p role="status" className="sr-only">Loading saved filters…</p><HeroSkeleton /><ListSkeleton count={7} className="live-skel" /></>}
  </div>
  // Up from the channels, the guide's hero or What's On arrives on the view pills; the groups are a column at the left.
  const upKey = 'live:view'
  return <div className="live-screen px-live" data-testid="live" data-view={view}>
    {!phone && <h1 className="sr-only">Live TV</h1>}
    {view === 'channels' && <AmbientBackdrop seed="Live TV" />}
    <FocusGroup focusKey="live:filters" className="live-head" preferred="live:view" data-testid="live-head">
      <ScreenTop tools={tools} className="live-bar">
        {phone && <h1 className="px-title">Live TV</h1>}
        <PillTabs focusKey="live:view" role="group" label="Live TV view" tabs={views} value={view} onChange={(v) => setView(v as LiveView)} />
      </ScreenTop>
      {saved.error && <p className="label" role="alert">{saved.error}</p>}
      {groups.error && <p role="status" className="muted">Groups could not load. You can still search channels.</p>}
    </FocusGroup>
    {view === 'guide' && wide && <div ref={setSide} className="live-hero-slot" />}
    {lineupOpen && <ChannelLineup onClose={() => { setLineupOpen(false); setOptionsOpen(true) }} />}
    <Modal open={optionsOpen} onClose={() => setOptionsOpen(false)} title="Options" firstFocusKey="guide:scheduled" variant="sheet" testId="live-options-sheet">
      <section className="lib-filter-group"><h3 className="lib-filter-head">The guide lists</h3>
        <FocusGroup focusKey="live:schedules" className="lib-chips" role="group" label="Guide channels">
          <Chip focusKey="guide:scheduled" pressed={scheduledOnly} onEnter={() => setScheduledOnly(true)}>With schedules</Chip>
          <Chip focusKey="guide:all-channels" pressed={!scheduledOnly} onEnter={() => setScheduledOnly(false)}>All channels</Chip>
        </FocusGroup>
      </section>
      {/* a row with a single choice is not shown */}
      {languageOffered && <section className="lib-filter-group"><h3 className="lib-filter-head">Language</h3><LanguageFilter scope="live" value={lang} onChange={setLang} /></section>}
      {regionOffered && <section className="lib-filter-group"><h3 className="lib-filter-head">Region</h3>
        <FocusGroup focusKey="live:regions" className="lib-chips" role="group" label="Region">
          <Chip focusKey="live:country:US" pressed={country === 'US'} onEnter={() => setCountry('US')}>United States</Chip>
          <Chip focusKey="live:country:all" pressed={country === 'all'} onEnter={() => setCountry('all')}>All regions</Chip>
          <Chip focusKey="live:country:und" pressed={country === 'und'} onEnter={() => setCountry('und')}>Unknown region</Chip>
        </FocusGroup>
      </section>}
      {sourceOptions.length > 2 && <section className="lib-filter-group"><h3 className="lib-filter-head">Source</h3>
        <FocusGroup focusKey="live:sources" className="lib-chips"><CatalogPicker scope="live:source" label="Source" value={source} options={sourceOptions} onChange={setSource} /></FocusGroup>
      </section>}
      <section className="lib-filter-group"><h3 className="lib-filter-head">Channels</h3>
        <FocusGroup focusKey="live:lineup-group" className="lib-chips">
          <Button focusKey="live:lineup" className="btn-chip" icon="list" onEnter={() => { setOptionsOpen(false); setLineupOpen(true) }}>My channel lineup</Button>
        </FocusGroup>
      </section>
      <FocusGroup focusKey="live:options-actions" className="lib-actions lib-filter-actions">
        <Button focusKey="live:options:done" primary onEnter={() => setOptionsOpen(false)}>Done</Button>
      </FocusGroup>
    </Modal>
    <div className="live-body" data-view={view} data-phone={phone || undefined}>
      {view !== 'whatson' && <FocusGroup focusKey="live:groups" className={phone ? 'chip-scroll' : 'px-list live-cats'} role="group" label="Channel groups" preferred={favOnly ? 'live:fav' : `live:group:${chipInRow ? chip!.id : 'all'}`}>
        <Focusable focusKey="live:group:all" className={rowClass} role="button" aria-pressed={!group && !favOnly} onEnter={() => pick('')}>All</Focusable>
        <Focusable focusKey="live:fav" className={rowClass} role="button" aria-pressed={favOnly} onEnter={() => pick('', !favOnly)} data-testid="live-fav-filter">Favorites</Focusable>
        {chipGroups.map((g) => {
          const below = childrenOf(g)
          return below.length
            ? <ChipMenu key={g.id} focusKey={`live:group:${g.id}`} name={g.name} value={group} all={{ id: g.id, label: `All ${g.name}`, count: g.channel_count }}
              options={below.map((c) => ({ id: c.id, label: c.name, count: c.channel_count }))} onChange={(id) => pick(id)} />
            : <Focusable key={g.id} focusKey={`live:group:${g.id}`} className={rowClass} role="button" aria-pressed={group === g.id} onEnter={() => pick(g.id)}><span className="truncate">{g.name}</span></Focusable>
        })}
        {topGroups.length > GROUP_CHIPS && <CatalogPicker scope="live:category" label="More groups" value={group} options={[{ id: '', label: 'All groups' }, ...shownGroups.map((g) => ({ id: g.id, label: g.path, count: g.channel_count }))]} onChange={(id) => pick(id)} />}
        {!groups.data && !groups.error && <ListSkeleton count={6} />}
      </FocusGroup>}
      {view === 'guide' ? <Suspense fallback={<GuideSkeleton />}>
        <Guide filters={listed} scheduledOnly={scheduledOnly} onShowAll={() => setScheduledOnly(false)} selectedChannelId={focusedId} onSelectChannel={setFocusedId}
          wide={wide} detailsSlot={side} upKey={wide ? 'guide:details' : upKey} leftKey="live:groups" onTotal={setTotal} />
      </Suspense> : view === 'whatson' ? <WhatsOn filters={filters} groups={topGroups.slice(0, 8)} upKey={upKey} onTotal={setTotal} />
        : <Channels filters={listed} selectedChannelId={focusedId} onSelectChannel={setFocusedId} upKey={upKey} emptyKey={search ? 'live:search' : 'live:group:all'} onTotal={setTotal} phone={phone}
        empty={<Empty icon="tv" title="No channels match" hint={languageOffered ? 'Clear the group or search, or choose All languages to include other and unknown languages.' : 'Clear the group or search to see every channel.'}><Button focusKey="live:empty-reset" onEnter={reset}>Clear filters</Button>{languageOffered && <Button focusKey="live:empty-all" onEnter={() => { reset(); setLang('all') }}>All languages</Button>}</Empty>} />}
    </div>
  </div>
}
