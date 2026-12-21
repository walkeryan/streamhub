import { useCallback } from 'react'
import type { CastMember, EpisodeTile, Tile, TitleActivityEntry } from './types'
import { useStudioTiles, type Studio, type TitleReview, type TitleVideo } from '../../api/titleExtras'
import { useCastTiles } from '../../api/person'
import { Focusable } from '../../nav/Focusable'
import { SafeImg, initialsOf } from '../../components/SafeImg'
import { Avatar } from '../../components/Avatar'
import { MediaCardActions } from '../../components/CardActions'
import { MediaTile, openPath, useOpenTile } from '../../components/Tile'
import { preloadTitleArt, seedTitle } from './seed'
import { ProgressBar } from '../../components/ui'
import { HRow, Section, StillCard, nameGradient as gradient } from '../../ds'

/** "S2 · E1" without the parts that are not known. */
export function seLabel(season?: number | null, episode?: number | null): string {
  return [season != null ? `S${season}` : null, episode != null ? `E${episode}` : null].filter(Boolean).join(' · ')
}

/** "3 days ago", "last week": a viewer's sense of when, not a timestamp. */
export function ago(iso: string, now = Date.now()): string {
  const minutes = Math.max(0, Math.round((now - Date.parse(iso)) / 60_000))
  if (minutes < 2) return 'just now'
  if (minutes < 60) return `${minutes} min ago`
  const hours = Math.round(minutes / 60)
  if (hours < 24) return hours === 1 ? 'an hour ago' : `${hours} hours ago`
  const days = Math.round(hours / 24)
  if (days === 1) return 'yesterday'
  if (days < 7) return `${days} days ago`
  if (days < 14) return 'last week'
  if (days < 60) return `${Math.round(days / 7)} weeks ago`
  return new Date(iso).toLocaleDateString(undefined, { month: 'short', day: 'numeric', year: 'numeric' })
}

/** What one household member did, in a few words. */
export function activityText(e: TitleActivityEntry): string {
  const se = seLabel(e.season_number, e.episode_number)
  if (e.action === 'watching') return [se ? `Watching ${se}` : 'Watching', e.minutes_left ? `${e.minutes_left} min left` : null].filter(Boolean).join(' · ')
  if (e.action === 'listed') return `Added to My List · ${ago(e.at)}`
  const what = e.season_finished && e.season_number != null ? `Finished Season ${e.season_number}` : se ? `Watched ${se}` : 'Finished'
  return `${what} · ${ago(e.at)}`
}

export function ActivityRow({ entries, bare }: { entries: TitleActivityEntry[]; bare?: boolean }) {
  if (!entries.length) return null
  const list = (
      <div className="tp-acts" data-testid={bare ? 'title-activity' : undefined}>
        {entries.map((e) => {
          const name = e.me ? 'You' : e.name
          return (
            <div key={e.profile_id} className="tp-act ds-panel" data-testid="activity-entry">
              {e.avatar || e.picture ? <Avatar name={e.name} avatar={e.avatar} picture={e.picture} size={2.6} />
                : <span className="tp-act-face" aria-hidden="true" style={{ background: e.me ? 'linear-gradient(135deg, var(--t-accent), color-mix(in srgb, var(--t-accent) 60%, #b3360f))' : gradient(e.name) }}>{name.slice(0, 1).toUpperCase()}</span>}
              <div className="tp-act-text">
                <b>{name}</b>
                <small>{activityText(e)}</small>
                {e.action === 'watching' && e.progress_pct != null && <ProgressBar label={`Viewing progress · ${name}`} pct={e.progress_pct} className="tp-act-bar" />}
              </div>
            </div>
          )
        })}
      </div>
  )
  return bare ? list : <Section className="tp-section" title="Activity" testId="title-activity">{list}</Section>
}

/** Cast & Crew: big round faces, the name, the part. OK on a face opens that person's page. */
export function CastRow({ cast, onOpen }: { cast: (CastMember & { id?: string | null })[]; onOpen: (member: CastMember & { name: string; id?: string | null }) => void }) {
  const people = cast.filter((c): c is CastMember & { name: string; id?: string | null } => !!c.name).slice(0, 20)
  if (!people.length) return null
  return (
    <Section className="tp-section tp-cast-section" title="Cast & Crew" label="Cast and crew" testId="title-cast">
      <HRow focusKey="title:cast" className="tp-cast-row">
        {people.map((c, i) => (
          <Focusable key={`${c.name}:${i}`} focusKey={`cast:${i}`} className="tp-cast" role="link" label={c.character ? `${c.name} as ${c.character}` : c.name} onEnter={() => onOpen(c)}
            href={personPath(c.name, c.id)}>
            <div className="tp-cast-photo">
              <SafeImg className="art" src={c.photo} alt="" loading="lazy" fallback={<span className="tp-cast-initials" style={{ background: gradient(c.name) }}>{initialsOf(c.name)}</span>} />
            </div>
            <b>{c.name}</b>
            {c.character && <small>{c.character}</small>}
          </Focusable>
        ))}
      </HRow>
    </Section>
  )
}

/** A person's page: by name (looked up), with the hub's id when the cast entry carries one. */
export function personPath(name: string, id?: string | null): string {
  return `/person/${encodeURIComponent(name)}${id ? `?id=${encodeURIComponent(id)}` : ''}`
}

/** "Activity by you and Alex": the household's faces, overlapped, and who they are. OK opens the detail. */
export function ActivityLine({ entries, onOpen }: { entries: TitleActivityEntry[]; onOpen: () => void }) {
  if (!entries.length) return null
  const names = entries.map((e) => (e.me ? 'you' : e.name))
  const who = names.length === 1 ? names[0]! : names.length === 2 ? `${names[0]} and ${names[1]}` : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
  return (
    <Focusable focusKey="title:activity" className="tp-actline" label={`Activity by ${who}. Open the details.`} onEnter={onOpen} data-testid="title-activity-line">
      <span className="tp-actline-faces" aria-hidden="true">
        {entries.slice(0, 4).map((e) => (e.avatar || e.picture
          ? <Avatar key={e.profile_id} name={e.name} avatar={e.avatar} picture={e.picture} size={1.9} />
          : <span key={e.profile_id} className="tp-actline-face" style={{ background: e.me ? 'linear-gradient(135deg, var(--t-accent), color-mix(in srgb, var(--t-accent) 60%, #b3360f))' : gradient(e.name) }}>{(e.me ? 'Y' : e.name.slice(0, 1)).toUpperCase()}</span>))}
      </span>
      <span>Activity by {who}</span>
    </Focusable>
  )
}

/**
 * A row of posters with the name and year under each (More Like This, More From This Cast, a person's titles).
 * A poster that takes focus starts fetching its page's backdrop and logo; one that is opened leaves what it
 * knows for that page's first frame (seed.ts).
 */
export function PosterRow({ title, tiles, scope, testId, focusKey }: { title: string; tiles: Tile[]; scope: string; testId: string; focusKey?: string }) {
  const open = useOpenTile()
  const openSeeded = useCallback((t: Tile) => { seedTitle(t); open(t) }, [open])
  if (!tiles.length) return null
  return (
    <Section className="tp-section" title={title} testId={testId}>
      <HRow focusKey={focusKey ?? `title:${scope}`} className="tp-similar-row">
        {tiles.map(t => <MediaTile key={t.id} tile={t} scope={scope} mark="availability" captionBelow onFocusTile={preloadTitleArt} onOpen={openSeeded} />)}
      </HRow>
    </Section>
  )
}

/** More From This Cast: the films and series of the first three people (asked for only once this row mounts). */
export function CastMoreRow({ names, exclude }: { names: string[]; exclude: string[] }) {
  const tiles = useCastTiles(names, exclude)
  return <PosterRow title="More From This Cast" tiles={tiles} scope="castmore" testId="title-cast-more" />
}

/** More From <studio>: once the hub names a title's studios. */
export function StudioRow({ studio, kind, exclude }: { studio: Studio; kind: 'movies' | 'shows'; exclude: string }) {
  const tiles = useStudioTiles(studio, kind, exclude)
  return <PosterRow title={`More From ${studio.name}`} tiles={tiles} scope="studio" testId="title-studio" />
}

export function SimilarRow({ tiles }: { tiles: Tile[] }) {
  return <PosterRow title="More Like This" tiles={tiles} scope="similar" testId="title-similar" />
}

/** Ratings & Reviews: one card per review, the reviewer, when, their score and the start of what they wrote. */
export function ReviewsRow({ reviews, onOpen }: { reviews: TitleReview[]; onOpen: (r: TitleReview) => void }) {
  if (!reviews.length) return null
  return (
    <Section className="tp-section" title="Ratings & Reviews" testId="title-reviews">
      <HRow focusKey="title:reviews" className="tp-review-row">
        {reviews.map((r) => {
          const when = r.created_at ? new Date(r.created_at).toLocaleDateString(undefined, { month: 'long', day: 'numeric', year: 'numeric' }) : null
          return (
            <Focusable key={r.id} focusKey={`review:${r.id}`} className="tp-review" label={`Review by ${r.author}${r.rating != null ? `, ${r.rating} out of 10` : ''}`} onEnter={() => onOpen(r)} data-testid="review">
              <div className="tp-review-head">
                <span className="tp-review-face" aria-hidden="true">
                  <SafeImg className="art" src={r.avatar} alt="" loading="lazy" fallback={<span style={{ background: gradient(r.author) }}>{initialsOf(r.author)}</span>} />
                </span>
                <span className="tp-review-who"><b>{r.username || r.author}</b>{when && <small>{when}</small>}</span>
                {r.rating != null && <span className="tp-review-score" aria-hidden="true">★ {(r.rating / 2).toFixed(1)}</span>}
              </div>
              <p className="tp-review-text">{r.excerpt}</p>
            </Focusable>
          )
        })}
      </HRow>
    </Section>
  )
}

/** Trailers & Extras: wide stills, the name and what it is (Trailer, Featurette) under each. */
export function ExtrasRow({ videos, onOpen }: { videos: TitleVideo[]; onOpen: (v: TitleVideo) => void }) {
  if (!videos.length) return null
  return (
    <Section className="tp-section" title="Trailers & Extras" testId="title-extras">
      <HRow focusKey="title:extras" className="tp-similar-row">
        {videos.map((v) => (
          <Focusable key={v.id} focusKey={`extra:${v.id}`} className="tp-extra" role="link" href={v.url} label={`${v.name}, ${v.type}`} onEnter={() => onOpen(v)} data-testid="extra">
            <div className="tp-extra-still">
              <SafeImg className="art" src={v.thumbnail} alt="" loading="lazy" fallback={<span className="tp-extra-none" style={{ background: gradient(v.name) }} />} />
            </div>
            <b>{v.name}</b>
            <small>{v.type}</small>
          </Focusable>
        ))}
      </HRow>
    </Section>
  )
}

/** "E4 · In the Rubble" names the number apart; the card shows "4 · In the Rubble". */
export function episodeName(e: Pick<EpisodeTile, 'title' | 'episode_number'>): string {
  return e.episode_number != null ? e.title.replace(new RegExp(`^E${e.episode_number} · `), '') : e.title
}

/**
 * Under a season strip driven by a remote, a keyboard or a mouse: the number, name and short summary of the
 * episode in focus (else the current or next one), enough to tell whether it was seen. Its height is fixed
 * (a line for the name, three for the summary), so moving along the strip never moves the page.
 */
export function EpisodeSpotlight({ e }: { e: EpisodeTile | undefined }) {
  const se = e ? seLabel(e.season_number, e.episode_number) : ''
  const name = e ? episodeName(e) : ''
  return (
    <div className="tp-ep-spot" data-testid="episode-spotlight" aria-live="polite">
      {e && (
        <>
          <p className="tp-ep-spot-head">{se && <span className="tp-ep-spot-se">{se}</span>}{se && ' · '}{name}</p>
          {e.overview && <p className="tp-ep-spot-sum" data-testid="episode-spotlight-summary">{e.overview}</p>}
        </>
      )}
    </div>
  )
}

export function EpisodeCard({ e, current, onOpen, onFocus, summary = false }: {
  e: EpisodeTile; current: boolean; onOpen: () => void
  /** The card took the focus (the arrows, or a mouse over it). */
  onFocus?: () => void
  /** Its short summary under the name, for a touch screen (which has no focus to spotlight it). */
  summary?: boolean
}) {
  const pct = e.progress_pct ?? 0
  const name = episodeName(e)
  const number = e.episode_number != null && !/^\d+\./.test(name) ? `${e.episode_number} · ` : ''
  const cardKey = `episodes::${e.id}`
  return (
    <MediaCardActions tile={e} className="media-card-landscape" cardKey={cardKey} menuKey={`episodes:actions:${e.id}`}>
      <StillCard focusKey={cardKey} href={openPath(e)} className="tp-ep" current={current} testId="episode" onEnter={onOpen}
        label={`${number}${name}${e.runtime_min ? `, ${e.runtime_min} min` : ''}${pct >= 100 ? ', watched' : ''}`}
        image={e.backdrop ?? e.poster} fallbackName={name} progressPct={pct} watched={pct >= 100} available={e.sources.some(s => s.playable_in_app)}
        title={`${number}${name}`} meta={e.runtime_min ? `${e.runtime_min} min` : undefined}
        onFocus={onFocus} summary={summary ? e.overview : undefined} />
    </MediaCardActions>
  )
}
