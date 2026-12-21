import { HomeNotices } from '../components/Notices'
import { useContinueVisibility } from '../components/ContinueVisibility'
import { WatchingNow } from '../components/WatchingNow'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useHome, useTitle } from '../api/hooks'
import type { Tile } from '../api/types'
import { Button, Empty, ErrorState } from '../components/ui'
import { GlassIconButton, Icon } from '../ds'
import { ArtBackdrop } from '../ds/ArtBackdrop'
import { artTint } from '../ds/pageTint'
import { Clock } from '../ds/Clock'
import { HomeSkeleton } from '../ds/Skeleton'
import { HomeTabs } from '../ds/HomeTabs'
import { useSettled } from '../ds/Plex'
import { seedTitle } from './title/seed'
import { TileBadge, TileRow, namesSource } from '../components/Tile'
import { FocusGroup } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { useProfilePreference } from '../api/profilePreferences'
import { useHomeRows } from '../api/viewingPreferences'
import { useAdaptiveAccent } from '../lib/theme'
import { useLayout } from '../lib/layout'

export const isPlayable = (t: Tile) => t.kind === 'channel' || t.sources.some((s) => s.playable_in_app)

/** Fetch a hero's clear logo ahead, so the hero switches straight to it instead of showing the name in type first. */
function warmLogo(t: Tile | undefined) {
  if (!t?.logo || t.kind === 'channel') return
  const img = new Image()
  img.decoding = 'async'
  img.src = t.logo
}

/** Fetch the art and logo (and read the colours) of the titles beside the focused one, so the hero is ready when focus gets there. */
function warmNeighbours(rows: { tiles: Tile[] }[], t: Tile) {
  const row = rows.find((r) => r.tiles.includes(t))
  if (!row) return
  const i = row.tiles.indexOf(t)
  for (const n of [row.tiles[i + 1], row.tiles[i - 1], row.tiles[i + 2]]) {
    if (!n) continue
    const art = n.backdrop ?? n.poster
    if (art) new Image().src = art
    warmLogo(n)
    const tint = n.poster ?? n.backdrop
    if (tint) void artTint(tint)
  }
}

const runtime = (min: number | null | undefined) => (min ? (min >= 100 ? `${Math.floor(min / 60)}h ${min % 60}m` : `${min}m`) : null)
const titleCase = (s: string) => s.replace(/\b\w/g, (c) => c.toUpperCase())

export function Home() {
  const { data, isLoading, error, refetch } = useHome()
  const visibility = useContinueVisibility()
  const { value: prefs } = useHomeRows()
  const go = useGo()
  // A phone, and a tablet's browser, stack the hero over rows that scroll with the page, and open on the featured
  // titles with Play in reach of a thumb; a TV and a desktop keep the hero still over rows that scroll under it.
  const stacked = useLayout() !== 'tv'
  const [idx, setIdx] = useState(0)
  // The tile the hero shows: the one in focus once focus has rested on it for 120 ms. Focus moving along a row
  // re-renders nothing here until then (a ref and a timer, not state), so a key press costs only the tiles' own change.
  const [driver, setDriverNow] = useState<Tile | null>(null)
  const settle = useRef<number | undefined>(undefined)
  const rowsNow = useRef<{ tiles: Tile[] }[]>([])
  const setDriver = useCallback((t: Tile | null) => {
    window.clearTimeout(settle.current)
    if (!t) { setDriverNow(null); return }
    // The title page may open next: leave it what the tile knows and start fetching its backdrop and logo.
    if (t.kind !== 'channel') seedTitle(t)
    settle.current = window.setTimeout(() => { setDriverNow(t); warmNeighbours(rowsNow.current, t) }, 120)
  }, [])
  useEffect(() => () => window.clearTimeout(settle.current), [])
  const [heroFocused, setHeroFocused] = useState(false)

  const [reduceMotion, setReduceMotion] = useState(() => matchMedia('(prefers-reduced-motion: reduce)').matches)
  const rotation = useProfilePreference<boolean>('featuredPaused.v1', false, (raw) => typeof raw === 'boolean' ? raw : null)
  const [allowMotion, setAllowMotion] = useState(false)
  useEffect(() => {
    const media = matchMedia('(prefers-reduced-motion: reduce)')
    const change = () => { setReduceMotion(media.matches); setAllowMotion(false) }
    media.addEventListener('change', change)
    return () => media.removeEventListener('change', change)
  }, [])
  const rotating = rotation.ready && !rotation.value && (!reduceMotion || allowMotion)
  const toggleRotation = () => {
    setAllowMotion(!rotating)
    rotation.update(rotating)
  }
  const hero = data?.hero ?? []
  const rows = useMemo(() => {
    const list = (data?.rows ?? []).filter((r) => !prefs.hidden.includes(r.id) && r.tiles.length > 0)
    // Continue Watching always leads, whatever order the rows were dragged into.
    const pos = (id: string) => { if (id === 'continue_watching') return -1; const i = prefs.order.indexOf(id); return i < 0 ? 1000 : i }
    return [...list].sort((a, b) => pos(a.id) - pos(b.id))
  }, [data, prefs])

  // Before focus first lands (a TV opens on the first poster), the hero already shows that poster's title.
  const opening = !stacked && !heroFocused && !driver ? rows[0]?.tiles[0] : undefined
  const active = driver ?? opening ?? hero[idx % Math.max(1, hero.length)] ?? rows[0]?.tiles[0] ?? null
  useAdaptiveAccent(active?.backdrop ?? active?.poster)
  // The facts a tile does not carry (runtime, genres, rating, synopsis, cast), once focus rests on it.
  const settledId = useSettled(active && active.kind !== 'channel' ? active.id : undefined, 200)
  useEffect(() => { rowsNow.current = rows }, [rows])
  const detail = useTitle(settledId).data
  const facts = detail && detail.id === active?.id ? detail : undefined

  // The featured title the carousel shows next: its art and logo are fetched now, before it is due.
  const nextHero = hero.length > 1 ? hero[(idx + 1) % hero.length] : undefined
  useEffect(() => {
    const art = nextHero?.backdrop ?? nextHero?.poster
    if (art) new Image().src = art
    warmLogo(nextHero)
  }, [nextHero])

  // A clear logo that failed to load: the name in type instead.
  const [logoBroken, setLogoBroken] = useState<string | null>(null)

  // Auto-advance every 8 s; paused while a hero button is focused or a row tile is driving the hero.
  useEffect(() => {
    if (!rotating || hero.length < 2 || heroFocused || driver) return
    const id = window.setInterval(() => { if (!document.hidden) setIdx((i) => (i + 1) % hero.length) }, 8000)
    return () => window.clearInterval(id)
  }, [rotating, hero.length, heroFocused, driver])

  // The rows scroll a row at a time under the hero: the row taking focus moves up to the top of the rows.
  const rowsRef = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const box = rowsRef.current
    if (!box || stacked) return
    const onFocus = (e: FocusEvent) => {
      const row = (e.target as HTMLElement).closest<HTMLElement>('.home-rows > *')
      if (row) requestAnimationFrame(() => box.scrollTo({ top: topFor(row) }))
    }
    // Home opens on the first poster. What stands above the first row of titles (Watch Together, notices)
    // stays in view with it: scrolled to that row, they were out of sight with nothing to say they were there.
    const topFor = (row: HTMLElement) => (row === box.querySelector<HTMLElement>(':scope > .tile-row') ? 0 : row.offsetTop)
    // A room opening or a notice arriving adds a section after focus has landed: place the rows again.
    const placed = new MutationObserver(() => {
      const row = document.activeElement?.closest<HTMLElement>('.home-rows > *')
      if (row?.parentElement === box) box.scrollTo({ top: topFor(row) })
    })
    placed.observe(box, { childList: true })
    box.addEventListener('focusin', onFocus)
    return () => { placed.disconnect(); box.removeEventListener('focusin', onFocus) }
  }, [stacked, isLoading, error])

  // As on the reference TV app, Home opens on the first poster of the first row; the hero follows it.
  const firstTile = rows[0] ? `${rows[0].id}::${rows[0].tiles[0]?.id}` : 'hero:play'
  useRestoreFocus(!!data, stacked ? 'hero:play' : firstTile)

  if (error) return <div className="page-pad"><ErrorState error={error} onRetry={() => void refetch()} /></div>
  if (isLoading) return <HomeSkeleton />
  if (!active) return (
    <div className="page-pad">
      {visibility.notice}
      <Empty icon="source" title="Nothing to watch yet" hint="Connect Plex, Jellyfin, an IPTV provider or your streaming services and your library shows up here.">
        <Button focusKey="hero:play" primary icon="plus" onEnter={() => go('/sources')}>Add a source</Button>
      </Empty>
    </div>
  )

  const playable = isPlayable(active)
  const openTitle = () => { seedTitle(active); go(`/title/${encodeURIComponent(active.id)}`) }
  const shown = idx % Math.max(1, hero.length)
  const channel = active.kind === 'channel'
  // An episode (Continue Watching) says which one it is: "S2 · E4 · Thunder". Its series' genres would say less.
  const episode = active.kind === 'episode' ? active.subtitle : null
  const genres = channel || episode ? null : facts?.genres?.length ? facts.genres.slice(0, 2).map(titleCase).join(', ') : active.subtitle
  const synopsis = channel ? active.now_playing?.title : facts?.overview
  const cast = facts?.cast?.map((c) => c.name).filter(Boolean).slice(0, 3).join(', ')
  // The title's clear logo, as its page shows it (the tile's, else the page's once fetched); a channel's logo is its
  // badge, not a title treatment, so a channel is named in type.
  const heroLogo = channel ? null : active.logo ?? facts?.logo ?? null
  const showLogo = !!heroLogo && logoBroken !== heroLogo
  return (
    <div data-testid="home" className={stacked ? 'home home-stacked' : 'home home-tv'}>
      <ArtBackdrop art={active.backdrop ?? active.poster} tintFrom={active.poster ?? active.backdrop} />
      {!stacked && <Clock />}
      {/* The hero: the title in focus, as its logo (else its name in large type), one line of facts, the synopsis and the cast.
          Not a live region: it follows every move along the rows and turns by itself, and a screen reader already reads
          the focused tile. Its name says what it features, for whoever arrives in it. */}
      <section className="home-hero" aria-label={`Featured: ${active.title}`} data-testid="hero" data-art={active.backdrop || active.poster ? undefined : 'none'}>
        <HomeTabs />
        <div className="home-hero-body">
          <h1 className="home-hero-title" data-testid="hero-title" data-logo={showLogo}>
            {showLogo
              ? <><img key={heroLogo} src={heroLogo} alt="" data-testid="hero-logo" loading="eager" fetchPriority="high" onError={() => setLogoBroken(heroLogo)} /><span className="sr-only">{active.title}</span></>
              : <span>{active.title}</span>}
          </h1>
          <p className="home-hero-facts" data-testid="hero-facts">
            {channel && active.subtitle ? <span>Channel {active.subtitle}</span> : null}
            {active.year ? <span>{active.year}</span> : null}
            {runtime(facts?.runtime_min) ? <span>{runtime(facts?.runtime_min)}</span> : null}
            {episode ? <span data-testid="hero-episode">{episode}</span> : null}
            {genres ? <span>{genres}</span> : null}
            {facts?.content_rating ? <span className="home-hero-rating">{facts.content_rating}</span> : null}
            {active.rating ? <span className="home-hero-star"><b>★</b> {active.rating.toFixed(1)}</span> : null}
            {/* The same rule as a tile: one ordinary source says nothing. */}
            {namesSource(active.sources) && <span className="home-hero-sources" data-testid="hero-sources"><TileBadge sources={active.sources} max={3} /></span>}
          </p>
          <p className="home-hero-synopsis" data-testid="hero-synopsis">{synopsis ?? ''}</p>
          <p className="home-hero-cast">{cast ?? ''}</p>
          <FocusGroup focusKey="hero" className="home-hero-actions" onFocusChange={setHeroFocused} remember={false} preferred="hero:play">
            <Button focusKey="hero:play" primary testId="hero-play"
              onEnter={() => (playable ? go(`/play/${encodeURIComponent(active.id)}`) : openTitle())}>
              <Icon name="play" />{playable ? 'Play' : 'Open in app'}
            </Button>
            <GlassIconButton focusKey="hero:details" size="sm" icon="info" label="Details" testId="hero-details" onEnter={openTitle} />
            {hero.length > 1 && <GlassIconButton focusKey="hero:rotate" size="sm" icon={rotating ? 'pause' : 'refresh'} label={rotating ? 'Pause featured rotation' : 'Resume featured rotation'} disabled={!rotation.ready} onEnter={toggleRotation} />}
            {hero.length > 1 && !driver && (
              <div className="home-hero-dots" aria-hidden="true">
                {hero.map((h, i) => <i key={h.id} data-on={i === shown} />)}
              </div>
            )}
          </FocusGroup>
        </div>
      </section>
      <div className="home-rows" data-testid="home-rows" ref={rowsRef}>
        <WatchingNow />
        <HomeNotices />
        {visibility.notice}
        {rows.map((r, i) => (
          <TileRow key={r.id} id={r.id} title={r.title} tiles={r.tiles} onRemove={r.id === 'continue_watching' ? visibility.remove : undefined}
            // Every row of titles is one poster size, Continue Watching included (its progress along each poster's foot).
            layout={!stacked && r.layout === 'landscape' ? 'poster' : r.layout} seeAll={r.browse_path} onFocusTile={setDriver} priority={i === 0} />
        ))}
      </div>
      <HomeFocusSentinel onClear={() => setDriver(null)} />
    </div>
  )
}

/** Returning focus to the hero buttons hands the billboard back to the carousel. */
function HomeFocusSentinel({ onClear }: { onClear: () => void }) {
  const ref = useRef(onClear)
  ref.current = onClear
  useEffect(() => {
    const el = document.querySelector('[data-testid="hero"] .home-hero-actions')
    if (!el) return
    const h = () => ref.current()
    el.addEventListener('focusin', h)
    return () => el.removeEventListener('focusin', h)
  }, [])
  return null
}
