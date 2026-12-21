import { useEffect, useState, type ReactNode } from 'react'
import { Icon, type IconName } from '../components/Icon'
import { Modal } from '../components/ui'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useSession } from '../store/session'
import { CHROMECAST_ID, chromecastConnect, loadChromecast, useChromecast } from './chromecast'
import { armPlayOn, castRequest, disarmPlayOn } from './controller'
import { guessDevice, type DeviceKind } from './deviceName'
import { canPlayOn, usePlayOnHold, usePlayOnUi, type PlayOnRequest } from './usePlayOn'
import { receiverName } from './receiverPrefs'
import './playOn.css'

export interface PlayOnTargetInfo { id: string; name: string; kind?: DeviceKind; online?: boolean; asks_first?: boolean }

const ICONS: Record<DeviceKind, IconName> = { tv: 'tv', xbox: 'gamepad', phone: 'phone', tablet: 'phone', desktop: 'laptop', browser: 'globe' }
export const kindIcon = (kind: DeviceKind | undefined): IconName => ICONS[kind ?? 'tv'] ?? 'tv'

/** A Play control that also answers a long press with "Play on…". Lays out as if it were not there. */
export function PlayOnHold({ request, children }: { request: PlayOnRequest | null; children: ReactNode }) {
  const props = usePlayOnHold(request)
  return <span className="play-on-hold" data-play-on={canPlayOn() && request ? 'true' : undefined} {...props}>{children}</span>
}

/** This account's other open devices that can receive, while `open`. */
function useTargets(open: boolean) {
  const [targets, setTargets] = useState<PlayOnTargetInfo[] | null>(null)
  const [error, setError] = useState('')
  useEffect(() => {
    if (!open) { setTargets(null); setError(''); return }
    let alive = true
    let timer = 0
    const abort = new AbortController()
    const poll = async () => {
      try {
        const data = await castRequest<{ targets: PlayOnTargetInfo[] }>('targets', 'GET', undefined, abort.signal)
        if (alive) { setTargets(data.targets); setError('') }
      } catch (e) {
        if (alive && !abort.signal.aborted) setError((e as Error).message)
      } finally {
        if (alive) timer = window.setTimeout(() => void poll(), 3000)
      }
    }
    void poll()
    return () => { alive = false; abort.abort(); window.clearTimeout(timer) }
  }, [open])
  return { targets, error }
}

/**
 * The "Play on…" sheet: this device first, then the account's other devices that are open and can
 * receive, each with what it is and whether it is responding. Mounted once (PlayOnHost).
 */
export function PlayOnSheet() {
  const request = usePlayOnUi((s) => s.request)
  const close = usePlayOnUi((s) => s.close)
  const profileName = useSession((s) => s.profile?.name)
  const { targets, error } = useTargets(!!request)
  // Chromecast and Google TV devices: the browser finds them, and its own picker chooses one.
  const cast = useChromecast()
  useEffect(() => { if (request) void loadChromecast() }, [request])
  const showCast = cast.ready && (cast.devices || cast.connected)
  const chooseCast = async () => {
    const r = request
    if (!r || !(await chromecastConnect())) return
    close()
    armPlayOn({ id: CHROMECAST_ID, name: useChromecast.getState().device ?? 'Chromecast' })
    r.start()
  }
  const here = guessDevice(navigator.userAgent, profileName, navigator.maxTouchPoints)
  const first = targets?.find((t) => t.online !== false)
  const choose = (target: PlayOnTargetInfo | null) => {
    const r = request
    close()
    if (!r) return
    if (target) armPlayOn({ id: target.id, name: target.name }); else disarmPlayOn()
    r.start()
  }
  const status = (t: PlayOnTargetInfo) => t.online === false ? 'Not responding' : t.asks_first ? 'Asks before playing' : 'Ready'
  return (
    <Modal open={!!request} onClose={close} title="Play on…" firstFocusKey={first ? `playon:${first.id}` : 'playon:here'} variant="sheet" testId="play-on-sheet">
      {request && <p className="play-on-what" data-testid="play-on-title">{request.title}</p>}
      <FocusGroup focusKey="playon:list" className="play-on-list" role="list" label="Devices">
        <Focusable focusKey="playon:here" className="play-on-row fx-flat" role="listitem" label={`This device, ${receiverName(here.name)}`} onEnter={() => choose(null)} data-testid="play-on-here">
          <span className="play-on-icon" aria-hidden="true"><Icon name={kindIcon(here.kind)} size={22} /></span>
          <span className="play-on-copy"><strong>This device</strong><span className="play-on-meta">{receiverName(here.name)}</span></span>
        </Focusable>
        {targets?.map((t) => (
          <Focusable key={t.id} focusKey={`playon:${t.id}`} className="play-on-row fx-flat" role="listitem" label={`${t.name}, ${status(t)}`}
            onEnter={() => choose(t)} data-testid="play-on-target" data={{ kind: t.kind ?? 'tv', online: t.online !== false ? 'true' : 'false' }}>
            <span className="play-on-icon" aria-hidden="true"><Icon name={kindIcon(t.kind)} size={22} /></span>
            <span className="play-on-copy"><strong>{t.name}</strong><span className="play-on-meta">{status(t)}</span></span>
            <span className="play-on-dot" data-online={t.online !== false} aria-hidden="true" />
          </Focusable>
        ))}
        {showCast && (
          <Focusable focusKey="playon:chromecast" className="play-on-row fx-flat" role="listitem" label={cast.connected ? `${cast.device ?? 'Chromecast'}, connected` : 'Chromecast, choose a device'}
            onEnter={() => void chooseCast()} data-testid="play-on-chromecast">
            <span className="play-on-icon" aria-hidden="true"><Icon name="cast" size={22} /></span>
            <span className="play-on-copy"><strong>{cast.connected ? cast.device ?? 'Chromecast' : 'Chromecast'}</strong><span className="play-on-meta">{cast.connected ? 'Connected' : 'Choose a Chromecast or Google TV'}</span></span>
            {cast.connected && <span className="play-on-dot" data-online="true" aria-hidden="true" />}
          </Focusable>
        )}
      </FocusGroup>
      {targets === null && !error && <p role="status" className="play-on-note">Looking for your devices…</p>}
      {targets?.length === 0 && !showCast && <p role="status" className="play-on-note" data-testid="play-on-empty">No other devices are open. Open StreamHub on your TV, phone or Xbox while signed in as you, and it shows up here.</p>}
      {error && <p role="alert" className="play-on-note play-on-error">{error}</p>}
    </Modal>
  )
}
