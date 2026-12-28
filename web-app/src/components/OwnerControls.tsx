import { useState } from 'react'
import { api, ApiError, unwrap } from '../api/client'
import type { components } from '../api/schema'
import type { DashboardSession } from '../api/types'
import { FocusableInput } from '../nav/Focusable'
import { useUi } from '../store/ui'
import { Button, Modal } from './ui'

type S = components['schemas']
/** Who a message goes to: everyone, every screen of one person, or the one screen that plays a stream. */
export type MessageTarget = { everyone: true } | { user_id: string; name: string } | { stream_id: string; name: string }
/** What to stop: one stream, or every stream of one person. */
export type StopTarget = { stream: DashboardSession; who: string } | { user_id: string; name: string }

export const MESSAGE_MAX = 200
const ENDED = 'That stream has already ended.'
/** What went wrong, in words. A stream that ended in the meantime is not an error worth a code. */
const problem = (e: unknown): string =>
  e instanceof ApiError && e.code === 'stream_not_found' ? ENDED : e instanceof Error && e.message ? e.message : 'That did not work. Try again.'

/** Write a short message for a person, a screen or everyone. It shows on their screen once; nobody can reply. */
export function MessageDialog({ target, onClose, onDone }: { target: MessageTarget | null; onClose: () => void; onDone: () => void }) {
  return target ? <MessageForm key={'stream_id' in target ? target.stream_id : 'user_id' in target ? target.user_id : 'all'} target={target} onClose={onClose} onDone={onDone} /> : null
}
function MessageForm({ target, onClose, onDone }: { target: MessageTarget; onClose: () => void; onDone: () => void }) {
  const toast = useUi((s) => s.toast)
  const [text, setText] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const clean = text.trim()
  const title = 'everyone' in target ? 'Message everyone' : `Message to ${target.name}`
  const send = async () => {
    if (!clean || busy) return
    setBusy(true); setError(null)
    const body: S['OwnerMessageRequest'] = 'everyone' in target ? { text: clean }
      : 'stream_id' in target ? { text: clean, stream_id: target.stream_id } : { text: clean, user_id: target.user_id }
    try {
      const sent = await unwrap<S['OwnerMessageResult']>(api.POST('/system/messages', { body }))
      toast(sent.screens > 0 ? `Sent to ${sent.screens} screen${sent.screens === 1 ? '' : 's'}.` : 'No screen is open right now. The message waits for 2 minutes.', sent.screens > 0 ? 'success' : 'info')
      onClose(); onDone()
    } catch (e) {
      // The stream is gone: there is no screen left to write to. Close and show the page as it is now.
      if (e instanceof ApiError && e.code === 'stream_not_found') { toast(ENDED, 'error'); onClose(); onDone(); return }
      setBusy(false); setError(problem(e))
    }
  }
  return (
    <Modal open onClose={onClose} title={title} firstFocusKey="owner-msg:input" variant="sheet" testId="owner-message-dialog">
      <p className="acct-note">{'everyone' in target ? 'It shows once on every screen that has StreamHub open, for a few seconds.' : 'stream_id' in target ? 'It shows once on that screen, for a few seconds, over the picture.' : 'It shows once on each of their screens that has StreamHub open, for a few seconds.'} Nobody can reply.</p>
      <FocusableInput focusKey="owner-msg:input" label="Message" placeholder="Dinner in 5 minutes" maxLength={MESSAGE_MAX} value={text} onChange={(v) => setText(v.slice(0, MESSAGE_MAX))} onSubmit={() => void send()} />
      <p className="acct-small" data-testid="owner-message-count">{text.length} / {MESSAGE_MAX}</p>
      {error && <p role="alert" className="acct-error">{error}</p>}
      <div className="acct-actions">
        <Button focusKey="owner-msg:send" primary disabled={!clean || busy} onEnter={() => void send()} testId="owner-message-send">{busy ? 'Sending…' : 'Send'}</Button>
        <Button focusKey="owner-msg:cancel" disabled={busy} onEnter={onClose}>Cancel</Button>
      </div>
    </Modal>
  )
}

/** Ask before a stream is stopped. Cancel is the first choice. */
export function ConfirmStop({ target, onClose, onDone }: { target: StopTarget | null; onClose: () => void; onDone: () => void }) {
  const toast = useUi((s) => s.toast)
  const [busy, setBusy] = useState(false)
  if (!target) return null
  const one = 'stream' in target ? target.stream : null
  const heading = 'stream' in target ? 'Stop this stream?' : `Stop all of ${target.name}'s streams?`
  const userId = 'stream' in target ? '' : target.user_id
  const stop = async () => {
    if (busy) return
    setBusy(true)
    try {
      const { stopped } = await unwrap<S['StreamStopResult']>(one
        ? api.POST('/system/streams/{stream_id}/stop', { params: { path: { stream_id: one.id } } })
        : api.POST('/system/users/{user_id}/streams/stop', { params: { path: { user_id: userId } } }))
      toast(stopped > 0 ? `Stopped ${stopped} stream${stopped === 1 ? '' : 's'}.` : 'They are not playing anything now.', stopped > 0 ? 'success' : 'info')
    } catch (e) {
      toast(problem(e), 'error')
    }
    setBusy(false); onClose(); onDone()
  }
  return (
    <Modal open onClose={onClose} title={heading} firstFocusKey="owner-stop:cancel" testId="owner-stop-dialog">
      {'stream' in target && <p className="acct-note">{target.stream.title ?? 'A private title'} · {target.who}</p>}
      <p className="acct-note">They can start it again. This is not a ban.</p>
      {one ? one.mode === 'direct' && <p className="acct-note">This one plays straight from its source. The server asks the player to stop. If it keeps playing, it shows here again after a short time.</p>
        : <p className="acct-note">A stream that plays straight from its source stops when its player hears of it. Titles opened in another app are not stopped.</p>}
      <div className="acct-actions">
        <Button focusKey="owner-stop:cancel" disabled={busy} onEnter={onClose}>Cancel</Button>
        <Button focusKey="owner-stop:confirm" danger disabled={busy} onEnter={() => void stop()} testId="owner-stop-confirm">{busy ? 'Stopping…' : one ? 'Stop stream' : 'Stop all of their streams'}</Button>
      </div>
    </Modal>
  )
}
