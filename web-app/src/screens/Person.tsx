import type { CSSProperties } from 'react'
import { useLocation, useParams, useSearchParams } from 'react-router'
import { usePersonCredits, usePersonId, usePersonTiles, type Filmography } from '../api/person'
import type { Tile } from '../api/types'
import { SafeImg, initialsOf } from '../components/SafeImg'
import { Clock } from '../ds/Clock'
import { CircleAction } from '../ds/CircleAction'
import { useArtTint } from '../ds/ArtTint'
import { HRow, MediaTile, Section, SkeletonRow, nameGradient, Empty } from '../ds'
import { FocusGroup } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'

/**
 * A person of a title's cast: the portrait, the name, what they do, then the films and series of theirs the
 * household's libraries play, and what they are known for. Opened from Cast & Crew (`/person/<name>`; the
 * metadata provider's id in `?id=` when the opener knows it, else the person is looked up by name). The page
 * takes its colour from the portrait.
 *
 * Born, the biography and other departments (directing, writing) are not in the hub's answer yet: the page
 * shows them when the API carries them (see the report in docs), and nothing in their place until then.
 */
export function PersonScreen() {
  const name = decodeURIComponent(useParams().name ?? '')
  const [params] = useSearchParams()
  const state = useLocation().state as { photo?: string | null; character?: string | null } | null
  const go = useGo()
  const person = usePersonId(name, params.get('id') ?? undefined)
  const credits = usePersonCredits(person.data)
  const owned = usePersonTiles(person.data)
  const data = credits.data
  const photo = data?.photo ?? state?.photo ?? null
  const tint = useArtTint(photo)
  const inLibrary = owned.tiles.filter((t) => t.sources.some((s) => s.playable_in_app))
  const known = (data?.known_for ?? []).map(asTile)
  const elsewhere = owned.tiles.filter((t) => !t.sources.some((s) => s.playable_in_app))
  const loading = person.isPending || (!!person.data && (credits.isPending || owned.pending))
  const notFound = !person.isPending && !person.data
  useRestoreFocus(!loading, inLibrary.length ? `person:library::${inLibrary[0]!.id}` : person.data ? 'person:filmography' : 'person:empty')
  const role = data?.credits.length || known.length ? 'Actor' : null

  return (
    <div className="pp" data-testid="person-page" data-tinted={tint ? 'true' : 'false'} style={tint ? { '--tp-tint': tint } as CSSProperties : undefined}>
      <div className="pp-bg" aria-hidden="true" />
      <Clock className="tp-clock" />
      <div className="pp-page">
        <header className="pp-head">
          <div className="pp-photo">
            <SafeImg className="art" src={photo} alt="" fallback={<span className="pp-initials" style={{ background: nameGradient(name) }}>{initialsOf(name)}</span>} />
          </div>
          <div className="pp-info">
            <h1 className="pp-name">{data?.name || name}</h1>
            {role && <p className="pp-role">{role}</p>}
            {state?.character && <p className="pp-as">{state.character}</p>}
            {notFound && <p className="pp-bio">No details are available for this person.</p>}
            <FocusGroup focusKey="person:actions" className="pp-actions">
              {person.data && (
                <CircleAction pill focusKey="person:filmography" icon="film" label="Filmography" testId="person-filmography"
                  onEnter={() => go(`/search/actor/${encodeURIComponent(person.data!)}?name=${encodeURIComponent(data?.name || name)}`)} />
              )}
              {!person.data && !person.isPending && (
                <CircleAction pill focusKey="person:empty" icon="search" label={`Search for ${name}`} onEnter={() => go(`/search?q=${encodeURIComponent(name)}`)} />
              )}
            </FocusGroup>
          </div>
        </header>

        {loading && <SkeletonRow layout="poster" count={6} />}
        {inLibrary.length > 0 && <PosterRow title="Movies & Shows in your libraries" scope="person:library" tiles={inLibrary} testId="person-library" />}
        {known.length > 0 && <PosterRow title="Known For" scope="person:known" tiles={known} testId="person-known" />}
        {elsewhere.length > 0 && <PosterRow title="More Movies & Shows" scope="person:more" tiles={elsewhere} testId="person-more" />}
        {!loading && person.data && !inLibrary.length && !known.length && !elsewhere.length && <Empty icon="film" title="No titles listed for this person" />}
      </div>
    </div>
  )
}

function asTile(c: Filmography['known_for'][number]): Tile {
  return { id: c.id, kind: c.kind === 'tv' ? 'show' : 'movie', title: c.title, year: c.year ?? null, poster: c.poster ?? null, sources: [], is_favorite: false }
}

function PosterRow({ title, scope, tiles, testId }: { title: string; scope: string; tiles: Tile[]; testId: string }) {
  return (
    <Section className="tp-section" title={title} testId={testId}>
      <HRow focusKey={scope} className="tp-similar-row">
        {tiles.map((t) => <MediaTile key={t.id} tile={t} scope={scope} mark="availability" captionBelow />)}
      </HRow>
    </Section>
  )
}
