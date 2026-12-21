import { useQuery } from '@tanstack/react-query'
import { API_BASE, api, unwrap } from './client'
import type { AuthTokens } from './types'
import type { components } from './schema'

export type SetupStatus = components['schemas']['SetupStatus']
export type SetupPublicAddress = components['schemas']['SetupPublicAddress']

const SET_UP: SetupStatus = { required: false, allowed_here: false }

/**
 * GET /setup: is this a fresh server whose owner has not been chosen yet? Asked only while signed out.
 * A server from before the wizard (404), or one that does not answer, counts as set up: the sign-in
 * screen then shows and says what it can.
 */
export function useSetupStatus(enabled: boolean) {
  return useQuery({
    queryKey: ['setup-status'], enabled, retry: false, staleTime: 30_000,
    queryFn: async ({ signal }) => {
      const response = await fetch(`${API_BASE}/setup`, { signal, cache: 'no-store' }).catch((e: unknown) => {
        if (signal.aborted) throw e
        return null
      })
      if (!response?.ok) return SET_UP
      return await response.json().catch(() => SET_UP) as SetupStatus
    },
  })
}

export const setup = {
  /** Name the owner and choose their password; answers the owner's session. Once per server. */
  claim: (name: string, password: string) => unwrap<AuthTokens>(api.POST('/setup/admin', { body: { name, password } })),
  publicAddress: (signal?: AbortSignal) => unwrap<SetupPublicAddress>(api.GET('/setup/public-address', { signal })),
}
