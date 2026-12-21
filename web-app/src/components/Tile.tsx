import { memo } from 'react'
import { Focusable } from '../nav/Focusable'
import { Icon } from './Icon'
import { FeatureCard } from './FeatureCard'
import { MediaCardActions } from './CardActions'
import { ProgressBar, SourceChips } from './ui'
import { Initials, SafeImg } from './SafeImg'
import { cn, fmtTime, hueOf, progressOf, useNow } from '../lib/util'
import { AvailabilityCorner, HRow, SectionHeader, StillCard, type OverflowItem } from '../ds'
import { RequestTileStatus } from './RequestStatus'
import { tileRequest } from '../lib/requests'
import { useGo } from '../nav/back'
import { prepareNativePlayback } from '../shell'
import type { Tile as TileT, Channel, SourceBadge } from '../api/types'

/** In the TV app a title that keeps focus is readied for Play (instant start); a no-op anywhere else. */
const prepareTile = (t: TileT) => { if (t.sources.some((s) => s.playable_in_app)) prepareNativePlayback(t.id) }

export type TileLayout = 'poster' | 'landscape' | 'channel'

export function openPath(t: Pick<TileT, 'id' | 'kind'>): string {
  return t.kind === 'channel' ? `/play/${encodeURIComponent(t.id)}` : `/title/${encodeURIComponent(t.id)}`
}

export function useOpenTile() {
  const go = useGo()
  return (t: Pick<TileT, 'id' | 'kind'>) => go(openPath(t))
}

/**
 * Where a title can be watched, when that is worth a badge. A copy in the household's own library
 * is: "In your library". So is a choice between sources, and a title that only opens in another
 * app. One ordinary source is what every tile of a one-source catalog has, and says nothing.
 */
export function TileBadge({ sources, max = 1 }: { sources: SourceBadge[]; max?: number }) {
  if (sources.some((s) => s.kind === 'library' || s.source_type === 'plex' || s.source_type === 'jellyfin')) return <span className="badge badge-play" data-testid="tile-badge">In your library</span>
  return namesSource(sources) ? <SourceChips sources={sources} max={max} /> : null
}
/** Is there anything to say about where this plays: the household's library, a choice of sources, or another app? */
export const namesSource = (sources: SourceBadge[]): boolean =>
  sources.some((s) => s.kind === 'library' || s.source_type === 'plex' || s.source_type === 'jellyfin' || !s.playable_in_app) || new Set(sources.map((s) => s.source_id)).size > 1

function Fallback({ title }: { title: string }) {
  const h = hueOf(title)
  return <div className="tile-art-fallback absolute inset-0" aria-hidden="true"
    style={{ background: `linear-gradient(160deg, hsl(${h} 40% 28%), hsl(${(h + 50) % 360} 45% 16%))` }} />
}

export const MediaTile = memo(function MediaTile(p: {
  tile: TileT; scope: string; layout?: TileLayout; onFocusTile?: (t: TileT) => void; onOpen?: (t: TileT) => void; titleAlways?: boolean
  /**
   * Search mixes what can be watched here with what is only known about. There a tile says one thing:
   * a folded corner when it plays here, nothing when it does not (a request in progress still shows itself).
   */
  mark?: 'availability'; actions?: OverflowItem[]
  captionBelow?: boolean
  /** A line that always stands at the poster's foot: an episode's place in its series (Continue Watching). */
  meta?: string | null
  /** On the first screen: its art is fetched at once, ahead of the rest. */
  priority?: boolean
}) {
  const open = useOpenTile()
  const layout = p.layout ?? 'poster'
  const art = layout === 'landscape' ? (p.tile.backdrop ?? p.tile.poster) : (p.tile.poster ?? p.tile.backdrop)
  const noArt = !art
  const cardKey = `${p.scope}::${p.tile.id}`
  const request = tileRequest(p.tile)
  return <MediaCardActions tile={p.tile} cardKey={cardKey} menuKey={`${p.scope}:actions:${p.tile.id}`} items={p.actions}>
    <Focusable
      focusKey={cardKey}
      className={p.captionBelow ? 'ds-captioned tp-like' : cn('tile', layout === 'landscape' ? 'tile-landscape' : 'tile-poster')}
      label={p.captionBelow && p.tile.year ? `${p.tile.title} (${p.tile.year})` : p.meta ? `${p.tile.title}, ${p.meta}` : p.tile.title}
      role="link"
      href={openPath(p.tile)}
      data-testid="tile"
      scroll
      onEnter={() => (p.onOpen ?? open)(p.tile)}
      onFocus={() => { p.onFocusTile?.(p.tile); prepareTile(p.tile) }}
    >
      {({ focused }) => (<>
        <div data-focused={focused} data-title={noArt || p.titleAlways ? 'always' : undefined} className={cn('tile', p.captionBelow && 'tile-poster')} style={p.captionBelow ? undefined : { position: 'absolute', inset: 0, borderRadius: 'inherit' }}>
          <SafeImg className="art" src={art} art={art === p.tile.poster ? 'poster' : 'backdrop'} alt="" loading="lazy" decoding="async" draggable={false} reveal priority={p.priority} fallback={<Fallback title={p.tile.title} />} />
          {!p.captionBelow && <div className="cap" data-meta={p.meta ? true : undefined}>
            <span className="clamp2 cap-title">{p.tile.title}{p.tile.year ? ` (${p.tile.year})` : ''}</span>
            {p.meta && <small className="cap-meta truncate" data-testid="tile-meta">{p.meta}</small>}
          </div>}
          {/* A request on its way says where it is, in place of where the title plays. */}
          {/* A request on its way says where it is. Otherwise the folded corner says "plays here", and a
              title no source has says so, except in search, where the missing corner already does. */}
          {request ? <RequestTileStatus progress={request} of={p.tile.title} />
            : p.tile.sources.some((s) => s.playable_in_app) ? <AvailabilityCorner />
            : !p.tile.sources.length && p.mark !== 'availability' && <div className="tile-badges"><span className="badge">Not available here</span></div>}
          {p.tile.is_favorite && <span className="tile-fav" role="img" aria-label="Favorite"><Icon name="heart" filled /></span>}
          {typeof p.tile.progress_pct === 'number' && p.tile.progress_pct > 0 && <ProgressBar label={`Viewing progress · ${p.tile.title}`} pct={p.tile.progress_pct} className="tile-progress" />}
        </div>
        {p.captionBelow && <p className="ds-cap-below"><span className="clamp2">{p.tile.title}</span>{p.tile.year && <small>{p.tile.year}</small>}</p>}
      </>)}
    </Focusable>
  </MediaCardActions>
})

/** Live tile, 220x96 on a coloured block: the logo in its own box on the left, the channel and what is on
 *  beside it, now-playing progress along the bottom. Logo and words never share space, whatever the logo's shape. */
export const ChannelTile = memo(function ChannelTile(p: { tile: TileT; scope: string; onFocusTile?: (t: TileT) => void; actions?: OverflowItem[]; priority?: boolean }) {
  const open = useOpenTile()
  const now = useNow()
  const t = p.tile
  const h = hueOf(t.title)
  const pct = t.now_playing ? progressOf(t.now_playing.start, t.now_playing.stop, now) : null
  const cardKey = `${p.scope}::${t.id}`
  return <MediaCardActions tile={t} cardKey={cardKey} menuKey={`${p.scope}:actions:${t.id}`} items={p.actions}>
    <Focusable
      focusKey={cardKey}
      className="tile tile-channel"
      label={`${t.title}${t.now_playing ? `, now ${t.now_playing.title}` : ''}`}
      role="link"
      href={openPath(t)}
      data-testid="tile"
      onEnter={() => open(t)}
      onFocus={() => p.onFocusTile?.(t)}
    >
      <div className="channel-card" style={{ background: `linear-gradient(135deg, hsl(${h} 45% 30%), hsl(${(h + 45) % 360} 50% 18%))` }}>
        {t.sources.some(s => s.playable_in_app) && <AvailabilityCorner />}
        <div className="channel-logo"><SafeImg src={t.logo} alt="" loading="lazy" priority={p.priority} fallback={<Initials name={t.title} style={{ background: 'transparent' }} />} /></div>
        <div className="channel-copy">
          <span className="channel-name truncate">{t.subtitle ? `${t.subtitle} · ` : ''}{t.title}</span>
          <span className="channel-now clamp2">{t.now_playing?.title ?? 'No programme data'}</span>
        </div>
        {pct !== null && <ProgressBar label={`Programme progress · ${t.now_playing?.title ?? t.title}`} pct={pct} />}
      </div>
    </Focusable>
  </MediaCardActions>
})

/**
 * A title in progress as a landscape still with its name and where it is under it (Continue Watching):
 * the backdrop (else the poster), the progress along its foot, a request's status or where it plays in
 * its corner.
 */
export const LandscapeTile = memo(function LandscapeTile(p: { tile: TileT; scope: string; onFocusTile?: (t: TileT) => void; actions?: OverflowItem[]; priority?: boolean }) {
  const open = useOpenTile()
  const t = p.tile
  const request = tileRequest(t)
  const pct = t.progress_pct ?? 0
  const cardKey = `${p.scope}::${t.id}`
  return <MediaCardActions tile={t} className="media-card-landscape" cardKey={cardKey} menuKey={`${p.scope}:actions:${t.id}`} items={p.actions}>
    <StillCard focusKey={`${p.scope}::${t.id}`} href={openPath(t)} testId="tile" label={t.title} onEnter={() => open(t)} onFocus={() => { p.onFocusTile?.(t); prepareTile(t) }}
      image={t.backdrop ?? t.poster} priority={p.priority} fallbackName={t.title} title={t.title} meta={t.subtitle ?? t.year ?? undefined}
      progressPct={pct} watched={pct >= 100}
      available={!request && t.sources.some(s => s.playable_in_app)}
      corner={request ? <RequestTileStatus progress={request} of={t.title} /> : undefined} />
  </MediaCardActions>
})

export function channelAsTile(c: Channel): TileT {
  return {
    id: c.id, kind: 'channel', title: c.name, subtitle: String(c.number), logo: c.logo ?? null, is_favorite: !!c.is_favorite,
    sources: [{ source_id: c.source_id, source_type: 'xtream', name: 'IPTV', playable_in_app: true, kind: 'live' }],
    now_playing: c.now ?? undefined,
  }
}

function FeatureTile({ tile, scope, onFocusTile, now, actions }: { tile: TileT; scope: string; onFocusTile?: (tile: TileT) => void; now: number; actions?: OverflowItem[] }) {
  const open = useOpenTile()
  const programme = tile.now_playing
  const airing = programme && Date.parse(programme.start) <= now && Date.parse(programme.stop) > now
  const channel = tile.kind === 'channel'
  const available = tile.sources.some(s => s.playable_in_app)
  const eyebrow = channel ? `${tile.title}${programme ? ` · ${fmtTime(programme.start)}–${fmtTime(programme.stop)}` : ''}` : [tile.year, tile.sources.map((s) => s.name).slice(0, 2).join(' · ')].filter(Boolean).join(' · ')
  const cardKey = `${scope}::${tile.id}`
  return <MediaCardActions tile={tile} className="media-card-feature" cardKey={cardKey} menuKey={`${scope}:actions:${tile.id}`} items={actions}>
  <FeatureCard available={available} focusKey={cardKey} label={tile.title} title={programme?.title ?? tile.title} eyebrow={eyebrow}
    href={openPath(tile)}
    art={channel ? tile.backdrop : tile.backdrop ?? tile.poster} logo={tile.logo} fallbackName={tile.title}
    badge={airing ? 'On now' : channel ? 'Channel' : undefined}
    progress={airing ? progressOf(programme.start, programme.stop, now) : tile.progress_pct}
    onEnter={() => open(tile)} onFocus={() => onFocusTile?.(tile)} testId="tile">
    {!channel && !available && <TileBadge sources={tile.sources} />}
  </FeatureCard></MediaCardActions>
}

/** Last tile of a row: opens the row's full listing. Shaped like its neighbours so the row keeps one rhythm. */
function SeeAllTile({ scope, title, to, count, layout }: { scope: string; title: string; to: string; count?: number; layout: TileLayout }) {
  const go = useGo()
  return (
    <Focusable focusKey={`${scope}::see-all`} className={cn('tile tile-more', `tile-${layout}`)} role="link" label={`See all ${title}`}
      href={to} data-testid="see-all" scroll onEnter={() => go(to)}>
      <Icon name="chevR" size={28} />
      <span>See all</span>
      {count !== undefined && <span className="label">{count.toLocaleString()} titles</span>}
    </Focusable>
  )
}

/** Tiles of a first-screen row whose art is fetched eagerly; a row is never wider than this on a TV. */
const PRIORITY_TILES = 8

/**
 * A row of tiles. Memoised, like its tiles: Home re-renders when a focused tile drives the billboard
 * and on every turn of the featured rotation, and none of that changes a row.
 */
export const TileRow = memo(function TileRow(p: {
  id: string; title: string; tiles: TileT[]; layout?: 'poster' | 'landscape' | 'hero' | 'channel'
  onRemove?: (t: TileT) => void; onFocusTile?: (t: TileT) => void; empty?: string; presentation?: 'wide'
  /** route of the full listing; adds a "See all" tile after the last one */
  seeAll?: string | null; count?: number
  /** The first row on screen: its first tiles' art is fetched at once, not lazily. */
  priority?: boolean
  /** Posters carry their name over their foot all the time (a phone's posters are too small to read the art's own). */
  titleAlways?: boolean
}) {
  const layout = p.layout ?? 'poster'
  const now = useNow(p.presentation === 'wide' ? 30_000 : null) // one clock per row, and only a row whose cards show it
  if (!p.tiles.length) return null
  return (
    <section aria-label={p.title} data-testid="row" data-row={p.id} data-layout={layout} className="tile-row ds-section">
      <SectionHeader title={p.title} />
      <HRow focusKey={`row:${p.id}`} className={cn(p.presentation === 'wide' && 'feature-row')}>
        {p.tiles.map((t, i) => {
          const actions = p.onRemove ? [{ key: 'remove-progress', icon: 'x' as const, label: 'Remove from Continue Watching', onEnter: () => p.onRemove?.(t) }] : undefined
          const priority = p.priority && i < PRIORITY_TILES
          return p.presentation === 'wide' ? <FeatureTile key={t.id} tile={t} scope={p.id} onFocusTile={p.onFocusTile} now={now} actions={actions} /> : layout === 'channel' || t.kind === 'channel' ? (
            <ChannelTile key={t.id} tile={t} scope={p.id} onFocusTile={p.onFocusTile} priority={priority} />
          ) : layout === 'landscape' ? (
            // artwork cut for a wide tile rarely carries the title, so it is always captioned (under it)
            <LandscapeTile key={t.id} tile={t} scope={p.id} onFocusTile={p.onFocusTile} actions={actions} priority={priority} />
          ) : (
            // In Continue Watching a poster is the series'; which episode it stands for is written at its foot.
            <MediaTile key={t.id} tile={t} scope={p.id} layout="poster" onFocusTile={p.onFocusTile} priority={priority} titleAlways={p.titleAlways}
              actions={actions} meta={p.onRemove && t.kind === 'episode' ? t.subtitle : undefined} />
          )
        })}
        {p.seeAll && <SeeAllTile scope={p.id} title={p.title} to={p.seeAll} count={p.count} layout={layout === 'landscape' || layout === 'channel' ? layout : 'poster'} />}
      </HRow>
    </section>
  )
})
