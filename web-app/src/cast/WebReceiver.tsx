import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router'
import { Button, Modal } from '../components/ui'
import { grantAudioConsent } from '../player/audioConsent'
import type { CastCommand, CastPlayback } from '../player/castNative'
import { remotePlayer, type RemoteSnapshot } from '../player/remotePlayer'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { castRequest, type ReceiverSync } from './controller'
import { guessDevice } from './deviceName'
import { receiverName, useReceiverPrefs } from './receiverPrefs'

const IDLE_MS = 3000
const ACTIVE_MS = 1500
const LOAD_MS = 60_000
/** A sync that has had no answer by now is given up and sent again: one lost request must not leave the remote waiting. */
const SYNC_TIMEOUT_MS = 8000

/** A signal that aborts with `outer` or after `ms`, whichever comes first; `done` lets go of both. */
function within(outer: AbortSignal, ms: number): { signal: AbortSignal; done: () => void } {
  const inner = new AbortController()
  const stop = () => inner.abort()
  const timer = window.setTimeout(stop, ms)
  if (outer.aborted) stop()
  else outer.addEventListener('abort', stop, { once: true })
  return { signal: inner.signal, done: () => { window.clearTimeout(timer); outer.removeEventListener('abort', stop) } }
}
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))
const EMPTY: CastPlayback = { id: null, title: '', poster: null, playing: false, position_ms: 0, duration_ms: null, live: false }

function useVisible(): boolean {
  const [visible, setVisible] = useState(() => document.visibilityState !== 'hidden')
  useEffect(() => {
    const update = () => setVisible(document.visibilityState !== 'hidden')
    document.addEventListener('visibilitychange', update)
    window.addEventListener('pagehide', update)
    window.addEventListener('pageshow', update)
    return () => { document.removeEventListener('visibilitychange', update); window.removeEventListener('pagehide', update); window.removeEventListener('pageshow', update) }
  }, [])
  return visible
}

/** One tab of this browser advertises per profile: the others queue for the lock and take over when it goes. */
function useLead(wanted: boolean, profile: string | undefined): boolean {
  const [lead, setLead] = useState(false)
  useEffect(() => {
    if (!wanted || !profile) return
    const locks = (navigator as Navigator & { locks?: LockManager }).locks
    if (!locks?.request) { setLead(true); return () => setLead(false) }
    let release: (() => void) | null = null
    const abort = new AbortController()
    locks.request('sh.cast.web-receiver:' + profile, { signal: abort.signal }, () => new Promise<void>((resolve) => { release = resolve; setLead(true) }))
      .catch(() => { /* aborted while waiting */ })
    return () => { abort.abort(); release?.(); setLead(false) }
  }, [wanted, profile])
  return lead
}

function playback(s: RemoteSnapshot | undefined): CastPlayback {
  if (!s?.id) return EMPTY
  // Only this server's own artwork is passed on; the hub drops anything else.
  const poster = s.poster && /^\/(api\/v1\/)?images\//.test(s.poster) && !s.poster.includes('?') ? s.poster : null
  return { id: s.id, title: s.title, poster, playing: s.playing, position_ms: s.position_ms, duration_ms: s.duration_ms, live: s.live }
}

/** The /play address a load command asks for, as this device's own Play would build it. */
export function loadPath(c: Pick<CastCommand, 'id' | 'variant_id' | 'source_id' | 'audio_track' | 'catchup_programme_id' | 'rewind_at' | 'buffer_at' | 'position_ms'>): string {
  const id = c.id ?? ''
  const q = new URLSearchParams()
  if (c.variant_id) {
    q.set('variant', c.variant_id)
    // The choice of version was made on the controller, by the same person: it stands here too.
    q.set('audio_choice', grantAudioConsent(id, c.variant_id, { sourceId: c.source_id, catchupProgrammeId: c.catchup_programme_id, rewindAt: c.rewind_at }))
    if (c.audio_track != null) q.set('audio', String(c.audio_track))
  }
  if (c.source_id) q.set('source', c.source_id)
  if (c.catchup_programme_id) q.set('catchup', c.catchup_programme_id)
  else if (c.rewind_at) q.set('rewind', c.rewind_at)
  if (c.buffer_at) q.set('buffer_at', c.buffer_at)
  if (c.position_ms != null) q.set('scene_ms', String(c.position_ms))
  const qs = q.toString()
  return `/play/${encodeURIComponent(id)}${qs ? `?${qs}` : ''}`
}

async function until(test: () => boolean | 'error', ms: number): Promise<void> {
  const end = Date.now() + ms
  while (Date.now() < end) {
    const r = test()
    if (r === 'error') throw new Error('Playback failed here.')
    if (r) return
    await sleep(200)
  }
  throw new Error('Playback did not start here in time.')
}

/** A browser that cannot start sound by itself starts muted, and says how to turn it on. */
function startMuted(): void {
  const video = document.querySelector<HTMLVideoElement>('[data-testid="player"] video[data-testid="video"]')
  if (!video || !video.paused) return
  video.muted = true
  void video.play().then(() => {
    useUi.getState().toast('Started muted: this browser needs a tap before it plays sound.', 'info', { label: 'Turn sound on', onSelect: () => { video.muted = false } })
  }).catch(() => { /* still blocked: the viewer presses Play */ })
}

/**
 * Any signed-in browser is a receiver while it is open: the account's other devices list it under
 * "Play on…" (with its name and kind) and, once one chooses it, this browser plays in its own web
 * player and reports back. It stops advertising when its tab is hidden, unless it is playing for one.
 * It resolves every title itself, so this device's own permissions, profile and stream limits apply.
 */
export function WebReceiver() {
  const profile = useSession((s) => s.profile?.id)
  const profileName = useSession((s) => s.profile?.name)
  const prefs = useReceiverPrefs((s) => s.prefs)
  const navigate = useNavigate()
  const visible = useVisible()
  const [busy, setBusy] = useState(false)
  const lead = useLead(!!profile && prefs.enabled && (visible || busy), profile)
  const [info, setInfo] = useState<ReceiverSync | null>(null)
  const [deciding, setDeciding] = useState(false)
  const [refresh, setRefresh] = useState(0)
  const active = useRef('')
  const running = useRef('')
  const ack = useRef<{ session: string; seq: number; error?: string } | null>(null)
  const nav = useRef(navigate)
  nav.current = navigate

  useEffect(() => {
    if (!lead || !profile) return
    let alive = true
    let timer = 0
    const abort = new AbortController()
    const guess = guessDevice(navigator.userAgent, profileName, navigator.maxTouchPoints)
    const apply = async (command: CastCommand) => {
      const player = remotePlayer()
      switch (command.action) {
        case 'load': {
          nav.current(loadPath(command))
          await until(() => {
            const s = remotePlayer()?.snapshot()
            if (!s || s.id !== command.id) return false
            if (s.state === 'error') return 'error'
            return s.state === 'playing' || s.state === 'paused'
          }, LOAD_MS)
          if (!remotePlayer()?.snapshot().playing) startMuted()
          return
        }
        case 'play': player?.play(); break
        case 'pause': player?.pause(); break
        case 'seek': if (command.position_ms != null) player?.seek(command.position_ms); break
        case 'stop': player?.stop(); break
      }
      await sleep(300)
    }
    async function sync() {
      let delay = active.current ? ACTIVE_MS : IDLE_MS
      try {
        const receipt = ack.current
        const limit = within(abort.signal, SYNC_TIMEOUT_MS)
        const next = await castRequest<ReceiverSync>('receiver/sync', 'POST', {
          enabled: true, name: receiverName(guess.name), kind: guess.kind, auto_accept: !prefs.ask,
          session_id: active.current || undefined, playback: playback(remotePlayer()?.snapshot()),
          ...(receipt && (!active.current || receipt.session === active.current) ? { session_id: receipt.session, ack: receipt.seq, error: receipt.error } : {}),
        }, limit.signal).finally(limit.done)
        if (!alive) return
        active.current = next.session?.id ?? ''
        setInfo(next)
        setBusy(next.session?.status === 'connected')
        if (receipt && receipt.session !== active.current) ack.current = null
        const command = next.command
        const sessionId = next.session?.id
        if (command && sessionId && next.session?.status === 'connected' && (!command.session_id || command.session_id === sessionId) &&
          !(ack.current?.session === sessionId && ack.current.seq >= command.seq) && !running.current) {
          const key = sessionId + ':' + command.seq
          running.current = key
          delay = 50
          void (async () => {
            let failure: string | undefined
            try { await apply(command) } catch (e) { failure = (e as Error).message || 'This device could not apply the command.' }
            if (active.current === sessionId && useSession.getState().profile?.id === profile) ack.current = { session: sessionId, seq: command.seq, error: failure }
            if (running.current === key) running.current = ''
          })()
        }
      } catch { delay = active.current ? 2000 : 5000 }
      finally { if (alive) timer = window.setTimeout(() => void sync(), delay) }
    }
    void sync()
    return () => {
      alive = false
      abort.abort()
      window.clearTimeout(timer)
      active.current = ''
      setInfo(null)
      setBusy(false)
      // Gone from the list at once rather than when the hub stops hearing from it.
      void castRequest('receiver/sync', 'POST', { enabled: false }, undefined, true).catch(() => { /* it expires by itself */ })
    }
  }, [lead, profile, profileName, prefs.ask, prefs.name, refresh])

  const decide = async (accept: boolean) => {
    if (!info?.session || deciding) return
    setDeciding(true)
    try {
      await castRequest('receiver/decision', 'POST', { session_id: info.session.id, accept })
      if (!accept) { active.current = ''; setInfo(null) }
      setRefresh((n) => n + 1)
    } catch (e) { useUi.getState().toast((e as Error).message, 'error') }
    finally { setDeciding(false) }
  }
  const pending = info?.session?.status === 'pending'
  return (
    <Modal open={!!pending} title="Play here?" onClose={() => void decide(false)} firstFocusKey="webrx:decline" testId="web-receiver-ask">
      <p className="acct-note">{info?.controller_name || 'Another of your devices'} wants to play on this device and control it.</p>
      {/* Focus opens on Decline: a stray press must not hand this screen over. */}
      <div className="acct-actions">
        <Button focusKey="webrx:accept" primary disabled={deciding} onEnter={() => void decide(true)} testId="web-receiver-allow">Allow</Button>
        <Button focusKey="webrx:decline" ghost disabled={deciding} onEnter={() => void decide(false)}>Decline</Button>
      </div>
    </Modal>
  )
}
