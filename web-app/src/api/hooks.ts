import { useInfiniteQuery, useMutation, useQueries, useQuery, useQueryClient, type QueryClient, type UseQueryResult } from '@tanstack/react-query'
import { z } from 'zod'
import { api, ok, refreshMe, tokenless, unwrap } from './client'
import { useCan } from './me'
import { useSession } from '../store/session'
import { mergeProgrammes } from '../lib/guideWindow'
import { isOpenRequest, refetchMsFor, tileRequest, tilesRefetchMs } from '../lib/requests'
import { MIN_QUERY } from '../lib/searchQuery'
import type { PlaybackDescriptor, Recording, RecordingList, RecordingRule, RecordingRuleList, Room, RoomDescriptorQuery, RoomJoin, RoomJoined, TvAppRelease } from './types'
import type {
  PlaybackOptions, BrowseJumps, BrowsePage, ChannelGroup, ChannelsResult, Disclaimer, EpgData, HomeData, LanguageCount, Profile, Programme, SearchResult, SearchSectionName,
  Settings, ShelfList, Source, SourceCreate, Theme, SimilarTitles, Tile, TitleActivity, TitleDetail, MediaKind, MediaRequest, Notice, RequestList, RequestManagerSettings,
} from './types'

const useProfileId = () => useSession((s) => s.profile?.id ?? null)
// Previous pages may be retained only within the same profile.
function useProfilePlaceholder<T>() {
  const profileId = useProfileId()
  return (data: T | undefined, query?: { queryKey: readonly unknown[] }) => query?.queryKey[1] === profileId ? data : undefined
}

export const qk = {
  profiles: ['profiles'] as const,
  disclaimer: ['disclaimer'] as const,
  home: ['home'] as const,
  sources: ['sources'] as const,
  favorites: ['favorites'] as const,
  watchlist: ['watchlist'] as const,
  settings: ['settings'] as const,
}

export const useProfiles = () =>
  useQuery({ queryKey: [...qk.profiles, useProfileId()], queryFn: () => unwrap<Profile[]>(api.GET('/profiles')) })

export const useDisclaimer = () =>
  useQuery({ queryKey: qk.disclaimer, queryFn: () => unwrap<Disclaimer>(api.GET('/disclaimer')), staleTime: Infinity })

/** The published TV build, or null when this server publishes none (the endpoint answers 404). */
export const useTvRelease = () =>
  useQuery({
    queryKey: ['tv-release'],
    queryFn: async () => {
      const r = await api.GET('/app/tv')
      return r.response.status === 404 ? null : unwrap<TvAppRelease>(Promise.resolve(r))
    },
    staleTime: 5 * 60_000,
  })

/** Home's query, shared by the screen and the early start at launch (`prefetchHome`). */
const homeQuery = (profileId: string | null) => ({
  queryKey: [...qk.home, profileId] as const,
  queryFn: () => unwrap<HomeData>(api.GET('/home')),
  staleTime: 30_000,
})

/**
 * Ask for Home as soon as the stored session names a profile, alongside /auth/me and /profiles
 * instead of after them: the screen waits on those before it mounts, Home's own request need not.
 */
export function prefetchHome(queryClient: QueryClient): void {
  const profileId = useSession.getState().profile?.id
  if (profileId && useSession.getState().access) void queryClient.prefetchQuery(homeQuery(profileId))
}

export const useHome = () => useQuery({
  ...homeQuery(useProfileId()),
  // Only while one of its posters shows a request on its way, so that chip and bar keep up.
  refetchInterval: (query) => tilesRefetchMs([...(query.state.data?.hero ?? []), ...(query.state.data?.rows ?? []).flatMap((row) => row.tiles)]),
})

/** A server from before the unified search sends titles and channels only: read it as the same shape. */
function completeSearch(r: Partial<SearchResult>): SearchResult {
  const results = r.results ?? [...(r.play_here ?? []), ...(r.open_in_app ?? [])]
  const channels = r.channels ?? [], programmes = r.programmes ?? []
  const all = (rows: unknown[]) => ({ count: rows.length, more: false })
  return {
    ...r, results, channels, programmes, play_here: r.play_here ?? [], open_in_app: r.open_in_app ?? [],
    sections: r.sections ?? { titles: all(results), channels: all(channels), programmes: all(programmes) },
    order: r.order ?? ['programmes', 'channels', 'titles'], attribution: r.attribution ?? 'Availability data by JustWatch',
  }
}

/** One search across titles, channels and guide broadcasts. `expand` names the sections asked for in full
 *  ("Show more"). Asked twice for every query (see `searchView`): `discover: false` is what the hub itself
 *  holds and answers at once; with discovery the server also asks the metadata provider, which takes as
 *  long as that provider does, and only the titles are needed from it. */
export const useSearch = (q: string, expand: readonly SearchSectionName[], discover: boolean) => {
  const profile = useProfileId()
  const key = q.trim().toLowerCase().replace(/\s+/g, ' ')
  const full = [...expand].sort().join(',')
  return useQuery<SearchResult>({
    queryKey: ['search', profile, key, full, discover, useSession((s) => s.profile?.languages.join(','))],
    enabled: key.length >= MIN_QUERY,
    staleTime: 30_000,
    queryFn: async ({ signal }) => completeSearch(await unwrap<Partial<SearchResult>>(api.GET('/search', {
      signal, params: { query: { q: q.trim(), ...(full ? { expand: full } : {}), ...(discover ? { kinds: 'movie,show,vod,series,actor' } : { discover: false }) } },
    }))),
  })
}

/**
 * What a search shows from its two answers. The hub's own comes first and is the page: its titles keep
 * their places. The titles discovery adds (the ones the server names in `discovered`, or, from a server
 * that names none, the ones the first answer did not have) go after them, so nothing on screen moves.
 */
export function searchView(local: SearchResult, full: SearchResult | undefined): SearchResult {
  if (!full) return local
  const have = new Set(local.results.map((t) => t.id))
  const named = full.discovered ? new Set(full.discovered) : null
  const added = full.results.filter((t) => !have.has(t.id) && (!named || named.has(t.id)))
  const titles = { count: Math.max(full.sections.titles.count, local.results.length + added.length), more: local.sections.titles.more || full.sections.titles.more }
  return { ...local, actors: full.actors ?? [], results: [...local.results, ...added], sections: { ...local.sections, titles }, metadata_available: full.metadata_available, attribution: full.attribution }
}

export const useTitle = (id: string | undefined) =>
  useQuery({
    queryKey: ['title', useProfileId(), id],
    enabled: !!id,
    // While a request for it is on its way the page follows it, at the pace of its phase; otherwise it is read once.
    refetchInterval: (query) => {
      const request = query.state.data ? tileRequest(query.state.data) : null
      return request ? refetchMsFor([request.phase]) : false
    },
    queryFn: () => unwrap<TitleDetail>(api.GET('/titles/{id}', { params: { path: { id: id! } } })),
  })

/** What the household did with a title. Loaded after the title itself; never holds the page up. */
export const useTitleActivity = (id: string | undefined) =>
  useQuery({
    queryKey: ['title-activity', useProfileId(), id],
    enabled: !!id,
    staleTime: 30_000,
    queryFn: () => unwrap<TitleActivity>(api.GET('/titles/{id}/activity', { params: { path: { id: id! } } })),
  })

/** More like this: the metadata provider's recommendations, with what plays here ticked. */
export const useSimilarTitles = (id: string | undefined) =>
  useQuery({
    queryKey: ['title-similar', useProfileId(), id],
    enabled: !!id,
    staleTime: 10 * 60_000,
    queryFn: () => unwrap<SimilarTitles>(api.GET('/titles/{id}/similar', { params: { path: { id: id! } } })),
  })

export interface BrowseFilters { include_adult?: boolean; source_id?: string; language?: string; q?: string; category?: string; genre?: string; sort?: 'added' | 'title' | 'release' | 'year' | 'rating'; order?: 'asc' | 'desc' }
/**
 * A browse grid that loads as it scrolls, both ways: it starts at `start` (page 1, or wherever a jump on the
 * side rail landed) and grows down with the next pages and up with the earlier ones.
 */
export const useBrowsePages = (section: string, f: BrowseFilters, start: number, enabled = true) =>
  useInfiniteQuery({
    queryKey: ['browse', useProfileId(), section, f, 'pages', start],
    enabled,
    initialPageParam: start,
    queryFn: ({ pageParam }) => unwrap<BrowsePage>(api.GET('/browse/{section}', { params: { path: { section }, query: { ...f, page: pageParam } } })),
    getNextPageParam: (last, _all, param) => (last.has_more && last.tiles?.length ? (last.page ?? param) + 1 : undefined),
    getPreviousPageParam: (first, _all, param) => ((first.page ?? param) > 1 ? (first.page ?? param) - 1 : undefined),
  })

/** Where each letter, year, rating or month starts in the same listing: the grid's side rail. */
export const useBrowseJumps = (section: string, f: BrowseFilters, enabled = true) =>
  useQuery({
    queryKey: ['browse-jumps', useProfileId(), section, f],
    enabled,
    staleTime: 60_000,
    queryFn: () => unwrap<BrowseJumps>(api.GET('/browse/{section}/jumps', { params: { path: { section }, query: f } })),
  })

/** Every shelf of a section with its first titles: what Movies and Shows open on. */
export const useBrowseShelves = (section: string, f: Pick<BrowseFilters, 'source_id' | 'language' | 'include_adult'> & { limit_rows?: number; limit_items?: number }, enabled = true) =>
  useQuery({
    queryKey: ['browse-shelves', useProfileId(), section, f],
    enabled,
    queryFn: () => unwrap<ShelfList>(api.GET('/browse/{section}/shelves', { params: { path: { section }, query: f } })),
  })

export const useBrowseCategories = (section: string, f: BrowseFilters) =>
  useQuery({ queryKey: ['browse-categories', useProfileId(), section, f], queryFn: () => unwrap<Array<{ name: string; count: number }>>(api.GET('/browse/{section}/categories', { params: { path: { section }, query: f } })) })
export const useBrowseLanguages = (section: string, scope: Pick<BrowseFilters, 'source_id' | 'include_adult'>) =>
  useQuery({ queryKey: ['browse-languages', useProfileId(), section, scope], queryFn: () => unwrap<LanguageCount[]>(api.GET('/browse/{section}/languages', { params: { path: { section }, query: scope } })) })

export interface ChannelFilters { country?: string; group?: string; language?: string; favorites?: boolean; q?: string; source_id?: string; limit?: number; offset?: number; has_epg?: boolean; include_hidden?: boolean }
export const useChannels = (f: ChannelFilters, enabled = true) => {
  const preferred = useSession((s) => s.profile?.languages.join(',') ?? '')
  return useQuery({
    queryKey: ['channels', useProfileId(), f, preferred],
    enabled,
    placeholderData: useProfilePlaceholder<ChannelsResult & { total?: number; offset?: number; limit?: number }>(),
    queryFn: () => unwrap<ChannelsResult & { total?: number; offset?: number; limit?: number }>(api.GET('/channels', { params: { query: f } })),
  })
}

type ChannelPage = ChannelsResult & { total?: number; offset?: number; limit?: number }
/** The guide's channels, a page at a time: the next page starts where the loaded ones end. */
export const useChannelPages = (f: ChannelFilters, limit: number) => {
  const preferred = useSession((s) => s.profile?.languages.join(',') ?? '')
  return useInfiniteQuery({
    queryKey: ['channels', useProfileId(), { ...f, limit }, preferred, 'pages'],
    initialPageParam: 0,
    queryFn: ({ pageParam }) => unwrap<ChannelPage>(api.GET('/channels', { params: { query: { ...f, limit, offset: pageParam } } })),
    getNextPageParam: (last, pages) => {
      const loaded = pages.reduce((n, p) => n + (p.channels?.length ?? 0), 0)
      // A server that sends no total is asked again for as long as its pages come back full.
      const more = last.total != null ? loaded < last.total : (last.channels?.length ?? 0) >= limit
      return more && last.channels?.length ? loaded : undefined
    },
  })
}

export const useChannelGroups = (filters: ChannelFilters = {}, enabled = true) => {
  const preferred = useSession((s) => s.profile?.languages.join(',') ?? '')
  return useQuery({ enabled, queryKey: ['channel-groups', useProfileId(), filters, preferred], queryFn: () => unwrap<ChannelGroup[]>(api.GET('/channels/groups', { params: { query: filters } })) })
}

export const useLanguages = () =>
  useQuery({ queryKey: ['channel-languages', useProfileId()], queryFn: () => unwrap<LanguageCount[]>(api.GET('/channels/languages')) })

export interface EpgRequest { ids: string[]; from: number; to: number; enabled: boolean }
export interface EpgChunks { byChannel: Record<string, Programme[]>; loading: boolean[]; error: unknown; retryFailed: () => void }
// Not a closure: the same function on every render is what lets the merged schedule keep its identity until an answer changes.
const mergeEpg = (results: UseQueryResult<EpgData>[]): EpgChunks => {
  const lists = new Map<string, Programme[][]>()
  for (const r of results) for (const [id, list] of Object.entries(r.data ?? {})) lists.set(id, [...(lists.get(id) ?? []), list])
  return {
    byChannel: Object.fromEntries([...lists].map(([id, parts]) => [id, mergeProgrammes(parts)])),
    loading: results.map((r) => r.isLoading),
    retryFailed: () => { for (const result of results) if (result.isError) void result.refetch() },
    error: results.find((r) => r.error)?.error ?? null,
  }
}
/**
 * The guide's programmes, asked for by page of channels and by span of hours. Every request is cached
 * on its own, so loading more channels or later hours never asks again for what is on screen.
 */
export const useEpgChunks = (requests: EpgRequest[]): EpgChunks => {
  const profile = useProfileId()
  return useQueries({
    queries: requests.map((r) => {
      const from = new Date(r.from).toISOString(), to = new Date(r.to).toISOString()
      return {
        queryKey: ['epg', profile, r.ids.join(','), from, to],
        enabled: r.enabled && r.ids.length > 0,
        staleTime: 60_000,
        queryFn: () => unwrap<EpgData>(api.GET('/epg', { params: { query: { channel_ids: r.ids.join(','), from, to } } })),
      }
    }),
    combine: mergeEpg,
  })
}

export const useFavorites = () =>
  useQuery({ queryKey: [...qk.favorites, useProfileId()], queryFn: () => unwrap<Tile[]>(api.GET('/favorites')) })

// Contract leaves the /watchlist GET response untyped; the server returns Tile[] (assumed).
export const useWatchlist = () =>
  useQuery({
    queryKey: [...qk.watchlist, useProfileId()],
    queryFn: async () => {
      const r = await fetch('/api/v1/watchlist', { headers: authHeader() })
      if (!r.ok) throw new Error('watchlist')
      return (await r.json()) as Tile[]
    },
  })

export const useHistory = () =>
  useQuery({ queryKey: ['history', useProfileId()], queryFn: () => unwrap<Tile[]>(api.GET('/history')) })

function authHeader(): Record<string, string> {
  const raw = localStorage.getItem('sh.session.v1')
  try {
    const t = raw ? (JSON.parse(raw) as { access?: string }).access : undefined
    return t ? { authorization: `Bearer ${t}` } : {}
  } catch {
    return {}
  }
}

export const useSources = () => useQuery({ queryKey: [...qk.sources, useProfileId()], queryFn: () => unwrap<Source[]>(api.GET('/sources')) })
export const useSettings = () => useQuery({ queryKey: [...qk.settings, useProfileId()], queryFn: () => unwrap<Settings>(api.GET('/settings')) })
export const useThemes = () => useQuery({ queryKey: ['themes'], queryFn: () => unwrap<Theme[]>(api.GET('/themes')) })

const registrySchema = z.array(
  z.object({
    key: z.string().optional(),
    service_key: z.string().optional(),
    name: z.string().optional(),
    web_url: z.string().optional(),
    supports_title_link: z.boolean().optional(),
  }).passthrough(),
)
export interface ServiceInfo { key: string; name?: string; web_url?: string }
export const useServiceRegistry = () =>
  useQuery({
    queryKey: ['service-registry'],
    queryFn: async (): Promise<ServiceInfo[]> => {
      const { data } = await api.GET('/services/registry')
      const parsed = registrySchema.safeParse(data)
      if (!parsed.success) return []
      return parsed.data.flatMap((s) => {
        const key = s.key ?? s.service_key
        return key ? [{ key, name: s.name, web_url: s.web_url }] : []
      })
    },
    staleTime: 10 * 60_000,
  })

/* ---------- mutations ---------- */
export function useToggleFavorite() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: async (v: { kind: MediaKind; id: string; on: boolean }) => {
      if (v.on) await ok(api.PUT('/favorites', { body: { kind: v.kind, id: v.id } }))
      else await ok(api.DELETE('/favorites', { params: { query: { kind: v.kind, id: v.id } } }))
    },
    onSuccess: () => {
      for (const k of [qk.favorites, qk.home, ['channels'], ['title'], ['search'], ['browse'], ['browse-shelves'], ['history']]) void qc.invalidateQueries({ queryKey: k })
    },
  })
}

export function useToggleWatchlist() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: async (v: { id: string; on: boolean }) => {
      if (v.on) await ok(api.PUT('/watchlist', { body: { id: v.id } }))
      else await ok(api.DELETE('/watchlist', { params: { query: { id: v.id } } }))
    },
    onSuccess: () => {
      for (const k of [qk.watchlist, qk.home, ['title']]) void qc.invalidateQueries({ queryKey: k })
    },
  })
}

export function useCreateSource() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (body: SourceCreate) => unwrap<Source>(api.POST('/sources', { body })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: qk.sources }),
  })
}

export function useDeleteSource() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => ok(api.DELETE('/sources/{id}', { params: { path: { id } } })),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: qk.sources })
      void qc.invalidateQueries({ queryKey: qk.home })
    },
  })
}

export function usePatchProfile() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (v: { id: string; patch: Partial<Profile> }) =>
      ok(api.PATCH('/profiles/{id}', { params: { path: { id: v.id } }, body: v.patch as Profile })),
    onSuccess: () => {
      for (const queryKey of [qk.profiles, ['current-profile'], qk.home, ['channels'], ['channel-groups'], ['search'], ['browse'], ['epg'], ['playback-options']]) void qc.invalidateQueries({ queryKey })
    },
  })
}

/** The longest name the hub keeps (PATCH /profiles/{id}: 400 invalid_name past it). */
export const NAME_MAX = 40
/** A name as the hub stores it: trimmed, with inner runs of spaces made one. */
export const cleanName = (raw: string) => raw.trim().replace(/\s+/g, ' ')
/** Why a typed name would be refused before asking, or null. Taken names are the hub's to say (409 name_taken). */
export const nameProblem = (raw: string) => !cleanName(raw) ? 'Enter a name.' : cleanName(raw).length > NAME_MAX ? `A name can be at most ${NAME_MAX} characters.` : null

/**
 * Rename the person behind a profile: oneself, or anyone for a user manager. The hub keeps the user's name in
 * step; everything that shows it is refreshed here, so the top bar, the profile picker, Who's watching and
 * Users read the new name without a reload.
 */
export function useRenameProfile() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (v: { profileId: string; name: string }) =>
      ok(api.PATCH('/profiles/{id}', { params: { path: { id: v.profileId } }, body: { name: cleanName(v.name) } as Profile })),
    onSuccess: (_done, v) => {
      const { profile, setProfile } = useSession.getState()
      if (profile?.id === v.profileId) setProfile({ ...profile, name: cleanName(v.name) })
      for (const queryKey of [qk.profiles, ['current-profile'], ['users'], ['switchable'], ['audit']]) void qc.invalidateQueries({ queryKey })
      refreshMe()
    },
  })
}

export const playbackOptions = (id: string, source_id?: string, signal?: AbortSignal) =>
  unwrap<PlaybackOptions>(api.GET('/playback/options', { signal, params: { query: { id, source_id } } }))
export const usePlaybackOptions = (id?: string) => useQuery({
  queryKey: ['playback-options', useProfileId(), id, useSession((s) => s.profile?.languages.join(','))],
  enabled: !!id,
  queryFn: ({ signal }) => playbackOptions(id!, undefined, signal),
})

/* ---------- requests & notices ---------- */
const REQUEST_VIEWS = [['requests'], ['title'], ['search'], ['discover'], qk.home] as const

// Approval, downloading and arrival happen elsewhere (another profile, the request manager), so these
// lists poll: as often as the busiest request in them needs, and (react-query's default, said here
// because it is relied on) not at all while the tab is hidden.
export const useRequests = (scope: 'mine' | 'all', enabled = true) =>
  useQuery({
    queryKey: ['requests', useProfileId(), scope],
    enabled,
    staleTime: 0,
    refetchInterval: (query) => refetchMsFor((query.state.data?.requests ?? []).map((r) => r.progress.phase)),
    refetchIntervalInBackground: false,
    queryFn: () => unwrap<RequestList>(api.GET('/requests', { params: { query: { scope } } })),
  })

/**
 * The open request for a title, with everything the server knows about it (the title itself carries only
 * the phase and the percentage). Found among the requests this profile may list; undefined when it is
 * somebody else's and this profile may not see those.
 */
export function useOpenRequestFor(titleId: string | undefined, enabled: boolean): MediaRequest | undefined {
  const all = useCan('requests.approve')
  const { data } = useRequests(all ? 'all' : 'mine', enabled && !!titleId)
  return enabled ? data?.requests.find((r) => r.title_id === titleId && isOpenRequest(r.state)) : undefined
}

export const useNotices = () =>
  useQuery({
    queryKey: ['notices', useProfileId()],
    staleTime: 0,
    refetchInterval: 60_000,
    queryFn: async () => (await unwrap<{ notices: Notice[] }>(api.GET('/notices'))).notices,
  })

export function useCreateRequest() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (body: { media_type: 'movie' | 'tv'; tmdb_id: number; seasons?: number[] | null }) =>
      unwrap<MediaRequest>(api.POST('/requests', { body })),
    onSuccess: () => { for (const queryKey of REQUEST_VIEWS) void qc.invalidateQueries({ queryKey }) },
  })
}

/** "Check again": the server asks the request manager about this request now, or sends an unsent one again. */
export function useRefreshRequest() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => unwrap<MediaRequest>(api.POST('/requests/{id}/refresh', { params: { path: { id } } })),
    onSuccess: () => { for (const queryKey of REQUEST_VIEWS) void qc.invalidateQueries({ queryKey }) },
  })
}

export function useDecideRequest() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (v: { id: string; approve: boolean; note?: string }) =>
      unwrap<MediaRequest>(api.POST(v.approve ? '/requests/{id}/approve' : '/requests/{id}/decline', { params: { path: { id: v.id } }, body: { note: v.note?.trim() || null } })),
    onSuccess: () => { for (const queryKey of REQUEST_VIEWS) void qc.invalidateQueries({ queryKey }) },
  })
}

export function useReadNotice() {
  const qc = useQueryClient()
  const profileId = useProfileId()
  return useMutation({
    mutationFn: (id: string) => unwrap<Notice>(api.POST('/notices/{id}/read', { params: { path: { id } } })),
    // The banner leaves at once; the server copy follows.
    onMutate: (id) => qc.setQueryData<Notice[]>(['notices', profileId], (list) => list?.map((n) => (n.id === id ? { ...n, read_at: new Date().toISOString() } : n))),
    onSettled: () => void qc.invalidateQueries({ queryKey: ['notices'] }),
  })
}

export const useRequestManager = (enabled: boolean) =>
  useQuery({ queryKey: ['request-manager', useProfileId()], enabled, queryFn: () => unwrap<RequestManagerSettings>(api.GET('/settings/request_manager')) })

/* ---------- watch rooms ---------- */
// Public unless asked otherwise: listed on Home for everyone signed in who may join and watch the title.
export const createRoom = (body: { id: string; variant_id?: string | null; audio_track?: number | null; public?: boolean }) => unwrap<Room>(api.POST('/rooms', { body: { public: true, ...body } }))
export const joinRoom = (code: string, body: RoomJoin) => unwrap<RoomJoined>(api.POST('/rooms/{code}/join', { params: { path: { code } }, body }))
/** A member's descriptor as it is now. The member token is the credential; the seat does not change. */
export const roomDescriptor = (code: string, query: RoomDescriptorQuery) => unwrap<PlaybackDescriptor>(tokenless.GET('/rooms/{code}/descriptor', { params: { path: { code }, query } }))
export const closeRoom = (code: string) => ok(api.DELETE('/rooms/{code}', { params: { path: { code } } }))
/** The host opens the room to everyone signed in, or makes it private (its code and link still work). */
export const setRoomPublic = (code: string, on: boolean) => unwrap<Room>(api.PATCH('/rooms/{code}', { params: { path: { code } }, body: { public: on } }))
/** Public rooms this profile could join now; Home's banner. Polled: rooms open and end on their own. */
export const usePublicRooms = (enabled = true) =>
  useQuery({
    queryKey: ['rooms', useProfileId()],
    enabled,
    retry: false,
    refetchInterval: 20_000,
    queryFn: async () => (await unwrap<{ rooms: Room[] }>(api.GET('/rooms'))).rooms,
  })
/** The join screen: who is in the room changes while it is open, so it polls. A refusal is an answer, not a fault to retry. */
export const useRoomInfo = (code: string | undefined, poll = true) =>
  useQuery({
    queryKey: ['room', useProfileId(), code],
    enabled: !!code,
    retry: false,
    staleTime: 0,
    refetchInterval: poll ? 5000 : false,
    queryFn: () => unwrap<Room>(api.GET('/rooms/{code}', { params: { path: { code: code! } } })),
  })

/* ---------- recordings ---------- */
const RECORDING_VIEWS = [['recordings'], ['recording-rules'], ['epg'], ['channels'], ['search']] as const
const refreshRecordings = (qc: ReturnType<typeof useQueryClient>) => { for (const queryKey of RECORDING_VIEWS) void qc.invalidateQueries({ queryKey }) }

// The recorder starts, finishes and fails recordings on its own clock, so the Recordings screen polls;
// places that only ask whether recording is on (navigation, the guide) take what is cached.
export const useRecordings = (enabled = true, poll = true) =>
  useQuery({
    queryKey: ['recordings', useProfileId()],
    enabled,
    staleTime: poll ? 0 : 60_000,
    refetchInterval: poll ? 60_000 : false,
    queryFn: () => unwrap<RecordingList>(api.GET('/recordings')),
  })

export const useRecordingRules = (enabled = true) =>
  useQuery({ queryKey: ['recording-rules', useProfileId()], enabled, staleTime: 0, queryFn: () => unwrap<RecordingRuleList>(api.GET('/recording-rules')) })

export function useScheduleRecording() {
  const qc = useQueryClient()
  return useMutation({
    // All three: programme ids change with every guide refresh, channel and start find it again.
    mutationFn: (body: { programme_id: string; channel_id: string; start: string; priority?: number; confirmed_conflicts?: number }) => unwrap<Recording>(api.POST('/recordings', { body })),
    onSettled: () => refreshRecordings(qc),
  })
}

export function useDeleteRecording() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => ok(api.DELETE('/recordings/{id}', { params: { path: { id } } })),
    onSettled: () => refreshRecordings(qc),
  })
}

export function useCreateRecordingRule() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (body: { kind: RecordingRule['kind']; match: string; channel_id?: string | null; new_only?: boolean; keep?: number | null; pad_before_s?: number | null; pad_after_s?: number | null }) =>
      unwrap<RecordingRule>(api.POST('/recording-rules', { body })),
    onSettled: () => refreshRecordings(qc),
  })
}

export function usePatchRecordingRule() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (v: { id: string; patch: { match?: string; channel_id?: string | null; new_only?: boolean; keep?: number | null; pad_before_s?: number | null; pad_after_s?: number | null; enabled?: boolean } }) =>
      unwrap<RecordingRule>(api.PATCH('/recording-rules/{id}', { params: { path: { id: v.id } }, body: v.patch })),
    onSettled: () => refreshRecordings(qc),
  })
}

export function useDeleteRecordingRule() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => ok(api.DELETE('/recording-rules/{id}', { params: { path: { id } } })),
    onSettled: () => refreshRecordings(qc),
  })
}
