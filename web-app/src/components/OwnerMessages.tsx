import { useEffect } from 'react'
import { useOwnerInbox } from '../store/ownerInbox'

/** How long one message stays on screen. */
export const OWNER_MESSAGE_MS = 12_000

/**
 * A message from the owner, at the top of the screen, also over the player. One at a time, in the order they
 * were sent. It never takes focus and never stops playback: it only shows, then goes.
 */
export function OwnerMessages() {
  const current = useOwnerInbox((s) => s.messages[0])
  const shown = useOwnerInbox((s) => s.shown)
  const id = current?.id
  useEffect(() => {
    if (!id) return
    const timer = window.setTimeout(() => shown(id), OWNER_MESSAGE_MS)
    return () => window.clearTimeout(timer)
  }, [id, shown])
  return (
    <div className="owner-messages" role="status" aria-live="polite">
      {current && (
        <div key={current.id} className="toast owner-message" data-testid="owner-message">
          <span className="owner-message-from">Message from {current.from_name?.trim() || 'the owner'}</span>
          <span className="owner-message-text">{current.text}</span>
        </div>
      )}
    </div>
  )
}
