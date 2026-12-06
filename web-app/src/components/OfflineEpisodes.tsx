import { useEffect, useState } from 'react'
import { authenticatedFetch } from '../api/client'
import { useMe } from '../api/me'
import { inShell } from '../shell'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { GlassIconButton } from '../ds'
import { FocusGroup } from '../nav/Focusable'
import { Button, Chip } from './ui'

type Preferences = { enabled: boolean; wifi: boolean; mib: number }
interface OfflineStore {
  useAuthenticatedFetch: (fn: typeof authenticatedFetch) => void
  settings: (profile: string) => Preferences
  setSettings: (profile: string, prefs: Preferences) => void
  onWifi: () => boolean
  save: (id: string) => Promise<unknown>
  purge: (profile: string, sid: string) => Promise<void>
  reconcile: () => Promise<void>
}
const script = '/offline/store.js'
const supported = () =>
  !inShell() &&
  window.isSecureContext &&
  !!navigator.serviceWorker &&
  !!window.indexedDB &&
  !!window.crypto?.subtle &&
  !!navigator.locks
const openStore = async (): Promise<OfflineStore> => {
  // The service worker also uses this public module. Load its runtime URL in development and production.
  const url = new URL(script, window.location.origin).href
  const store: OfflineStore = await import(/* @vite-ignore */ url)
  store.useAuthenticatedFetch(authenticatedFetch)
  return store
}
const defaults = { enabled: false, wifi: true, mib: 512 }
function sessionId(token: string | null) {
  try {
    return JSON.parse(atob(token!.split('.')[1]!.replace(/-/g, '+').replace(/_/g, '/'))).sid as string
  } catch {
    return null
  }
}

export function useOfflineSession() {
  useEffect(() => {
    if (!supported()) return
    const reconcile = () => {
      const profile = useSession.getState().profile?.id
      if (profile && localStorage.getItem('sh.offline.prefs.' + profile))
        void openStore()
          .then((s) => s.reconcile())
          .catch(() => {})
    }
    const off = useSession.subscribe((next, old) => {
      const previous = sessionId(old.access)
      if (previous && old.profile && (!next.profile || previous !== sessionId(next.access))) {
        if (localStorage.getItem('sh.offline.prefs.' + old.profile.id))
          void openStore()
            .then((s) => s.purge(old.profile!.id, previous))
            .catch(() => {})
      }
    })
    reconcile()
    window.addEventListener('online', reconcile)
    return () => {
      off()
      window.removeEventListener('online', reconcile)
    }
  }, [])
}

export function OfflineSettings() {
  const profile = useSession((s) => s.profile?.id)
  const me = useMe()
  const [prefs, setPrefs] = useState(defaults)
  const [store, setStore] = useState<OfflineStore>()
  useEffect(() => {
    if (!profile || !supported() || me.data?.shared_device) return
    let active = true
    void openStore()
      .then((s) => {
        if (active) {
          setStore(s)
          setPrefs(s.settings(profile))
        }
      })
      .catch(() => {})
    return () => {
      active = false
    }
  }, [profile, me.data?.shared_device])
  if (!profile || me.data?.shared_device || !store) return null
  function change(update: Partial<Preferences>) {
    const value = { ...prefs, ...update }
    store!.setSettings(profile!, value)
    setPrefs(value)
  }
  return (
    <section className="acct-group" aria-label="Offline episodes" data-testid="offline-setting">
      <section className="acct-field">
        <h3 className="acct-kicker">Offline episodes</h3>
        <FocusGroup focusKey="pb:offline" className="acct-chips">
          <Chip focusKey="pbo:offline:on" pressed={prefs.enabled} onEnter={() => change({ enabled: true })}>On</Chip>
          <Chip focusKey="pbo:offline:off" pressed={!prefs.enabled} onEnter={() => change({ enabled: false })}>Off</Chip>
        </FocusGroup>
        <p className="acct-small">
          Save the next episode from a library that allows downloads. Copies stay available on this device for up to
          24 hours.
        </p>
      </section>
      {prefs.enabled && (
        <>
          <section className="acct-field">
            <h3 className="acct-kicker">Download over</h3>
            <FocusGroup focusKey="pb:offline-net" className="acct-chips">
              <Chip focusKey="pbo:offline-net:wifi" pressed={prefs.wifi} onEnter={() => change({ wifi: true })}>Wi-Fi only</Chip>
              <Chip focusKey="pbo:offline-net:any" pressed={!prefs.wifi} onEnter={() => change({ wifi: false })}>Any network</Chip>
            </FocusGroup>
            {prefs.wifi && !store.onWifi() && (
              <p className="acct-small">Waiting for confirmed Wi-Fi. Choose Any network to allow downloads on this connection.</p>
            )}
          </section>
          <section className="acct-field">
            <h3 className="acct-kicker">Device storage limit</h3>
            <FocusGroup focusKey="pb:offline-limit" className="acct-chips" role="group" label="Download storage limit">
              {[250, 512, 1024, 2048].map((mib) => (
                <Chip key={mib} focusKey={`pbo:offline-limit:${mib}`} pressed={prefs.mib === mib} onEnter={() => change({ mib })}>
                  {mib} MiB
                </Chip>
              ))}
            </FocusGroup>
          </section>
        </>
      )}
      <div className="acct-actions">
        <Button
          focusKey="pb:offline:open"
          onEnter={() => {
            window.location.assign('/offline/index.html')
          }}
        >
          Open downloads
        </Button>
      </div>
    </section>
  )
}

/** The title page's download control: one of the glass buttons beside Play, so it carries no words of its own. */
export function OfflineEpisodeAction({ id, focusKey }: { id: string; focusKey: string }) {
  const profile = useSession((s) => s.profile?.id)
  const me = useMe()
  const [busy, setBusy] = useState(false)
  const toast = useUi((s) => s.toast)
  if (!profile || !supported() || me.data?.shared_device) return null
  async function save() {
    setBusy(true)
    try {
      const store = await openStore()
      if (!store.settings(profile!).enabled) throw new Error('Enable offline episodes in Playback settings first.')
      await store.save(id)
      toast('Episode saved for offline viewing.', 'success')
    } catch (e) {
      toast(e instanceof Error ? e.message : 'Episode download failed.', 'error')
    } finally {
      setBusy(false)
    }
  }
  return (
    <GlassIconButton
      focusKey={focusKey}
      icon="download"
      label={busy ? 'Saving episode…' : 'Download episode'}
      disabled={busy}
      status={busy ? 'busy' : undefined}
      onEnter={() => void save()}
      testId="title-offline"
    />
  )
}

export function useDownloadNextEpisode(id: string | null | undefined) {
  const profile = useSession((s) => s.profile?.id)
  const toast = useUi((s) => s.toast)
  useEffect(() => {
    if (!id || !profile || !supported() || !localStorage.getItem('sh.offline.prefs.' + profile)) return
    let active = true
    const download = async () => {
      const store = await openStore()
      const prefs = store.settings(profile)
      if (!active || !navigator.onLine || !prefs.enabled || (prefs.wifi && !store.onWifi())) return
      try {
        await store.save(id)
      } catch (e) {
        if (active) toast(e instanceof Error ? e.message : 'Next episode download failed.', 'error')
      }
    }
    const online = () => {
      void download().catch(() => {})
    }
    online()
    const connection = (navigator as Navigator & { connection?: EventTarget }).connection
    connection?.addEventListener('change', online)
    window.addEventListener('online', online)
    return () => {
      active = false
      connection?.removeEventListener('change', online)
      window.removeEventListener('online', online)
    }
  }, [id, profile, toast])
}
