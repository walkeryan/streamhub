import { useEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react'
import { useQueries, useQuery } from '@tanstack/react-query'
import { z } from 'zod'
import { useProfilePreference } from '../api/profilePreferences'
import { api, unwrap } from '../api/client'
import { useCreateRecordingRule, useDeleteRecording, useRecordings } from '../api/hooks'
import { useCan } from '../api/me'
import type { components } from '../api/schema'
import type { Recording } from '../api/types'
import { DvrSchedule } from '../recordings/DvrPlan'
import { LiveAlternatives } from '../player/LiveAlternatives'
import { Button, Chip, ErrorState, GlassIconButton, HRow, Icon, Modal, SectionHeader, SkeletonRow } from '../ds'
import { LogoBlock } from '../components/ui'
import { LanguageFilter } from '../components/LanguageFilter'
import { Popover } from '../components/ChipMenu'
import { FocusGroup, Focusable, FocusableInput, type FocusableHandle } from '../nav/Focusable'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { useGo, useRestoreFocus } from '../nav/back'
import { useHistoryState } from '../nav/historyState'
import { RecordingBadge } from '../recordings/RecordingBadge'
import { recordingOf } from '../lib/recordings'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { LANG_NAMES, cn, fmtTime, useDebounced, useNow } from '../lib/util'
import { MatchupArt, MatchupCard, MatchupTitle, matchupSpeech, matchupTitle } from './SportsMatchup'
import { AmbientBackdrop, CardRowsSkeleton, Hero, HeroSkeleton, ScreenTop, leftOf, useSettled } from '../ds/Plex'
import { usePhone } from '../lib/layout'
import '../styles/px-sports.css'

type Event = components['schemas']['SportsEvent']
type Feed = components['schemas']['SportsEventFeed']
type EventsPage = components['schemas']['SportsEventsPage']
type Network = components['schemas']['SportsChannel']
type NetworksPage = components['schemas']['SportsChannelsPage']

const PAGE = 100
// One sport's row: enough to scroll through a Saturday's slate; the rest is a "See all" away.
const ROW = 40
const NETWORKS = 24
// Days are the viewer's own: the server is told the zone, and every time is shown on the local clock.
const ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
const two = (n: number) => String(n).padStart(2, '0')
const dayOf = (at: number | string | Date) => { const d = new Date(at); return `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}` }
const dateOf = (day: string) => { const [y, m, d] = day.split('-').map(Number); return new Date(y!, m! - 1, d!) }
const moveDay = (day: string, delta: number) => { const d = dateOf(day); d.setDate(d.getDate() + delta); return dayOf(d) }
const dayLabel = (day: string, today: string) => day === today ? 'Today' : day === moveDay(today, 1) ? 'Tomorrow' : dateOf(day).toLocaleDateString([], { weekday: 'long', month: 'short', day: 'numeric' })
const isLive = (event: Event, now: number) => event.kind !== 'channel' && Date.parse(event.start) <= now && now < Date.parse(event.stop)
const isAhead = (event: Event, now: number) => event.kind !== 'channel' && Date.parse(event.start) > now
const cardKey = (event: Event) => `sports:event:${event.id}`
const channelLine = (feeds: Feed[]) => feeds.length === 1 ? `${feeds[0]!.channel_name}${feeds[0]!.channel_number ? ` · Ch ${feeds[0]!.channel_number}` : ''}` : `${feeds.length} channels`
/** The household's recording of an event, on whichever of its channels it was scheduled. */
const recordingFor = (recordings: Recording[] | undefined, event: Event) => event.feeds.map((feed) => recordingOf(recordings, { channel_id: feed.channel_id, start: feed.programme_start ?? event.start })).find(Boolean)
const filterSchema = z.object({ language: z.string().max(256), sport: z.string().max(256) })
// The classifier's names, as a row or chip reads them.
const SPORT_LABELS: Record<string, string> = { 'American football': 'Football', Football: 'Other football', 'Combat sports': 'Boxing & UFC', Motorsport: 'Racing', Sports: 'More sports' }
const sportLabel = (sport: string) => SPORT_LABELS[sport] ?? sport
const hueOf = (text: string) => [...text].reduce((h, c) => (h * 31 + c.charCodeAt(0)) >>> 0, 7) % 360
/** A listing that names its two sides is a game; one that names neither ("College Football", "NFL Tonight") is only a label. */
const sided = (event: Event) => !!event.home && !!event.away
/** A row's order: games we know the sides of first, each day in time order. */
// A sport's row leads with its live games in the hub's order (networks' games first), then what is to come.
// Live or to come, a game with two sides is ahead of a label: the next real game is never pushed off the screen by one.
const rowOrder = (now: number) => (a: Event, b: Event) => {
  const live = Number(!isLive(a, now)) - Number(!isLive(b, now))
  const label = Number(!sided(a)) - Number(!sided(b))
  if (live || isLive(a, now)) return live || label
  return dayOf(a.start).localeCompare(dayOf(b.start)) || label || Number(!a.matchup) - Number(!b.matchup) || Date.parse(a.start) - Date.parse(b.start)
}
/** The Replays row: what is on now, then what is to come, in time order. */
const replayOrder = (now: number) => (a: Event, b: Event) => Number(!isLive(a, now)) - Number(!isLive(b, now)) || Date.parse(a.start) - Date.parse(b.start)
/** This screen is live sport: a replay an older server still sends among the games is left out (replays have their own row). */
const liveSport = (page: EventsPage | undefined) => (page?.events ?? []).filter((event) => !event.replay)
const validateFilters = (raw: unknown) => { const parsed = filterSchema.safeParse(raw); return parsed.success ? parsed.data : null }

export function Sports() {
  const profileId = useSession((s) => s.profile?.id)
  return <SportsScreen key={profileId} />
}

/**
 * Live games first, then what is coming, then replays in a row of their own, then the always-on networks. One press plays: a live game
 * on one channel starts at once, one on several asks which, and a game still to come offers its
 * time and, where this profile may record, the recorder.
 */
function SportsScreen() {
  const profile = useSession((s) => s.profile)
  const go = useGo()
  const saved = useProfilePreference('sportsFilters.v1', { language: profile?.languages.length ? 'mine' : 'eng', sport: '' }, validateFilters)
  const { language, sport } = saved.value
  const setLanguage = (language: string) => saved.update((v) => ({ ...v, language }))
  const setSport = (sport: string) => saved.update((v) => ({ ...v, sport }))
  const now = useNow(15_000)
  const today = dayOf(now)
  const [search, setSearch] = useHistoryState('sports:search', '')
  const [picked, setDate] = useHistoryState('sports:date', today)
  // A day that has passed has nothing left to offer: the screen never lists what is over.
  const date = picked < today ? today : picked
  const [page, setPage] = useHistoryState('sports:page', 0)
  const [filtersOpen, setFiltersOpen] = useState(false)
  const [picker, setPicker] = useState<Event | null>(null)
  const opener = useRef<string | null>(null)
  const [sheet, setSheet] = useState<Event | null>(null)
  // On a TV the game in focus is described in the hero above the rows, once focus rests (~120 ms).
  const phone = usePhone()
  const [focusedGame, setFocusedGame] = useState<Event | null>(null)
  const [interacted, setInteracted] = useState(false)
  useEffect(() => {
    const mark = () => setInteracted(true)
    window.addEventListener('keydown', mark, true)
    window.addEventListener('pointerdown', mark, true)
    window.addEventListener('pointermove', mark, true)
    return () => { window.removeEventListener('keydown', mark, true); window.removeEventListener('pointerdown', mark, true); window.removeEventListener('pointermove', mark, true) }
  }, [])
  const term = useDebounced(search, 300)
  const languages = language === 'mine' ? profile?.languages.join(',') || 'all' : language
  const filter = `${profile?.id}|${languages}|${sport}|${term}|${date}`
  const [previousFilter, setPreviousFilter] = useState(filter)
  if (previousFilter !== filter) { setPreviousFilter(filter); setPage(0); setPicker(null); setSheet(null) }
  const q = useQuery({
    queryKey: ['sports', profile?.id, 'events', filter, page],
    enabled: saved.ready && !!profile,
    // Today's page runs into tomorrow, so an evening visit still has something to come.
    queryFn: ({ signal }) => unwrap<EventsPage>(api.GET('/sports/events', { signal, params: { query: {
      date, timezone: ZONE, days: date === today ? 2 : 1, status: 'active', language: languages,
      sport: sport || undefined, replays: false, q: term || undefined, limit: PAGE, offset: page * PAGE,
    } } })),
    staleTime: 15_000, refetchInterval: 30_000,
  })
  const networks = useQuery({
    queryKey: ['sports', profile?.id, 'channels', languages, term],
    enabled: saved.ready && !!profile,
    queryFn: ({ signal }) => unwrap<NetworksPage>(api.GET('/sports/channels', { signal, params: { query: { language: languages, q: term || undefined, limit: NETWORKS } } })),
    staleTime: 60_000, refetchInterval: 60_000,
  })
  // With no sport picked and nothing searched, the screen is rows of tiles: Live now, then one row per
  // sport, busiest first. Each row asks for its own sport's games so a busy sport cannot crowd out the rest.
  const rowsView = !sport && !term
  // Live now asks for live games alone. A busy afternoon has more live listings than one page of the
  // whole day, and the big game used to fall off the end of it.
  const liveRow = useQuery({
    queryKey: ['sports', profile?.id, 'live-row', `${profile?.id}|${languages}|${date}`],
    enabled: saved.ready && !!profile && rowsView && date === today,
    queryFn: ({ signal }) => unwrap<EventsPage>(api.GET('/sports/events', { signal, params: { query: {
      date, timezone: ZONE, days: 1, status: 'live', language: languages, replays: false, limit: ROW, offset: 0,
    } } })),
    staleTime: 15_000, refetchInterval: 30_000,
  })
  const rowSports = rowsView ? [...(q.data?.sports ?? [])].sort((a, b) => Number(a.name === 'Sports') - Number(b.name === 'Sports') || b.count - a.count).map((entry) => entry.name) : []
  const rows = useQueries({ queries: rowSports.map((name) => ({
    queryKey: ['sports', profile?.id, 'row', `${profile?.id}|${languages}|${date}`, name],
    enabled: saved.ready && !!profile,
    queryFn: ({ signal }: { signal: AbortSignal }) => unwrap<EventsPage>(api.GET('/sports/events', { signal, params: { query: {
      date, timezone: ZONE, days: date === today ? 2 : 1, status: 'active', language: languages, sport: name, replays: false, limit: ROW, offset: 0,
    } } })),
    staleTime: 30_000, refetchInterval: 60_000,
  })) })
  // Replays are asked for apart, for the same day, language, sport and search, and shown in one row under the games.
  const replayRow = useQuery({
    queryKey: ['sports', profile?.id, 'replays', filter],
    enabled: saved.ready && !!profile,
    queryFn: ({ signal }) => unwrap<EventsPage>(api.GET('/sports/events', { signal, params: { query: {
      date, timezone: ZONE, days: date === today ? 2 : 1, status: 'replay', language: languages,
      sport: sport || undefined, q: term || undefined, limit: ROW, offset: 0,
    } } })),
    staleTime: 15_000, refetchInterval: 30_000,
  })
  const recordings = useRecordings(useCan('recordings'), false)
  const recordable = !!recordings.data?.enabled && recordings.data.can_schedule !== false
  const data = q.data
  const events = liveSport(data)
  const onAir = date === today ? events.filter((event) => isLive(event, now)) : []
  const confirmed = (event: Event) => !!event.live_evidence && !event.replay && isLive(event, now)
  const live = onAir.filter(confirmed)
  const unconfirmed = onAir.filter(event => !confirmed(event))
  // Until its own answer comes, Live now shows what the day's page already knows to be live.
  const liveTiles = liveRow.data ? liveSport(liveRow.data).filter(confirmed) : live
  // Another day's page still overlaps a late game of the evening before; that game belongs to its own day.
  const ahead = events.filter((event) => isAhead(event, now) && dayOf(event.start) >= date)
  const gameChannels = date === today ? events.filter((event) => event.kind === 'channel') : []
  const days = [...new Set(ahead.map((event) => dayOf(event.start)))].sort()
  const sportRows = rowSports.map((name, index) => {
    const result = rows[index]?.data
    const games = liveSport(result).filter(event =>
      date === today && isLive(event, now) || isAhead(event, now) && dayOf(event.start) >= date
    ).sort(rowOrder(now))
    return { name, games, total: result?.total ?? 0 }
  })
  const replays = (replayRow.data?.events ?? []).filter(event =>
    event.replay && (date === today && isLive(event, now) || isAhead(event, now) && dayOf(event.start) >= date)
  ).sort(replayOrder(now))
  const firstLive = rowsView ? liveTiles[0] : live[0]
  const firstRow = sportRows.find(row => row.games.length)
  const firstOther = !rowsView ? ahead[0] : undefined
  const fallback = firstLive ? cardKey(firstLive)
    : unconfirmed[0] ? `${cardKey(unconfirmed[0])}:airing`
    : firstRow ? `${cardKey(firstRow.games[0]!)}:${firstRow.name}`
    : firstOther ? cardKey(firstOther)
    : gameChannels[0] ? cardKey(gameChannels[0]) : 'sports:sport'
  const shownGame = useSettled(focusedGame)
  // Before anything is focused (or once the focused game has gone), the hero shows the first game on the screen.
  const heroFallback = firstLive ?? unconfirmed[0] ?? firstRow?.games[0] ?? firstOther ?? null
  const waitingForFirstRow = rowsView && !firstLive && !unconfirmed.length && !firstRow && rows.some(row => row.isPending)
  useEffect(() => {
    if (!saved.ready || data || interacted) return
    const frame = requestAnimationFrame(() => setFocus('sports:sport'))
    return () => cancelAnimationFrame(frame)
  }, [saved.ready, data, interacted])
  useRestoreFocus(saved.ready && !!data && !waitingForFirstRow && !interacted, fallback)
  if (data && page > Math.max(0, Math.ceil(data.total / PAGE) - 1)) setPage(Math.max(0, Math.ceil(data.total / PAGE) - 1))

  const watch = async (channelId: string, from?: Event) => {
    // Back from the player returns to the game that was chosen, not to a row of a closed picker.
    // Navigation remembers the focused key, and a focus change is queued: wait for it.
    if (from) { setPicker(null); await setFocus(opener.current && doesFocusableExist(opener.current) ? opener.current : cardKey(from)) }
    go(`/play/${encodeURIComponent(channelId)}`)
  }
  // A game that ends while its channels are being chosen is no longer offered.
  const pickerOver = !!picker && picker.kind !== 'channel' && !isLive(picker, now)
  useEffect(() => { if (pickerOver) setPicker(null) }, [pickerOver])
  // A game leaves the screen when it ends, or when a filter changes. If it held the focus, a remote
  // would have nowhere to move from.
  useEffect(() => {
    // Focus changes are queued, and a closing sheet hands focus back to its opener first: look afterwards.
    const id = window.setTimeout(() => {
      const key = getCurrentFocusKey()
      if (key?.startsWith('sports:') && !doesFocusableExist(key) && !document.querySelector('.scrim')) void setFocus(fallback)
    }, 80)
    return () => window.clearTimeout(id)
  })
  const open = (event: Event) => {
    opener.current = getCurrentFocusKey() ?? null
    if (isAhead(event, Date.now())) setSheet(event)
    else if (event.feeds.length === 1) void watch(event.feeds[0]!.channel_id)
    else if (event.feeds.length > 1) setPicker(event)
  }

  if (!saved.ready) return <div className="page-pad sports px-sports" data-testid="sports">
    <ScreenTop className="sports-top"><h1 className="px-title">Sports</h1></ScreenTop>
    {saved.error ? <div className="ds-empty" role="alert">
      <span className="ds-empty-icon ds-empty-icon-alert" aria-hidden="true"><Icon name="alert" /></span>
      <p className="muted">{saved.error}</p>
      <FocusGroup className="ds-empty-actions"><Button focusKey="sports:retry-prefs" primary icon="refresh" onEnter={() => void saved.retry()}>Retry</Button></FocusGroup>
    </div>
      : <><p role="status" className="label">Loading saved filters…</p>{phone ? <div className="sports-skel"><SkeletonRow layout="landscape" count={4} /></div> : <><HeroSkeleton /><CardRowsSkeleton rows={1} count={5} /></>}</>}
  </div>
  const counts = data?.sports ?? []
  const total = counts.reduce((sum, entry) => sum + entry.count, 0)
  const languageLabel = language === 'mine' ? null : language === 'all' ? 'All languages' : LANG_NAMES[language] ?? language
  const hero = shownGame ?? heroFallback
  return <div className="page-pad sports px-sports" data-testid="sports">
    {!phone && <AmbientBackdrop seed="Sports" steady />}
    <ScreenTop className="sports-top" tools={<div className="sports-tools">
        {(search || languageLabel) && <p className="label truncate" data-testid="sports-filter-summary">{[search && `“${search}”`, languageLabel].filter(Boolean).join(' · ')}</p>}
        <GlassIconButton focusKey="sports:filters" icon="search" label="Search and language" className={search || languageLabel ? 'sports-changed' : undefined}
          expanded={filtersOpen} popup="dialog" onEnter={() => setFiltersOpen(true)} testId="sports-filters" />
      </div>}>
      <h1 className="px-title">Sports</h1>
    </ScreenTop>
    {!phone && <div className="sports-hero">
      {hero ? <Hero title={hero.matchup ? matchupTitle(hero.matchup) : hero.title} live={isLive(hero, now) && hero.live_evidence && !hero.replay} testId="sports-hero"
        facts={[
          isLive(hero, now) ? (hero.replay ? 'Replay' : hero.live_evidence ? `Started ${fmtTime(hero.start)}` : 'On now') : `${dayLabel(dayOf(hero.start), today)} ${fmtTime(hero.start)}`,
          isLive(hero, now) && leftOf(hero.stop, now),
          sportLabel(hero.sport),
          channelLine(hero.feeds),
        ]}
        synopsis={isLive(hero, now) ? (hero.feeds.length > 1 ? `On ${hero.feeds.length} channels: OK asks which one to watch.` : 'OK watches it now.') : 'OK shows when it starts and, where recording is on, records it.'} />
        : q.isPending ? <HeroSkeleton /> : null}
    </div>}
    <div className="sports-bar">
      <SportMenu sport={sport} counts={counts} total={total} counted={!!data} onChange={setSport} />
      <FocusGroup focusKey="sports:days" className={cn('sports-days', !phone && 'px-chips')} role="group" label="Day">
        <Chip focusKey="sports:day:today" pressed={date === today} onEnter={() => setDate(today)}>Today</Chip>
        <Chip focusKey="sports:day:tomorrow" pressed={date === moveDay(today, 1)} onEnter={() => setDate(moveDay(today, 1))}>Tomorrow</Chip>
        <GlassIconButton focusKey="sports:day:prev" size="sm" icon="chevL" label="Previous day" disabled={date <= today} onEnter={() => setDate(moveDay(date, -1))} />
        <GlassIconButton focusKey="sports:day:next" size="sm" icon="chevR" label="Next day" onEnter={() => setDate(moveDay(date, 1))} />
        {date > moveDay(today, 1) && <span className="label" data-testid="sports-date">{dayLabel(date, today)}</span>}
      </FocusGroup>
    </div>
    {saved.error && <p className="lib-alert" role="alert">{saved.error}</p>}
    {q.error ? <ErrorState error={q.error} onRetry={() => void q.refetch()} /> : q.isPending ? (phone ? <div className="sports-skel"><SkeletonRow layout="landscape" count={4} /><SkeletonRow layout="landscape" count={4} /></div> : <CardRowsSkeleton rows={2} count={5} testId="sports-loading" />) : data && <>
      {rowsView ? <>
        {date === today && <section className="sports-section" aria-label="Live now" data-testid="sports-live">
          <SectionHeader title="Live now" />
          {liveTiles.length ? <HRow focusKey="sports:live" className="sports-tiles" label="Live games">
            {liveTiles.map((event) => <GameTile key={event.id} event={event} now={now} today={today} recordings={recordings.data?.recordings} onOpen={open} onFocus={setFocusedGame} />)}
          </HRow> : <p className="sports-quiet" role="status">No confirmed live games right now.{ahead[0] ? ` Next: ${ahead[0].title} ${dayOf(ahead[0].start) === today ? '' : `${dayLabel(dayOf(ahead[0].start), today).toLowerCase()} `}at ${fmtTime(ahead[0].start)}.` : ''}</p>}
        </section>}
        {unconfirmed.length > 0 && <section className="sports-section" aria-label="Also on now" data-testid="sports-also-on">
        <SectionHeader title="Also on now" />
        <HRow focusKey="sports:airing" className="sports-tiles" label="Also on now">
          {unconfirmed.map(event => <GameTile key={event.id} event={event} now={now} today={today} recordings={recordings.data?.recordings} onOpen={open} onFocus={setFocusedGame} row="airing" />)}
        </HRow>
      </section>}
        {sportRows.map(({ name, games, total }) => {
          if (!games.length) return null
          const label = sportLabel(name)
          return <section key={name} className="sports-section" aria-label={label} data-testid="sports-row" data-sport={name}>
            <SectionHeader title={label} />
            <HRow focusKey={`sports:row:${name}`} className="sports-tiles" label={label}>
              {games.map((event) => <GameTile key={event.id} event={event} now={now} today={today} recordings={recordings.data?.recordings} onOpen={open} onFocus={setFocusedGame} row={name} />)}
              {total > games.length && <Focusable focusKey={`sports:more:${name}`} className="sports-tile sports-more tile-more fx-flat" data-testid="sports-see-all" label={`See all ${label}`} onEnter={() => setSport(name)}>
                <Icon name="chevR" />
                <span className="sports-more-text">See all</span>
                <span className="label">{total} {label.toLowerCase()} listings</span>
              </Focusable>}
            </HRow>
          </section>
        })}
        {!days.length && <section className="sports-section" aria-label="Coming up" data-testid="sports-upcoming">
          <p className="sports-quiet" role="status">{date === today ? 'Nothing more is listed for today or tomorrow.' : `No games are listed for ${dayLabel(date, today)}.`}</p>
        </section>}
      </> : <>
      {date === today && <section className="sports-section" aria-label="Live now" data-testid="sports-live">
        <SectionHeader title="Live now" />
        {live.length ? <FocusGroup focusKey="sports:live" className="sports-grid sports-event-grid" label="Live games">
          {live.map((event) => {
            const badge = <span className={event.live_evidence && !event.replay ? 'badge ds-pill-live' : 'badge'}>{event.replay ? 'Replay' : event.live_evidence ? 'LIVE' : 'On now'}</span>
            const where = event.feeds.length === 1 ? `on ${event.feeds[0]!.channel_name}` : `${event.feeds.length} channels`
            const state = event.replay ? 'replay' : event.live_evidence ? 'live' : 'on now'
            // A football game with both sides known is a matchup card; the remote moves over it like any other card.
            return event.matchup
              ? <Focusable key={event.id} focusKey={cardKey(event)} className="sports-card sports-matchup fx-flat" data-testid="sports-listing" data={{ kind: 'live', matchup: true }}
                label={`Watch ${matchupSpeech(event, event.matchup)}, ${event.sport}, ${state}, ${where}`} onEnter={() => open(event)}>
                <MatchupCard event={event} matchup={event.matchup} badge={badge} channel={channelLine(event.feeds)} />
              </Focusable>
              : <Focusable key={event.id} focusKey={cardKey(event)} className="sports-card fx-flat" data-testid="sports-listing" data={{ kind: 'live' }}
                label={`Watch ${event.title}, ${event.sport}, ${event.live_evidence ? 'live' : 'on now'}, ${where}`} onEnter={() => open(event)}>
                <span className="sports-card-top">
                  {badge}
                  {event.feeds.some((feed) => feed.quality) && <span className="badge">{event.feeds.find((feed) => feed.quality)!.quality}</span>}
                  <span className="label truncate sports-card-sport">{event.sport}</span>
                </span>
                <span className="sports-card-title">{event.title}</span>
                <span className="label truncate">{channelLine(event.feeds)}</span>
                <span className="label">Started {fmtTime(event.start)}</span>
              </Focusable>
          })}
        </FocusGroup> : <p className="sports-quiet" role="status">No confirmed live games right now.{ahead[0] ? ` Next: ${ahead[0].title} ${dayOf(ahead[0].start) === today ? '' : `${dayLabel(dayOf(ahead[0].start), today).toLowerCase()} `}at ${fmtTime(ahead[0].start)}.` : ''}</p>}
      </section>}
      {unconfirmed.length > 0 && <section className="sports-section" aria-label="Also on now" data-testid="sports-also-on">
        <SectionHeader title="Also on now" />
        <HRow focusKey="sports:airing" className="sports-tiles" label="Also on now">
          {unconfirmed.map(event => <GameTile key={event.id} event={event} now={now} today={today} recordings={recordings.data?.recordings} onOpen={open} onFocus={setFocusedGame} row="airing" />)}
        </HRow>
      </section>}
      <section className="sports-section" aria-label="Coming up" data-testid="sports-upcoming">
        <SectionHeader title="Coming up" />
        {!days.length && <p className="sports-quiet" role="status">{date === today ? 'Nothing more is listed for today or tomorrow.' : `No games are listed for ${dayLabel(date, today)}.`}{sport ? ' Try All sports.' : ''}</p>}
        {days.map((day) => <FocusGroup key={day} focusKey={`sports:day-list:${day}`} className="sports-list" role="group" label={dayLabel(day, today)}>
          <h3 className="label sports-day-head">{dayLabel(day, today)}</h3>
          {ahead.filter((event) => dayOf(event.start) === day).map((event) => <Focusable key={event.id} focusKey={cardKey(event)} className={cn('sports-row fx-flat', event.matchup && 'sports-row-matchup')} data-testid="sports-listing" data={{ kind: 'upcoming' }}
            label={`${event.matchup ? matchupTitle(event.matchup) : event.title}, ${event.sport}, ${dayLabel(day, today)} at ${fmtTime(event.start)}`} onEnter={() => open(event)}>
            <span className="sports-row-time">{fmtTime(event.start)}</span>
            {event.matchup && <MatchupArt matchup={event.matchup} className="matchup-thumb" />}
            <span className="sports-row-main">
              <span className="sports-row-title truncate">{event.matchup ? <MatchupTitle matchup={event.matchup} /> : event.title}</span>
              <span className="label truncate">{event.sport} · {channelLine(event.feeds)}</span>
            </span>
            <RecordingBadge state={recordingFor(recordings.data?.recordings, event)?.state} short />
          </Focusable>)}
        </FocusGroup>)}
      </section>
      </>}
      {data.total > PAGE && <FocusGroup focusKey="sports:pages" className="sports-pages">
        <GlassIconButton focusKey="sports:prev" size="sm" icon="chevL" label="Previous" tip="Previous page" disabled={!page} onEnter={() => setPage(page - 1)} />
        <span className="label">Page {page + 1} of {Math.ceil(data.total / PAGE)}</span>
        <GlassIconButton focusKey="sports:next" size="sm" icon="chevR" label="Next" tip="Next page" disabled={(page + 1) * PAGE >= data.total} onEnter={() => setPage(page + 1)} />
      </FocusGroup>}
      {data.truncated && <p className="label" role="status">This is a partial list. Pick a sport or search to narrow it.</p>}
    </>}
    {replays.length > 0 && <section className="sports-section" aria-label="Replays" data-testid="sports-replays">
      <SectionHeader title="Replays" />
      <HRow focusKey="sports:replays" className="sports-tiles" label="Replays">
        {replays.map(event => <GameTile key={event.id} event={event} now={now} today={today} recordings={recordings.data?.recordings} onOpen={open} onFocus={setFocusedGame} row="replays" />)}
      </HRow>
    </section>}
    {(gameChannels.length > 0 || !!networks.data?.channels.length) && <section className="sports-section" aria-label="Sports channels" data-testid="sports-channels">
      <SectionHeader title="Sports channels" />
      <HRow focusKey="sports:channels" className="sports-tiles sports-chan-row" label="Sports channels">
        {gameChannels.map((event) => <Focusable key={event.id} focusKey={cardKey(event)} className="sports-chan fx-flat" data-testid="sports-channel" data={{ kind: 'game' }}
          label={`Watch ${event.title}, ${channelLine(event.feeds)}`} onEnter={() => open(event)}>
          <LogoBlock name={event.league ?? event.title} />
          <span className="sports-row-main">
            <span className="sports-row-title truncate">{event.title}</span>
            <span className="label truncate">{channelLine(event.feeds)}</span>
          </span>
          {event.feeds.some((feed) => feed.quality) && <span className="badge">{event.feeds.find((feed) => feed.quality)!.quality}</span>}
        </Focusable>)}
        {networks.data?.channels.map((channel: Network) => <Focusable key={channel.channel_id} focusKey={`sports:channel:${channel.channel_id}`} className="sports-chan fx-flat" data-testid="sports-channel" data={{ kind: 'network' }}
          label={`Watch ${channel.channel_name}${channel.now ? `, now ${channel.now.title}` : ''}`} onEnter={() => void watch(channel.channel_id)}>
          <LogoBlock name={channel.channel_name} logo={channel.logo} />
          <span className="sports-row-main">
            <span className="sports-row-title truncate">{channel.channel_name}</span>
            <span className="label truncate">Ch {channel.channel_number}{channel.now ? ` · Now: ${channel.now.title}` : ''}</span>
          </span>
          {channel.quality && <span className="badge">{channel.quality}</span>}
        </Focusable>)}
      </HRow>
      {(networks.data?.total ?? 0) > NETWORKS && <p className="label">Showing {NETWORKS} of {networks.data!.total.toLocaleString()} sports channels. Search to find another, or browse them in Live TV.</p>}
    </section>}
    <SportsLibrary language={languages} sport={sport} term={term} />

    <Modal open={filtersOpen} onClose={() => setFiltersOpen(false)} title="Search and language" firstFocusKey="sports:search" variant="sheet" testId="sports-filter-panel">
      <FocusableInput focusKey="sports:search" label="Search games, teams or channels" value={search} onChange={setSearch} placeholder="Team, game or channel" />
      <LanguageFilter scope="sports" value={language} onChange={setLanguage} />
      {(saved.error || saved.saving) && <p className="label" role="status">{saved.error ?? 'Saving…'}</p>}
      <FocusGroup focusKey="sports:filters:actions" className="flex gap-2 flex-wrap">
        <Button focusKey="sports:filters:done" primary onEnter={() => setFiltersOpen(false)}>Done</Button>
        {search && <Button focusKey="sports:filters:clear" ghost onEnter={() => setSearch('')}>Clear search</Button>}
      </FocusGroup>
    </Modal>
    <Modal open={!!picker} onClose={() => setPicker(null)} title={picker?.title ?? ''} firstFocusKey={picker ? `sports:feed:${picker.feeds[0]?.channel_id}` : 'sports:feeds:close'} variant="sheet" testId="sports-picker">
      {picker && <>
        <p className="ds-meta">{picker.kind === 'channel' ? picker.sport : `${picker.sport} · Started ${fmtTime(picker.start)}`} · Choose a channel</p>
        <FocusGroup focusKey="sports:feeds" className="sports-list" role="group" label="Channels">
          {picker.feeds.map((feed) => <Focusable key={feed.channel_id} focusKey={`sports:feed:${feed.channel_id}`} className="sports-feed fx-flat" data-testid="sports-feed"
            label={`Watch on ${feed.channel_name}`} onEnter={() => void watch(feed.channel_id, picker)}>
            <span className="sports-row-main">
              <span className="sports-row-title truncate">{feed.channel_name}</span>
              <span className="label truncate">{[feed.channel_number ? `Ch ${feed.channel_number}` : null, feed.language ? LANG_NAMES[feed.language] ?? feed.language : null].filter(Boolean).join(' · ')}</span>
            </span>
            {feed.quality && <span className="badge">{feed.quality}</span>}
          </Focusable>)}
        </FocusGroup>
        <Button focusKey="sports:feeds:close" className="fx-flat" ghost onEnter={() => setPicker(null)}>Close</Button>
      </>}
    </Modal>
    {sheet && <EventSheet event={sheet} today={today} now={now} recordable={recordable} recordings={recordings.data?.recordings} onClose={() => setSheet(null)}
      onWatch={() => { const event = sheet; setSheet(null); if (event.feeds.length === 1) void watch(event.feeds[0]!.channel_id); else setPicker(event) }} />}
  </div>
}

/**
 * The sport filter: one button that names the sport in force and its count, and opens the list of every sport
 * (under the button; the bottom sheet on a phone). Opening chooses nothing: Back leaves the sport as it was.
 */
function SportMenu({ sport, counts, total, counted, onChange }: {
  sport: string; counts: { name: string; count: number }[]; total: number
  /** Whether the day's counts have arrived: until then the button names the sport alone. */
  counted: boolean
  onChange: (sport: string) => void
}) {
  const phone = usePhone()
  const [open, setOpen] = useState(false)
  const button = useRef<FocusableHandle>(null)
  // A saved sport with no games on this day is still the choice: it is listed with its 0, and All sports clears it.
  const entries = [{ id: '', label: 'All sports', count: total }, ...counts.map((entry) => ({ id: entry.name, label: sportLabel(entry.name), count: entry.count })),
    ...(sport && !counts.some((entry) => entry.name === sport) ? [{ id: sport, label: sportLabel(sport), count: 0 }] : [])]
  const chosen = entries.find((entry) => entry.id === sport)!
  const close = () => setOpen(false)
  const first = `sports:sport:option:${chosen.id}`
  const list = <FocusGroup focusKey="sports:sport:options" boundary className="chip-menu-list" role="menu" label="Sport">
    {entries.map((entry) => <Focusable key={entry.id} focusKey={`sports:sport:option:${entry.id}`} className="chip-menu-item fx-none" role="menuitemradio" aria={{ checked: entry.id === sport }} data-testid="sports-sport-option"
      label={counted ? `${entry.label} (${entry.count})` : entry.label} onEnter={() => { onChange(entry.id); close() }}>
      <Icon name="check" size={16} />
      <span className="truncate">{entry.label}</span>
      {counted && <span className="label">{entry.count}</span>}
    </Focusable>)}
  </FocusGroup>
  return <FocusGroup focusKey="sports:sports" className={cn('sports-chips', !phone && 'px-chips')} role="group" label="Sport">
    <Focusable ref={button} focusKey="sports:sport" className="chip fx-flat sports-sport" aria-pressed={!!sport} label={counted ? `Sport: ${chosen.label} (${chosen.count})` : `Sport: ${chosen.label}`} data-testid="sports-sport"
      aria={{ haspopup: phone ? 'dialog' : 'menu', expanded: open }} onEnter={() => setOpen(true)}>
      <span className="truncate">{chosen.label}{counted ? ` · ${chosen.count}` : ''}</span><Icon name="down" size={14} />
    </Focusable>
    {phone ? <Modal open={open} onClose={close} title="Sport" firstFocusKey={first} variant="sheet" testId="sports-sport-list">{list}</Modal>
      : open && <Popover anchor={button} firstFocusKey={first} onClose={close} className="sports-sport-list">{list}</Popover>}
  </FocusGroup>
}

/** A game as a 16:9 tile: the matchup card when both sides are known, else its title over the sport's tint. */
/** `row`: the sport row it sits in. A live game is in Live now and in its sport's row, and a remote needs each tile to have its own key. */
function GameTile({ event, now, today, recordings, onOpen, onFocus, row }: { event: Event; now: number; today: string; recordings: Recording[] | undefined; onOpen: (event: Event) => void; onFocus?: (event: Event) => void; row?: string }) {
  const on = isLive(event, now)
  const day = dayLabel(dayOf(event.start), today)
  const quality = event.feeds.find((feed) => feed.quality)?.quality
  const badge: ReactNode = <span className="sports-tile-badges">
    {on
      ? <span className={event.live_evidence && !event.replay ? 'badge ds-pill-live' : 'badge'}>{event.replay ? 'Replay' : event.live_evidence ? 'LIVE' : 'On now'}</span>
      : <span className="badge sports-when">{day}</span>}
    {quality && <span className="badge sports-when">{quality}</span>}
    <RecordingBadge state={recordingFor(recordings, event)?.state} short />
  </span>
  const channel = channelLine(event.feeds)
  const where = event.feeds.length === 1 ? `on ${event.feeds[0]!.channel_name}` : `${event.feeds.length} channels`
  const label = on
    ? `Watch ${event.matchup ? matchupSpeech(event, event.matchup) : event.title}, ${event.sport}, ${event.replay ? 'replay' : event.live_evidence ? 'live' : 'on now'}, ${where}`
    : `${event.matchup ? matchupTitle(event.matchup) : event.title}, ${event.sport}, ${day} at ${fmtTime(event.start)}, ${where}`
  return <Focusable focusKey={row ? `${cardKey(event)}:${row}` : cardKey(event)} className={cn('sports-tile fx-flat', event.matchup ? 'sports-matchup' : 'sports-tile-plain')} data-testid="sports-listing"
    data={{ kind: on ? event.replay ? 'replay' : event.live_evidence ? 'live' : 'current' : 'upcoming', matchup: !!event.matchup }} label={label} onEnter={() => onOpen(event)} onFocus={onFocus ? () => onFocus(event) : undefined}
    style={event.matchup ? undefined : { '--sport-hue': hueOf(event.sport) } as CSSProperties}>
    {event.matchup ? <MatchupCard event={event} matchup={event.matchup} badge={badge} channel={channel} /> : <>
      <span className="matchup-top">{badge}<span className="matchup-channel truncate">{channel}</span></span>
      <span className="sports-tile-title">{event.title}</span>
      <span className="sports-tile-meta truncate">{on ? `Started ${fmtTime(event.start)}` : fmtTime(event.start)} · {event.sport}</span>
    </>}
  </Focusable>
}

/** A game still to come: when it is on, and (where recording is on and allowed) this game or every game of a side. */
function EventSheet({ event, today, now, recordable, recordings, onClose, onWatch }: {
  event: Event; today: string; now: number; recordable: boolean; recordings: Recording[] | undefined; onClose: () => void; onWatch: () => void
}) {
  const toast = useUi((s) => s.toast)
  const cancel = useDeleteRecording()
  const createRule = useCreateRecordingRule()
  const [error, setError] = useState<string | null>(null)
  const feed = event.feeds[0]
  const existing = recordingFor(recordings, event)
  const active = existing?.state === 'scheduled' || existing?.state === 'recording'
  const started = isLive(event, now)
  const busy = cancel.isPending || createRule.isPending
  // Sides in the order the title names them.
  const sides = [event.away, event.home].filter((side): side is string => !!side).sort((a, b) => event.title.indexOf(a) - event.title.indexOf(b))
  const done = (text: string) => { toast(text, 'success'); onClose() }
  const failed = (e: Error) => setError(e.message)
  const stop = () => {
    if (busy || !existing) return
    setError(null)
    cancel.mutate(existing.id, { onSuccess: () => done(`${existing.title} will not be recorded.`), onError: failed })
  }
  const everyGame = (team: string) => {
    if (busy) return
    setError(null)
    createRule.mutate({ kind: 'team', match: team, channel_id: null, new_only: false, keep: null }, { onSuccess: () => done(`Every game for ${team} will be recorded.`), onError: failed })
  }
  const first = started ? 'sports:sheet:watch' : !recordable || !feed ? 'sports:sheet:close' : active ? 'sports:sheet:cancel' : 'sports:sheet:record'
  return <Modal open onClose={onClose} title={event.title} firstFocusKey={first} variant="sheet" testId="sports-sheet">
    {event.matchup && <span className="sports-sheet-card sports-matchup" data-testid="sports-sheet-card">
      <MatchupCard event={event} matchup={event.matchup} badge={<span className="badge">{started ? event.replay ? 'Replay' : event.live_evidence ? 'LIVE' : 'On now' : dayLabel(dayOf(event.start), today)}</span>} channel={channelLine(event.feeds)} />
    </span>}
    <p className="sports-sheet-when">{started ? `Started ${fmtTime(event.start)}` : `${dayLabel(dayOf(event.start), today)} · ${fmtTime(event.start)}`}<RecordingBadge state={existing?.state} /></p>
    <p className="ds-meta sports-sheet-meta"><span className="truncate">{event.sport} · {channelLine(event.feeds)}</span></p>
    {error && <p className="lib-alert" role="alert" data-testid="sports-sheet-error">{error}</p>}
    <FocusGroup focusKey="sports:sheet" className="rec-choices">
      {started && <Button focusKey="sports:sheet:watch" className="fx-flat" primary icon="play" onEnter={onWatch}>{event.live_evidence && !event.replay ? 'Join live' : event.replay ? 'Watch replay' : 'Watch channel'}</Button>}
      {started && event.feeds.length === 1 && event.kind !== 'channel' && <LiveAlternatives channel={event.feeds[0]!.channel_id} start={event.feeds[0]!.programme_start ?? event.start} scope="sports:entry" onClose={onClose} />}
      {recordable && feed && (active
        ? <Button focusKey="sports:sheet:cancel" className="fx-flat" danger icon="x" disabled={busy} onEnter={stop} testId="sports-record-cancel">{existing?.state === 'recording' ? 'Stop recording' : 'Do not record this game'}</Button>
        : <DvrSchedule target={{ programme_id: feed.programme_id, channel_id: feed.channel_id, start: feed.programme_start ?? event.start }} focusKey="sports:sheet:record" primary={!started} disabled={busy} testId="sports-record" label="Record this game"
            onSuccess={r => done(r.state === 'recording' ? `Recording ${r.title} now.` : `${r.title} will be recorded at ${fmtTime(r.starts_at)}.`)} onError={failed} />)}
      {recordable && sides.map((team, i) => <Button key={team} focusKey={`sports:sheet:team:${i}`} className="fx-flat" disabled={busy} label={`Record every game for ${team}`} onEnter={() => everyGame(team)} testId="sports-record-team">
        <span className="truncate">Record every {team} game</span>
      </Button>)}
    </FocusGroup>
    <FocusGroup focusKey="sports:sheet:foot" className="lib-actions">
      <Button focusKey="sports:sheet:close" className="fx-flat" ghost onEnter={onClose}>Close</Button>
    </FocusGroup>
  </Modal>
}

/** Sports videos in the household's own library. They open on their title page, where a source is chosen like any other. */
function SportsLibrary({ language, sport, term }: { language: string; sport: string; term: string }) {
  const profile = useSession((s) => s.profile)
  const go = useGo()
  const [page, setPage] = useState(0)
  const filter = `${profile?.id}|${language}|${sport}|${term}`
  const [previousFilter, setPreviousFilter] = useState(filter)
  if (previousFilter !== filter) { setPreviousFilter(filter); setPage(0) }
  const query = useQuery({
    queryKey: ['sports', profile?.id, 'recordings', filter, page],
    enabled: !!profile,
    queryFn: ({ signal }) => unwrap<components['schemas']['SportsRecordingsPage']>(api.GET('/sports/recordings', {
      signal, params: { query: { language, sport: sport || undefined, q: term || undefined, limit: 40, offset: page * 40 } },
    })),
    staleTime: 15_000, refetchInterval: 60_000,
  })
  const data = query.data
  if (data && page > Math.max(0, Math.ceil(data.total / 40) - 1)) setPage(Math.max(0, Math.ceil(data.total / 40) - 1))
  if (!data?.items.length) return null
  return <section className="sports-section" data-testid="sports-recordings" aria-label="From your library">
    <SectionHeader title="From your library" />
    <HRow focusKey="sports:recordings" className="sports-tiles sports-chan-row" label="Sports videos in your library">
      {data.items.map((item) => {
        // Only an item that names its own source can be opened: nothing is matched by title.
        const exact = !!item.source_id && item.title_id.startsWith(`lib:${item.source_id}:`) && item.title_id.length > item.source_id.length + 5
        const meta = [item.sport, item.source_name, item.originally_available_at ? `Released ${item.originally_available_at}` : null].filter(Boolean).join(' · ')
        const body = <span className="sports-row-main"><span className="sports-row-title truncate">{item.title}</span><span className="label truncate">{meta}</span></span>
        return exact
          ? <Focusable key={item.title_id} focusKey={`sports:recording:${item.title_id}`} className="sports-chan fx-flat" data-testid="sports-recording" label={`Open ${item.title}`} onEnter={() => go(`/title/${encodeURIComponent(item.title_id)}?choose=1`)}>{body}<span className="badge badge-play">Library</span></Focusable>
          : <div key={item.title_id} className="sports-chan" data-testid="sports-recording" aria-disabled="true">{body}<span className="badge badge-warn">Not playable</span></div>
      })}
    </HRow>
    {data.total > 40 && <FocusGroup focusKey="sports:recordings:pages" className="sports-pages">
      <GlassIconButton focusKey="sports:recordings:prev" size="sm" icon="chevL" label="Previous" tip="Previous page" disabled={!page} onEnter={() => setPage(page - 1)} />
      <span className="label">Page {page + 1} of {Math.ceil(data.total / 40)}</span>
      <GlassIconButton focusKey="sports:recordings:next" size="sm" icon="chevR" label="Next" tip="Next page" disabled={(page + 1) * 40 >= data.total} onEnter={() => setPage(page + 1)} />
    </FocusGroup>}
  </section>
}
