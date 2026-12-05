import { useCreateSource, useDeleteSource, useServiceRegistry, useSources } from '../api/hooks'
import { ErrorState, Skeleton } from '../components/ui'
import { Icon } from '../components/Icon'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { hueOf } from '../lib/util'
import { useUi } from '../store/ui'
import { SERVICES } from './Sources'

/**
 * Settings' streaming services: the services this household subscribes to, ticked in a list. Each one is a
 * StreamHub source of type streaming_service (the same switch as on the Sources screen), so a title a ticked
 * service carries is labelled "Open in app" and opens there. Shown to whoever may manage sources.
 */
export function StreamingServicesPicker() {
  const sources = useSources()
  const registry = useServiceRegistry()
  const create = useCreateSource()
  const del = useDeleteSource()
  const toast = useUi((s) => s.toast)
  const on = (sources.data ?? []).filter((s) => s.type === 'streaming_service')
  // The hub's own list of services first (it knows which ones it can hand off to), then the others the Sources
  // screen offers, then any already switched on that neither names.
  const hub = (registry.data ?? []).map((r) => ({ key: r.key, name: r.name ?? SERVICES.find((s) => s.key === r.key)?.name ?? r.key }))
  const known = [...hub, ...SERVICES.filter((s) => !hub.some((h) => h.key === s.key))]
  const all = [...known, ...on.filter((s) => s.service_key && !known.some((k) => k.key === s.service_key)).map((s) => ({ key: s.service_key!, name: s.name }))]
  const toggle = (svc: { key: string; name: string }) => {
    const existing = on.find((s) => s.service_key === svc.key)
    if (existing) del.mutate(existing.id, { onSuccess: () => toast(`${svc.name} removed.`), onError: (e) => toast(e.message, 'error') })
    else create.mutate({ type: 'streaming_service', name: svc.name, service_key: svc.key, config: {} }, { onSuccess: () => toast(`${svc.name} added.`, 'success'), onError: (e) => toast(e.message, 'error') })
  }
  return <section className="px-set-section" data-testid="settings-services">
    <p className="acct-note">Select the streaming services you subscribe to. Titles they carry are marked “Open in app” in StreamHub and open in that service.</p>
    {sources.error ? <ErrorState error={sources.error} onRetry={() => void sources.refetch()} />
      : sources.isPending ? <div className="px-svc-list">{Array.from({ length: 6 }, (_, i) => <Skeleton key={i} className="px-svc-skel" />)}</div>
      : <FocusGroup focusKey="set:svc" className="px-svc-list" role="group" label="Streaming services">
        {all.map((svc) => {
          const checked = on.some((s) => s.service_key === svc.key)
          return <Focusable key={svc.key} focusKey={`set:svc:${svc.key}`} className="px-svc fx-none" role="checkbox" aria={{ checked }} label={svc.name}
            data-testid={`set-svc-${svc.key}`} onEnter={() => toggle(svc)}>
            <span className="px-svc-logo" aria-hidden="true" style={{ ['--h' as string]: hueOf(svc.key) }}>{svc.name.replace(/[^A-Za-z0-9+]/g, '').slice(0, 2)}</span>
            <span className="px-svc-name">{svc.name}</span>
            <span className="px-svc-box" aria-hidden="true">{checked && <Icon name="check" size={16} />}</span>
          </Focusable>
        })}
      </FocusGroup>}
  </section>
}
