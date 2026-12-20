import { useEffect, useState } from 'react'
import { Icon } from '../components/Icon'
import { Button } from '../components/ui'
import { FocusGroup } from '../nav/Focusable'
import { useUi } from '../store/ui'
import { CAST_REQUEST_TIMEOUT_MS, castRequest, sendCastCommand, setCastSession, useCastController, within, type CastSession } from './controller'

const clock = (ms: number) => {
  const sec = Math.floor(Math.max(0, ms) / 1000)
  const mm = String(Math.floor(sec / 60) % 60).padStart(sec >= 3600 ? 2 : 1, '0')
  return (sec >= 3600 ? `${Math.floor(sec / 3600)}:` : '') + `${mm}:${String(sec % 60).padStart(2, '0')}`
}

/**
 * This device as the remote of the one it chose with "Play on…": what plays there and where it is,
 * play / pause, ten seconds back and forward, stop, and letting go. A small bar at the foot of the
 * screen, out of the way of browsing; the session's own poll keeps it current.
 */
export function RemoteControls() {
  const { session, playOn, outstanding, problem } = useCastController()
  const mine = !!session && playOn === session.id
  const [busy, setBusy] = useState(false)
  // Between two reports the position moves on by itself, so the clock does not tick in steps.
  const [now, setNow] = useState(() => Date.now())
  const [seen, setSeen] = useState(() => Date.now())
  useEffect(() => { setSeen(Date.now()) }, [session?.playback.position_ms, session?.playback.playing])
  useEffect(() => {
    if (!mine) return
    let alive = true
    let timer = 0
    const abort = new AbortController()
    const poll = async () => {
      try {
        // A poll that never answers would stop the remote hearing that its command was done: give it up and poll again.
        const limit = within(abort.signal, CAST_REQUEST_TIMEOUT_MS)
        const state = await castRequest<{ session: CastSession | null }>('session', 'GET', undefined, limit.signal).finally(limit.done)
        if (alive) setCastSession(state.session)
      } catch { /* the next poll tries again; a lasting failure ends the session at the hub */ }
      finally { if (alive) timer = window.setTimeout(() => void poll(), 1500) }
    }
    timer = window.setTimeout(() => void poll(), 1000)
    const tick = window.setInterval(() => setNow(Date.now()), 1000)
    return () => { alive = false; abort.abort(); window.clearTimeout(timer); window.clearInterval(tick) }
  }, [mine])
  if (!mine || !session) return null
  const pb = session.playback
  const waiting = !!outstanding && !problem
  const pending = session.status === 'pending'
  const position = pb.playing && !pb.live ? Math.min(pb.duration_ms ?? Infinity, pb.position_ms + Math.max(0, now - seen)) : pb.position_ms
  const seekable = !!pb.duration_ms && !pb.live && !!pb.id
  const seek = (delta: number) => { if (pb.duration_ms) void sendCastCommand({ action: 'seek', position_ms: Math.max(0, Math.min(pb.duration_ms, position + delta)) }) }
  const disconnect = async () => {
    if (busy) return
    setBusy(true)
    try {
      await castRequest('session/' + encodeURIComponent(session.id), 'DELETE')
      setCastSession(null)
      useCastController.setState({ problem: null })
    } catch (e) { useUi.getState().toast((e as Error).message, 'error') }
    finally { setBusy(false) }
  }
  const line = problem ?? (pending ? `Waiting for ${session.target_name} to allow it…`
    : outstanding?.payload.action === 'load' && waiting ? `Starting on ${session.target_name}…`
      : pb.id ? (pb.live ? 'Live' : `${clock(position)}${pb.duration_ms ? ' / ' + clock(pb.duration_ms) : ''}`) + (pb.playing ? '' : ' · Paused')
        : 'Nothing playing')
  return (
    <div className="remote-bar" role="region" aria-label={`Remote for ${session.target_name}`} data-testid="play-on-remote" data-state={pending ? 'pending' : pb.playing ? 'playing' : 'paused'}>
      <div className="remote-what">
        <span className="remote-target"><Icon name="tv" size={14} />{session.target_name}</span>
        <strong className="remote-title truncate" data-testid="play-on-remote-title">{pb.title || (pending ? 'Asking…' : 'Ready')}</strong>
        <span className={problem ? 'remote-line remote-problem' : 'remote-line'} role={problem ? 'alert' : 'status'} data-testid="play-on-remote-status">{line}</span>
      </div>
      <FocusGroup focusKey="remote:transport" className="remote-actions" label="Remote controls">
        {problem && outstanding && <Button focusKey="remote:retry" ghost onEnter={() => void sendCastCommand(outstanding.payload, true)}>Retry</Button>}
        {seekable && <Button focusKey="remote:back" ghost iconOnly icon="restart" label="Back 10 seconds" disabled={waiting} onEnter={() => seek(-10_000)} testId="play-on-remote-back" />}
        {pb.id && <Button focusKey="remote:play" primary iconOnly icon={pb.playing ? 'pause' : 'play'} label={pb.playing ? 'Pause' : 'Play'} disabled={waiting}
          onEnter={() => void sendCastCommand({ action: pb.playing ? 'pause' : 'play' })} testId="play-on-remote-toggle" />}
        {seekable && <Button focusKey="remote:forward" ghost iconOnly icon="next" label="Forward 10 seconds" disabled={waiting} onEnter={() => seek(10_000)} testId="play-on-remote-forward" />}
        {pb.id && <Button focusKey="remote:stop" ghost iconOnly icon="x" label={`Stop playback on ${session.target_name}`} disabled={waiting} onEnter={() => void sendCastCommand({ action: 'stop' })} testId="play-on-remote-stop" />}
        <Button focusKey="remote:done" ghost iconOnly icon="exit" label={`Stop controlling ${session.target_name}`} disabled={busy} onEnter={() => void disconnect()} testId="play-on-remote-disconnect" />
      </FocusGroup>
    </div>
  )
}
