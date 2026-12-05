import { memo } from 'react'
import { useNow } from '../../lib/util'

/** One formatter for the page's life: building one per render cost more than the render itself on a TV. */
const timeOf = new Intl.DateTimeFormat(undefined, { hour: 'numeric', minute: '2-digit' })

/**
 * The time, top right ("5:36 PM"), in the same pill and place as the shell's clock on Home (class sh-clock,
 * ds/Clock.tsx on the shell branch): once both are merged this can give way to that one. Memoised: the page
 * around it re-renders often, the time once a quarter minute.
 */
export const TitleClock = memo(function TitleClock() {
  const now = useNow(15_000)
  return <time className="sh-clock tp-clock" data-testid="clock" dateTime={new Date(now).toISOString()}>{timeOf.format(now)}</time>
})
