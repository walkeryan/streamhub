import { useEffect, useState } from 'react'
import { Icon } from '../components/Icon'
import { Button } from '../components/ui'
import { FocusGroup } from '../nav/Focusable'
import { chromecastDisconnect, chromecastSeek, chromecastStop, chromecastToggle, useChromecast } from './chromecast'

const clock = (ms: number) => {
  const sec = Math.floor(Math.max(0, ms) / 1000)
  const mm = String(Math.floor(sec / 60) % 60).padStart(sec >= 3600 ? 2 : 1, '0')
  return (sec >= 3600 ? `${Math.floor(sec / 3600)}:` : '') + `${mm}:${String(sec % 60).padStart(2, '0')}`
}

/**
 * This browser as the remote of the Chromecast it is casting to: what plays there and where it is, play
 * and pause, ten seconds back and forward, stop, and letting the device go. The same bar as the remote
 * for one of the account's own devices (RemoteControls).
 */
export function ChromecastBar() {
  const { connected, device, item, positionMs, playing, loading, problem } = useChromecast()
  // Between two reports from the device the position moves on by itself.
  const [now, setNow] = useState(() => Date.now())
  const [seen, setSeen] = useState(() => Date.now())
  useEffect(() => { setSeen(Date.now()) }, [positionMs, playing])
  useEffect(() => {
    if (!connected) return
    const tick = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(tick)
  }, [connected])
  if (!connected) return null
  const name = device ?? 'Chromecast'
  const position = item && playing && !item.live ? Math.min(item.durationMs ?? Infinity, positionMs + Math.max(0, now - seen)) : positionMs
  const seekable = !!item && !item.live
  const line = problem ?? (loading ? `Starting on ${name}…`
    : item ? (item.live ? 'Live' : `${clock(position)}${item.durationMs ? ' / ' + clock(item.durationMs) : ''}`) + (playing ? '' : ' · Paused')
      : 'Nothing playing')
  return (
    <div className="remote-bar" role="region" aria-label={`Remote for ${name}`} data-testid="chromecast-bar" data-state={loading ? 'loading' : playing ? 'playing' : 'paused'}>
      <div className="remote-what">
        <span className="remote-target"><Icon name="cast" size={14} />{name}</span>
        <strong className="remote-title truncate" data-testid="chromecast-title">{item?.title || 'Ready'}</strong>
        <span className={problem ? 'remote-line remote-problem' : 'remote-line'} role={problem ? 'alert' : 'status'} data-testid="chromecast-status">{line}</span>
      </div>
      <FocusGroup focusKey="chromecast:transport" className="remote-actions" label="Chromecast controls">
        {seekable && <Button focusKey="chromecast:back" ghost iconOnly icon="restart" label="Back 10 seconds" disabled={loading} onEnter={() => chromecastSeek(position - 10_000)} testId="chromecast-back" />}
        {item && <Button focusKey="chromecast:play" primary iconOnly icon={playing ? 'pause' : 'play'} label={playing ? 'Pause' : 'Play'} disabled={loading} onEnter={chromecastToggle} testId="chromecast-toggle" />}
        {seekable && <Button focusKey="chromecast:forward" ghost iconOnly icon="next" label="Forward 10 seconds" disabled={loading} onEnter={() => chromecastSeek(position + 10_000)} testId="chromecast-forward" />}
        {item && <Button focusKey="chromecast:stop" ghost iconOnly icon="x" label={`Stop playback on ${name}`} disabled={loading} onEnter={chromecastStop} testId="chromecast-stop" />}
        <Button focusKey="chromecast:done" ghost iconOnly icon="exit" label={`Stop casting to ${name}`} onEnter={chromecastDisconnect} testId="chromecast-disconnect" />
      </FocusGroup>
    </div>
  )
}
