import { create } from 'zustand'
import type { Inbox, InboxMessage, InboxStop } from '../api/types'

/**
 * What the owner sent to this device (GET /inbox): messages wait here until the banner has shown them, and each
 * stream the owner stopped gets a number, so a player can tell the stops that came after it started.
 */
interface OwnerInboxState {
  messages: InboxMessage[]
  stops: Array<{ seq: number; stop: InboxStop }>
  seq: number
  /** One answer from the server. The server gives each item once, so nothing here is seen twice. */
  take: (inbox: Pick<Inbox, 'messages' | 'stopped'>) => void
  /** The banner has shown this message. */
  shown: (id: string) => void
  clear: () => void
}
const KEEP_STOPS = 20
export const useOwnerInbox = create<OwnerInboxState>((set, get) => ({
  messages: [],
  stops: [],
  seq: 0,
  take: (inbox) => {
    const messages = inbox.messages ?? [], stopped = inbox.stopped ?? []
    if (!messages.length && !stopped.length) return
    let seq = get().seq
    const stops = [...get().stops, ...stopped.map((stop) => ({ seq: ++seq, stop }))].slice(-KEEP_STOPS)
    set({ messages: [...get().messages, ...messages], stops, seq })
  },
  shown: (id) => set({ messages: get().messages.filter((m) => m.id !== id) }),
  clear: () => set({ messages: [], stops: [] }),
}))
