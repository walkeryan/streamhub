import { useEffect, useState } from 'react'
import { cn } from '../lib/util'

const fmt = (d: Date) => d.toLocaleTimeString(undefined, { hour: 'numeric', minute: '2-digit' })

/** The time of day in a small dark pill ("5:36 PM"), as a TV screen shows it top right. Ticks on the minute. */
export function Clock({ className }: { className?: string }) {
  const [now, setNow] = useState(() => new Date())
  useEffect(() => {
    let timer = 0
    const tick = () => {
      const d = new Date()
      setNow(d)
      timer = window.setTimeout(tick, 60_000 - (d.getSeconds() * 1000 + d.getMilliseconds()) + 50)
    }
    timer = window.setTimeout(tick, 60_000 - (now.getSeconds() * 1000 + now.getMilliseconds()) + 50)
    return () => window.clearTimeout(timer)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  return <time className={cn('ds-clock', className)} dateTime={now.toISOString()} aria-label={`The time is ${fmt(now)}`}>{fmt(now)}</time>
}
