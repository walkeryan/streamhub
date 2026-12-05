import { useEffect, useRef } from 'react'

/** What the web player is playing, in the shape a cast controller is shown (CastPlayback) plus its state. */
export interface RemoteSnapshot {
  id: string
  title: string
  poster: string | null
  playing: boolean
  position_ms: number
  duration_ms: number | null
  live: boolean
  /** usePlayback's state: resolving | loading | playing | error … */
  state: string
}
export interface RemoteHandle {
  snapshot(): RemoteSnapshot
  play(): void
  pause(): void
  /** A title position, as the scrubber takes it. */
  seek(ms: number): void
  stop(): void
}

let current: RemoteHandle | null = null

/** The browser's player while one is mounted (full screen or minimised), for a receiver to report and drive. */
export const remotePlayer = (): RemoteHandle | null => current

/**
 * Called by the web player: makes it reachable by cast/WebReceiver, which plays what another of this
 * account's devices chose here. The handle reads the latest render through a ref, so it is registered once.
 */
export function useRemotePlayerHandle(handle: RemoteHandle): void {
  const ref = useRef(handle)
  ref.current = handle
  useEffect(() => {
    const h: RemoteHandle = {
      snapshot: () => ref.current.snapshot(),
      play: () => ref.current.play(),
      pause: () => ref.current.pause(),
      seek: (ms) => ref.current.seek(ms),
      stop: () => ref.current.stop(),
    }
    current = h
    return () => { if (current === h) current = null }
  }, [])
}
