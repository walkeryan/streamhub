import { useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { api, unwrap } from '../api/client'
import type { components } from '../api/schema'
import { useCan } from '../api/me'
import { useSession } from '../store/session'
import { Button, Modal } from './ui'

type Status = components['schemas']['PlaybackRecoveryStatus']
type Result = components['schemas']['PlaybackRecoveryResult']

/** Bound the UI wait even if an adapter ignores abort; outcome may be uncertain. */
function bounded<T>(run: (signal: AbortSignal) => Promise<T>, ms: number, outer?: AbortSignal): Promise<T> {
  const controller = new AbortController()
  const abort = () => controller.abort()
  if (outer?.aborted) abort()
  outer?.addEventListener('abort', abort, { once: true })
  let timer: ReturnType<typeof setTimeout>
  const timeout = new Promise<never>((_resolve, reject) => {
    timer = setTimeout(() => { controller.abort(); reject(new Error('Operation timed out')) }, ms)
  })
  return Promise.race([run(controller.signal), timeout]).finally(() => {
    clearTimeout(timer)
    outer?.removeEventListener('abort', abort)
  })
}

export function StreamRecovery() {
  const profile = useSession((s) => s.profile)
  return useCan('system.manage') && profile ? <AdminStreamRecovery key={profile.id} profileId={profile.id} /> : null
}

function AdminStreamRecovery({ profileId }: { profileId: string }) {
  const qc = useQueryClient()
  const queryKey = ['playback-recovery', profileId] as const
  const status = useQuery({
    queryKey,
    queryFn: ({ signal }) => bounded((requestSignal) => unwrap<Status>(api.GET('/playback/recovery', { signal: requestSignal })), 10_000, signal),
    staleTime: 0,
    retry: false,
    refetchInterval: 10_000,
  })
  const [asking, setAsking] = useState(false)
  const [checking, setChecking] = useState(false)
  const [snapshot, setSnapshot] = useState<Status | null>(null)
  const [busy, setBusy] = useState(false)
  const [feedback, setFeedback] = useState<{ text: string; error: boolean } | null>(null)
  const serial = useRef(0)
  const mutation = useRef(false)
  // Unmounts as soon as the permission goes; a profile change is what a late answer must still check.
  const stillAdmin = () => useSession.getState().profile?.id === profileId

  const close = () => {
    if (mutation.current) return
    serial.current++
    setAsking(false)
    setSnapshot(null)
  }
  const open = async () => {
    if (mutation.current || !stillAdmin()) return
    const request = ++serial.current
    setAsking(true)
    setSnapshot(null)
    setChecking(true)
    setFeedback(null)
    const fresh = await status.refetch()
    if (request !== serial.current || !stillAdmin()) return
    setChecking(false)
    if (fresh.isError || !fresh.data) {
      setFeedback({ text: 'Could not verify current sessions. Close this dialog and refresh status before trying again.', error: true })
    } else setSnapshot(fresh.data)
  }
  const confirm = async () => {
    if (!asking || !snapshot || checking || mutation.current || !stillAdmin()) return
    mutation.current = true
    setBusy(true)
    setFeedback(null)
    try {
      // Prevent an earlier status response from replacing the mutation result.
      await qc.cancelQueries({ queryKey, exact: true })
      if (!stillAdmin()) return
      const stopped = await bounded((signal) => unwrap<Result>(api.POST('/playback/recovery/stop', { body: { confirm: true }, signal })), 15_000)
      if (!stillAdmin()) return
      qc.setQueryData(queryKey, stopped)
      const partial = stopped.failed > 0 || stopped.cleanup_failed > 0
      // Nothing stays paused after a stop: viewers can start again at once, whatever could not be stopped.
      setFeedback({
        text: partial
          ? `${stopped.stopped} sessions stopped; ${stopped.failed} stop failures and ${stopped.cleanup_failed} cleanup failures remain. Review status and retry Stop all streams.`
          : `Stopped ${stopped.stopped} Streamhub-owned media sessions/connections. Viewers can start playback again right away.`,
        error: partial,
      })
      setAsking(false)
      setSnapshot(null)
    } catch {
      if (stillAdmin()) {
        setFeedback({ text: 'Could not confirm the operation completed. Refresh status before retrying; do not assume streams stopped.', error: true })
        setAsking(false)
        setSnapshot(null)
        void status.refetch()
      }
    } finally {
      mutation.current = false
      setBusy(false)
    }
  }

  return <section className="acct-field" data-testid="stream-recovery">
    <h3 className="acct-kicker">Stream recovery</h3>
    <p className="acct-note">Stop Streamhub-owned media sessions/connections if playback gets stuck or a stream keeps a source connection it no longer needs. This interrupts everyone who is watching; they can start playback again right away.</p>
    <p className="acct-small">This cannot stop direct streams or sessions in external IPTV apps. One shared connection can serve several viewers.</p>
    <p className="acct-small" role="status" aria-live="polite">
      {status.isError ? 'Session status unavailable.' : status.data ? `${status.data.active_sessions} Streamhub-owned media sessions/connections` : 'Checking sessions…'}
    </p>
    {feedback && <p role={feedback.error ? 'alert' : 'status'} className={feedback.error ? 'acct-error' : 'acct-note'}>{feedback.text}</p>}
    <div className="acct-actions">
      <Button focusKey="recovery:refresh" disabled={busy} onEnter={() => void status.refetch()}>Refresh status</Button>
      <Button focusKey="recovery:stop" danger disabled={busy} onEnter={() => void open()}>Stop all streams</Button>
    </div>
    <Modal open={asking} onClose={close} title="Stop all streams?" firstFocusKey="recovery:cancel">
      <p className="acct-note">This interrupts other Streamhub viewers and frees every source connection. A TV that is still watching starts again by itself and takes its connection again; a stream nobody is watching stays stopped. Web players show Try again.</p>
      <p className="acct-note">Direct streams and external IPTV apps are not controlled by Streamhub.</p>
      <p className="acct-small" role="status" aria-live="polite">{checking ? 'Refreshing the affected session count…' : snapshot ? `${snapshot.active_sessions} Streamhub-owned media sessions/connections at the latest check. This count can change before confirmation.` : 'Current session count could not be verified.'}</p>
      {feedback?.error && <p role="alert" className="acct-error">{feedback.text}</p>}
      <div className="acct-actions">
        <Button focusKey="recovery:cancel" disabled={busy} onEnter={close}>Cancel</Button>
        <Button focusKey="recovery:confirm" danger disabled={busy || checking || !snapshot} onEnter={() => void confirm()}>{busy ? 'Working…' : 'Confirm stop all streams'}</Button>
      </div>
    </Modal>
  </section>
}
