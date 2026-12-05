import './clock.css'
import { memo } from 'react'
import { cn, fmtTime, useNow } from '../lib/util'

/**
 * The time, top right of a TV screen ("5:36 PM", in the viewer's own 12/24-hour style): the one clock of the
 * app, on Home, the menu, Who's watching?, the title and person pages and every screen-kit screen (ds/Plex.tsx
 * re-exports it). Fixed in the same place on all of them (./clock.css); hidden on a phone. Memoised: the
 * pages around it re-render often, the time once a quarter minute.
 */
export const Clock = memo(function Clock({ className }: { className?: string }) {
  const now = useNow(15_000)
  return <time className={cn('sh-clock', className)} data-testid="clock" dateTime={new Date(now).toISOString()} aria-label={`The time is ${fmtTime(now)}`}>{fmtTime(now)}</time>
})
