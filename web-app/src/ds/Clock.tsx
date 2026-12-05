import '../styles/navrail.css'
import { useNow } from '../lib/util'

/** The time, top right of a TV screen (Home, the menu, Who's watching?), in the viewer's own 12/24-hour style. */
export function Clock() {
  const now = useNow(15_000)
  return <time className="sh-clock" data-testid="clock" dateTime={new Date(now).toISOString()}>
    {new Date(now).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}
  </time>
}
