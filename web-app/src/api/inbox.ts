import { useEffect } from 'react'
import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from './client'
import type { Inbox } from './types'
import { inTvShell } from '../shell'
import { useOwnerInbox } from '../store/ownerInbox'
import { useSession } from '../store/session'

/** How often an open page asks for its inbox when the server does not say. */
export const INBOX_POLL_MS = 10_000

/**
 * Asks the server what the owner sent to this device: short messages, and streams the owner stopped. It asks
 * every ten seconds, only while the tab is visible. On a TV the app itself asks and draws the message, so the
 * page stays quiet there: one device, one asker, and a message shows once.
 */
export function useInbox(): void {
  const profileId = useSession((s) => s.profile?.id ?? null)
  const signedIn = useSession((s) => !!s.access)
  useQuery({
    queryKey: ['inbox', profileId],
    // The answer goes to the store here, not from the cache: the server gives each item once. The request is not
    // cancelled when this unmounts, because an answer thrown away is a message lost. An answer that comes back
    // after another profile took the device is dropped: it was for the one before.
    queryFn: async () => {
      const inbox = await unwrap<Inbox>(api.GET('/inbox'))
      if (useSession.getState().profile?.id === profileId) useOwnerInbox.getState().take(inbox)
      return inbox
    },
    enabled: signedIn && !!profileId && !inTvShell(),
    refetchInterval: (query) => {
      const seconds = query.state.data?.poll_s
      return typeof seconds === 'number' && seconds > 0 ? Math.min(60, Math.max(5, seconds)) * 1000 : INBOX_POLL_MS
    },
    refetchIntervalInBackground: false,
    staleTime: 0,
    retry: false,
  })
}

/** Mounted once per signed-in profile. Another profile starts with nothing waiting. */
export function InboxWatch(): null {
  useInbox()
  useEffect(() => () => useOwnerInbox.getState().clear(), [])
  return null
}
