import { useEffect, useRef } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { api, unwrap } from './client'
import type { Source } from './types'
import { useSession } from '../store/session'

const CATALOG_KEYS = new Set(['home', 'discover', 'channels', 'channel-groups', 'channel-languages', 'browse', 'browse-shelves', 'browse-categories', 'browse-languages', 'browse-genres', 'search', 'title', 'playback-options', 'epg', 'sports'])
function fingerprint(sources: Source[]) {
  return JSON.stringify([...sources].sort((a, b) => a.id.localeCompare(b.id)).map((source) => [
    source.id, source.enabled, source.status, source.last_sync, source.name, source.priority,
    Object.entries(source.counts ?? {}).sort(([a], [b]) => a.localeCompare(b)),
  ]))
}

/** While a source imports, catalog views are read again at most this often (and once more when it ends). */
const SYNC_REFRESH_MS = 60_000

/** One shared source query; no catalog-wide polling. Refresh active views only
 * when the source snapshot changes, with a faster interval during an import.
 * An import changes the snapshot at every poll (counts, last sync): it refreshes the views when it
 * starts, at most once a minute while it runs, and when it ends, not every five seconds (which
 * rebuilt Home, every row and tile of it, the whole time). */
export function useCatalogFreshness(profileId: string | undefined) {
  const qc = useQueryClient()
  const seen = useRef<{ profile: string; fingerprint: string; syncing: boolean } | null>(null)
  const sources = useQuery({
    queryKey: ['sources', profileId], enabled: !!profileId,
    queryFn: () => {
      if (useSession.getState().profile?.id !== profileId) throw new Error('Profile changed.')
      return unwrap<Source[]>(api.GET('/sources'))
    },
    staleTime: 15_000,
    refetchOnWindowFocus: true,
    refetchInterval: (query) => query.state.data?.some((source) => source.status === 'syncing') ? 5_000 : 60_000,
    refetchIntervalInBackground: false,
  })
  const lastRefresh = useRef(0)
  const trailing = useRef<number | undefined>(undefined)
  useEffect(() => () => window.clearTimeout(trailing.current), [])
  useEffect(() => {
    if (!profileId || !sources.data || useSession.getState().profile?.id !== profileId) return
    const next = fingerprint(sources.data)
    const syncing = sources.data.some((source) => source.status === 'syncing')
    const known = seen.current?.profile === profileId
    if (known && seen.current?.fingerprint === next) return
    const wasSyncing = known && !!seen.current?.syncing
    seen.current = { profile: profileId, fingerprint: next, syncing }
    const refresh = () => {
      window.clearTimeout(trailing.current)
      trailing.current = undefined
      lastRefresh.current = Date.now()
      if (useSession.getState().profile?.id !== profileId) return
      void qc.invalidateQueries({ predicate: (query) => query.queryKey[1] === profileId && CATALOG_KEYS.has(String(query.queryKey[0])) }, { cancelRefetch: false })
    }
    const wait = lastRefresh.current + SYNC_REFRESH_MS - Date.now()
    if (!(syncing && wasSyncing) || wait <= 0) refresh()
    else if (trailing.current === undefined) trailing.current = window.setTimeout(refresh, wait)
  }, [profileId, sources.data, qc])
}
