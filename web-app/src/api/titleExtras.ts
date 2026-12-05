import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from './client'
import type { CrewMember, Person, Studio, TitleDetail, TitleExtras, TitleRecap, Tile } from './types'
import { useSession } from '../store/session'

/** The title page's extra metadata from the hub: crew, studios, trailers & extras, reviews and person pages. */

export type { CrewMember, Studio, SubtitleTrack, TitleVideo, TitleReview, TitleExtras, TitleRecap, PersonCredit } from './types'
export type PersonDetail = Person

/** What a title detail carries beyond the basics. */
export interface TitleMetadata { crew?: CrewMember[]; studios?: Studio[]; cast?: TitleDetail['cast'] }

function useScope() {
  const id = useSession((s) => s.profile?.id ?? null)
  const restricted = useSession((s) => s.profile?.content_restricted ?? null)
  return [id, restricted] as const
}

/** "Directed by Brian Duffield", "Created by …", or null when the crew is not known. */
export function creditLine(crew: CrewMember[] | undefined): string | null {
  if (!crew?.length) return null
  const names = (job: string) => [...new Set(crew.filter((c) => c.job === job).map((c) => c.name))]
  const directors = names('Director')
  if (directors.length) return `Directed by ${list(directors.slice(0, 3))}`
  const creators = names('Creator')
  if (creators.length) return `Created by ${list(creators.slice(0, 3))}`
  return null
}

function list(names: string[]): string {
  return names.length <= 1 ? names.join('') : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
}

/** Trailers & extras and reviews of a title. */
export function useTitleExtras(id: string | undefined, ready = true) {
  const sc = useScope()
  return useQuery({
    queryKey: ['title-extras', ...sc, id],
    enabled: !!id && ready,
    retry: false,
    staleTime: 3_600_000,
    queryFn: ({ signal }) => unwrap<TitleExtras>(api.GET('/titles/{id}/extras', { signal, params: { path: { id: id! } } })),
  })
}

/** The full plot of a film or an episode (spoilers included), asked for once the page has drawn. */
export function useTitleRecap(id: string | undefined, ready = true) {
  const sc = useScope()
  return useQuery({
    queryKey: ['title-recap', ...sc, id],
    enabled: !!id && ready,
    retry: false,
    staleTime: 6 * 3_600_000,
    queryFn: ({ signal }) => unwrap<TitleRecap>(api.GET('/titles/{id}/recap', { signal, params: { path: { id: id! } } })),
  })
}

/** A person's page (biography, birthday, every credit), when the opener knows the person's hub id. */
export function usePersonDetail(id: string | null | undefined) {
  const sc = useScope()
  return useQuery({
    queryKey: ['person-detail', ...sc, id],
    enabled: !!id && id.startsWith('tmdb:person:'),
    retry: false,
    staleTime: 24 * 3_600_000,
    queryFn: ({ signal }) => unwrap<Person>(api.GET('/people/{id}', { signal, params: { path: { id: id! } } })),
  })
}

/** More from a title's first studio (discover by company), once the hub names studios. */
export function useStudioTiles(studio: Studio | undefined, kind: 'movies' | 'shows', exclude: string) {
  const sc = useScope()
  const q = useQuery({
    queryKey: ['studio-more', ...sc, studio?.tmdb_id ?? null, kind],
    enabled: !!studio,
    retry: false,
    staleTime: 3_600_000,
    queryFn: ({ signal }) => unwrap<{ tiles: Tile[] }>(api.GET('/discover/{section}', { signal, params: { path: { section: kind }, query: { company: studio!.tmdb_id, page: 1 } } })),
  })
  return (q.data?.tiles ?? []).filter((t) => t.id !== exclude).slice(0, 20)
}
