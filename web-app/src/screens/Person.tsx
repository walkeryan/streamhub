import { useLocation, useParams, useSearchParams } from 'react-router'
import { usePersonCredits, usePersonId, usePersonTiles, type Filmography } from '../api/person'
import { usePersonDetail, type PersonCredit } from '../api/titleExtras'
import type { Tile } from '../api/types'
import { SafeImg, initialsOf } from '../components/SafeImg'
import { CircleAction } from '../ds/CircleAction'
import { SkeletonRow, nameGradient, Empty } from '../ds'
import { FocusGroup } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { PosterRow } from './title/Sections'
import { TitleClock } from './title/TitleClock'

/**
 * A person of a title's cast: the portrait, the name, what they do, when they were born and their story,
 * then the films and series of theirs the household's libraries play, and what they are known for. Opened
 * from Cast & Crew (`/person/<name>`, with the hub's person id in `?id=` when the cast entry has one; else the
 * person is looked up by name). A neutral dark page, as the reference TV app has it.
 *
 * Born, the biography and the department come from GET /people/{id} (a hub with person ids); on a hub
 * without it the page shows the name, the portrait and the rows, and nothing in place of the rest.
 */
export function PersonScreen() {
  const name = decodeURIComponent(useParams().name ?? '')
  const [params] = useSearchParams()
  const rawId = params.get('id')
  const hubId = rawId?.startsWith('tmdb:person:') ? rawId : null
  const state = useLocation().state as { photo?: string | null; character?: string | null } | null
  const go = useGo()
  const detail = usePersonDetail(hubId)
  const person = usePersonId(name, rawId ? rawId.replace(/^tmdb:person:/, '') : undefined)
  const credits = usePersonCredits(detail.data ? null : person.data)
  const owned = usePersonTiles(detail.data ? null : person.data)
  const d = detail.data
  const data = credits.data
  const photo = d?.photo ?? data?.photo ?? state?.photo ?? null
  const fromDetail = (pick: (c: PersonCredit) => boolean) => (d?.credits ?? []).filter(pick).map(creditTile)
  const inLibrary = d ? fromDetail((c) => c.in_library) : owned.tiles.filter((t) => t.sources.some((s) => s.playable_in_app))
  const known = d ? d.known_for.map(creditTile) : (data?.known_for ?? []).map(asTile)
  const elsewhere = d ? fromDetail((c) => !c.in_library) : owned.tiles.filter((t) => !t.sources.some((s) => s.playable_in_app))
  const loading = (!!hubId && detail.isPending) || (!d && (person.isPending || (!!person.data && (credits.isPending || owned.pending))))
  const notFound = !loading && !d && !person.data
  // Focus opens on Filmography, with the whole head of the page in view (as the reference app does).
  useRestoreFocus(!loading, filmographyIdOf(d, person.data) ? 'person:filmography' : inLibrary.length ? `person:library::${inLibrary[0]!.id}` : 'person:empty')
  const role = d?.known_for_department ? departmentRole(d.known_for_department) : data?.credits.length || known.length ? 'Actor' : null
  const born = bornText(d?.birthday, d?.deathday)
  const filmographyId = filmographyIdOf(d, person.data)

  return (
    <div className="pp" data-testid="person-page">
      <TitleClock />
      <div className="pp-page">
        <header className="pp-head">
          <div className="pp-photo">
            <SafeImg className="art" src={photo} alt="" fallback={<span className="pp-initials" style={{ background: nameGradient(name) }}>{initialsOf(name)}</span>} />
          </div>
          <div className="pp-info">
            <h1 className="pp-name">{d?.name || data?.name || name}</h1>
            {role && <p className="pp-role">{role}</p>}
            {born && <p className="pp-born"><span>Born</span>{born}</p>}
            {d?.biography && <p className="pp-bio">{d.biography}</p>}
            {!d?.biography && state?.character && <p className="pp-as">As {state.character}</p>}
            {notFound && <p className="pp-bio">No details are available for this person.</p>}
            <FocusGroup focusKey="person:actions" className="pp-actions">
              {filmographyId && (
                <CircleAction pill focusKey="person:filmography" label="Filmography" testId="person-filmography" className="pp-pill"
                  onEnter={() => go(`/search/actor/${encodeURIComponent(filmographyId)}?name=${encodeURIComponent(d?.name || data?.name || name)}`)} />
              )}
              {notFound && (
                <CircleAction pill focusKey="person:empty" icon="search" label={`Search for ${name}`} className="pp-pill" onEnter={() => go(`/search?q=${encodeURIComponent(name)}`)} />
              )}
            </FocusGroup>
          </div>
        </header>

        {loading && <SkeletonRow layout="poster" count={6} />}
        <PosterRow title="Movies & Shows in your libraries" scope="person:library" focusKey="person:library" tiles={inLibrary} testId="person-library" />
        <PosterRow title="Known For" scope="person:known" focusKey="person:known" tiles={known} testId="person-known" />
        <PosterRow title="More Movies & Shows" scope="person:more" focusKey="person:more" tiles={elsewhere} testId="person-more" />
        {!loading && (person.data || d) && !inLibrary.length && !known.length && !elsewhere.length && <Empty icon="film" title="No titles listed for this person" />}
      </div>
    </div>
  )
}

const filmographyIdOf = (d: { tmdb_id: number } | undefined, id: string | null | undefined) => (d ? String(d.tmdb_id) : id)

/** "September 2, 1996 (30 years)"; "May 1, 1940 – June 3, 2020 (80 years)". */
export function bornText(birthday?: string | null, deathday?: string | null, now = new Date()): string | null {
  if (!birthday || !/^\d{4}-\d{2}-\d{2}/.test(birthday)) return null
  const day = (iso: string) => { const [y, m, dd] = iso.slice(0, 10).split('-').map(Number); return new Date(Date.UTC(y!, m! - 1, dd!)) }
  const fmt = (dt: Date) => dt.toLocaleDateString(undefined, { month: 'long', day: 'numeric', year: 'numeric', timeZone: 'UTC' })
  const b = day(birthday)
  const end = deathday && /^\d{4}-\d{2}-\d{2}/.test(deathday) ? day(deathday) : now
  let age = end.getUTCFullYear() - b.getUTCFullYear()
  if (end.getUTCMonth() < b.getUTCMonth() || (end.getUTCMonth() === b.getUTCMonth() && end.getUTCDate() < b.getUTCDate())) age--
  return `${fmt(b)}${deathday ? ` – ${fmt(end)}` : ''} (${age} years)`
}

function departmentRole(dept: string): string {
  return ({ Acting: 'Actor', Directing: 'Director', Writing: 'Writer', Production: 'Producer', Sound: 'Composer', Camera: 'Cinematographer', Editing: 'Editor' } as Record<string, string>)[dept] ?? dept
}

function creditTile(c: PersonCredit): Tile {
  return { id: c.id, kind: c.kind === 'tv' ? 'show' : 'movie', title: c.title, year: c.year ?? null, poster: c.poster ?? null, backdrop: c.backdrop ?? null, sources: c.sources ?? [], is_favorite: false }
}

function asTile(c: Filmography['known_for'][number]): Tile {
  return { id: c.id, kind: c.kind === 'tv' ? 'show' : 'movie', title: c.title, year: c.year ?? null, poster: c.poster ?? null, sources: [], is_favorite: false }
}
