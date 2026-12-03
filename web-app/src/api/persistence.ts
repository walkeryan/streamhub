import { createSyncStoragePersister } from '@tanstack/query-sync-storage-persister'
import { persistQueryClientRestore, persistQueryClientSubscribe } from '@tanstack/react-query-persist-client'
import type { Query, QueryClient } from '@tanstack/react-query'
import { useSession } from '../store/session'

/**
 * A few cheap answers are kept in this browser between launches, so Home paints straight away from
 * the last snapshot and is then read again from the server. Only Home and who the caller is are
 * kept: they are what the first screen waits on. (The profile itself is kept by the session store;
 * a copy of /profiles here went stale whenever the app changed the profile locally, accepting the
 * notice for one.) A new build discards the snapshot (its shape may have changed), and so does a
 * day without a launch.
 *
 * Signing out, or in as someone else, clears the query cache (every sign-in path does), and the
 * snapshot follows the cache, so nothing of one profile is shown to the next. What is kept is never
 * an adult listing: Home is asked for without them.
 */
export const PERSIST_KEY = 'sh.queries.v1'
export const PERSIST_MAX_AGE_MS = 24 * 60 * 60 * 1000
const PERSISTED = new Set(['home', 'me', 'disclaimer'])

function persisted(query: Query): boolean {
  const [name, profile] = query.queryKey
  if (!PERSISTED.has(String(name)) || query.state.status !== 'success') return false
  // Only the signed-in profile's answers (the disclaimer is nobody's): a switch leaves no trace.
  return name === 'disclaimer' || profile === useSession.getState().profile?.id
}

/** localStorage, or nothing at all where it is unavailable or full (a private window, a TV quirk). */
const storage = {
  getItem: (key: string) => { try { return localStorage.getItem(key) } catch { return null } },
  setItem: (key: string, value: string) => { try { localStorage.setItem(key, value) } catch { /* full or blocked */ } },
  removeItem: (key: string) => { try { localStorage.removeItem(key) } catch { /* blocked */ } },
}

export async function restoreQueries(queryClient: QueryClient): Promise<void> {
  // A query nobody watches is normally dropped after five minutes. These are kept as long as the
  // snapshot is, or the snapshot would lose Home whenever another screen stayed open that long.
  for (const name of PERSISTED) queryClient.setQueryDefaults([name], { gcTime: PERSIST_MAX_AGE_MS })
  const persister = createSyncStoragePersister({ storage, key: PERSIST_KEY, throttleTime: 2_000 })
  const options = {
    queryClient,
    persister,
    maxAge: PERSIST_MAX_AGE_MS,
    buster: __BUILD_ID__,
    dehydrateOptions: { shouldDehydrateQuery: persisted, shouldDehydrateMutation: () => false },
  }
  try {
    await persistQueryClientRestore(options)
  } catch {
    // An unreadable snapshot is no snapshot; the app reads everything from the server.
  }
  // Whatever was restored is read again when first shown, however recently it was kept: a snapshot
  // paints the screen, the server has the last word. (The disclaimer is otherwise read once per
  // launch, so a new version would be missed.)
  void queryClient.invalidateQueries({ predicate: (query) => PERSISTED.has(String(query.queryKey[0])) }, { cancelRefetch: false })
  persistQueryClientSubscribe(options)
}
