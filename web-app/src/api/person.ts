import { useQueries, useQuery } from '@tanstack/react-query'
import { api, unwrap } from './client'
import type { paths } from './types'
import type { Tile } from './types'
import { useSession } from '../store/session'

/**
 * A person of a title's cast: who they are and what they are in. The title's cast names people without an
 * id, so a person is found by name through the search's actor matches (kinds=actor asks the metadata
 * provider only for people), then their credits and the titles of theirs this household can play.
 */
export type Filmography = paths['/people/{person_id}/credits']['get']['responses'][200]['content']['application/json']
type Search = paths['/search']['get']['responses'][200]['content']['application/json']
type Discovery = paths['/discover/{section}']['get']['responses'][200]['content']['application/json']

const norm = (s: string) => s.normalize('NFKD').replace(/[̀-ͯ]/g, '').toLowerCase().trim()
function useScope() {
  const id = useSession((s) => s.profile?.id ?? null)
  const restricted = useSession((s) => s.profile?.content_restricted ?? null)
  return [id, restricted] as const
}

async function findPerson(name: string, signal?: AbortSignal): Promise<string | null> {
  const found = await unwrap<Search>(api.GET('/search', { signal, params: { query: { q: name, kinds: 'actor', limit: 1 } } }))
  const actors = found.actors ?? []
  return (actors.find((a) => norm(a.name) === norm(name)) ?? actors[0])?.id ?? null
}

const personQuery = (name: string | undefined, id: string | undefined, sc: readonly unknown[]) => ({
  queryKey: ['person-id', ...sc, id ?? null, name ?? null],
  enabled: !!(id || (name && name.length >= 2)),
  staleTime: 24 * 3_600_000,
  queryFn: ({ signal }: { signal?: AbortSignal }) => (id ? Promise.resolve(id) : findPerson(name!, signal)),
})

/** The metadata provider's id of a person, known already (`id`) or looked up by name. */
export function usePersonId(name: string | undefined, id?: string) {
  const sc = useScope()
  return useQuery(personQuery(name, id, sc))
}

export function usePersonCredits(personId: string | null | undefined) {
  const sc = useScope()
  return useQuery({
    queryKey: ['actor-credits', ...sc, personId, 'all', 1],
    enabled: !!personId,
    retry: false,
    queryFn: ({ signal }) => unwrap<Filmography>(api.GET('/people/{person_id}/credits', { signal, params: { path: { person_id: Number(personId) }, query: { kind: 'all', page: 1 } } })),
  })
}

const discoverByActor = (section: 'movies' | 'shows', actor: string, signal?: AbortSignal) =>
  unwrap<Discovery>(api.GET('/discover/{section}', { signal, params: { path: { section }, query: { actor: Number(actor), page: 1 } } }))

/** A person's films and series as tiles (with their sources), most popular first, movies and shows interleaved. */
export function usePersonTiles(personId: string | null | undefined) {
  const sc = useScope()
  const [movies, shows] = useQueries({
    queries: (['movies', 'shows'] as const).map((section) => ({
      queryKey: ['search-collection', ...sc, 'actor', personId, section, 1],
      enabled: !!personId,
      retry: false,
      queryFn: ({ signal }: { signal?: AbortSignal }) => discoverByActor(section, personId!, signal),
    })),
  })
  const tiles: Tile[] = interleave(movies?.data?.tiles ?? [], shows?.data?.tiles ?? [])
  return { tiles, pending: !!personId && (movies!.isPending || shows!.isPending) }
}

function interleave<T>(a: T[], b: T[]): T[] {
  const out: T[] = []
  for (let i = 0; i < Math.max(a.length, b.length); i++) { if (a[i]) out.push(a[i]!); if (b[i]) out.push(b[i]!) }
  return out
}

/**
 * More from this cast: the films and series of a title's first few people, best known first, without the
 * title itself and without repeats. Three people at most, so the page asks the provider little.
 */
export function useCastTiles(names: string[], exclude: string[]) {
  const sc = useScope()
  const people = names.slice(0, 3)
  const ids = useQueries({ queries: people.map((name) => personQuery(name, undefined, sc)) })
  const lists = useQueries({
    queries: ids.map((q, i) => ({
      queryKey: ['cast-more', ...sc, q.data ?? null, people[i]],
      enabled: !!q.data,
      retry: false,
      staleTime: 3_600_000,
      queryFn: async ({ signal }: { signal?: AbortSignal }) => {
        const [m, s] = await Promise.all([discoverByActor('movies', q.data!, signal), discoverByActor('shows', q.data!, signal)])
        return interleave(m.tiles, s.tiles)
      },
    })),
  })
  const seen = new Set(exclude)
  const tiles: Tile[] = []
  // One from each person in turn, so the row is not all one actor's.
  for (let i = 0; i < 20; i++) for (const l of lists) {
    const t = l.data?.[i]
    if (t && !seen.has(t.id)) { seen.add(t.id); tiles.push(t) }
  }
  return tiles.slice(0, 20)
}
