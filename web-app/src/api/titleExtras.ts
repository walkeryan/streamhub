import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from './client'
import type { Tile } from './types'
import { useSession } from '../store/session'

/**
 * The title page's metadata that the hub is about to carry (branch feat/hub-title-metadata): who directed or
 * created it, its studios, trailers & extras, reviews, and a person's biography. Typed here as optional until
 * the schema has them; each section of the page shows only when its data is there, so the page is right on
 * the hub of today and fills in on the next one with nothing more to wire.
 *
 * Endpoints the current hub does not have are only asked for when the title shows it comes from a hub that
 * has them (its detail carries `crew`), so a current hub never sees a request it would refuse.
 */

export interface CrewMember { id?: string | null; name: string; job: string; department: string; photo?: string | null }
export interface Studio { id: string; tmdb_id: number; name: string; logo?: string | null }
export interface SubtitleTrack { language: string; codec?: string; forced: boolean; external?: boolean; title?: string }
export interface TitleVideo {
  id: string; name: string; type: string; site: 'YouTube' | 'Vimeo'; key: string; official: boolean
  language?: string | null; published_at?: string | null; thumbnail?: string | null; url: string
}
export interface TitleReview {
  id: string; author: string; username?: string | null; avatar?: string | null; rating?: number | null
  created_at?: string | null; updated_at?: string | null; excerpt: string; content: string; url?: string | null
}
export interface TitleExtras { id: string; videos: TitleVideo[]; reviews: TitleReview[] }
export interface PersonCredit {
  id: string; title: string; kind: 'movie' | 'tv'; year?: number | null; release_date?: string | null; poster?: string | null
  backdrop?: string | null; rating?: number | null; roles: string[]; jobs: string[]; departments: string[]
  episode_count?: number | null; in_library: boolean; sources: Tile['sources']
}
export interface PersonDetail {
  id: string; tmdb_id: number; name: string; photo?: string | null; known_for_department?: string | null
  birthday?: string | null; deathday?: string | null; place_of_birth?: string | null; biography?: string | null
  imdb_id?: string | null; known_for: PersonCredit[]; credits: PersonCredit[]; attribution?: string
}

/** What a title detail may carry beyond today's schema. */
export interface TitleMetadata {
  crew?: CrewMember[]
  studios?: Studio[]
  cast?: { id?: string | null; name?: string; character?: string; photo?: string | null }[]
}

type Get = (path: string, init?: { signal?: AbortSignal; params?: { path?: Record<string, string | number>; query?: Record<string, string | number> } }) =>
  Promise<{ data?: unknown; error?: unknown; response: Response }>
/** Paths the generated schema does not list yet. */
const get = (api as unknown as { GET: Get }).GET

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

/** Trailers & extras and reviews of a title, from a hub that has them (`ready`: the detail carries crew). */
export function useTitleExtras(id: string | undefined, ready: boolean) {
  const sc = useScope()
  return useQuery({
    queryKey: ['title-extras', ...sc, id],
    enabled: !!id && ready,
    retry: false,
    staleTime: 3_600_000,
    queryFn: ({ signal }) => unwrap<TitleExtras>(get('/titles/{id}/extras', { signal, params: { path: { id: id! } } })),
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
    queryFn: ({ signal }) => unwrap<PersonDetail>(get('/people/{id}', { signal, params: { path: { id: id! } } })),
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
    queryFn: ({ signal }) => unwrap<{ tiles: Tile[] }>(get('/discover/{section}', { signal, params: { path: { section: kind }, query: { company: studio!.tmdb_id, page: 1 } } })),
  })
  return (q.data?.tiles ?? []).filter((t) => t.id !== exclude).slice(0, 20)
}
