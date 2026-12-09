import { usePublicRooms } from '../api/hooks'
import { useAccess } from '../api/me'
import type { Room } from '../api/types'
import { can } from '../lib/can'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useGo } from '../nav/back'
import { Icon } from './Icon'
import { Button } from './ui'

/** What a banner calls the room's title: an episode by its show and number, anything else by its name. */
export const roomTitle = (room: Room) => room.title.kind === 'episode' && room.title.subtitle ? room.title.subtitle : room.title.title

const SHOWN = 3
/** A room this profile started or sits in (here or on another device). */
const mine = (room: Room) => room.is_host || room.is_member

/**
 * Watch Together, the first section of Home's rows: the public watch rooms that are open now. One press joins
 * (the owner's decision: someone invited to the server should not need a code). The server lists only rooms
 * whose title this profile may watch.
 *
 * A room this profile hosts or already sits in comes first, as theirs, with a way back in: the host who
 * stepped out to Home, or who is watching on the TV, sees that their room is open. Someone else's room that
 * is full is not offered.
 */
export function WatchingNow() {
  const access = useAccess()
  const allowed = access.permissions === undefined || can(access, 'rooms.join')
  const { data } = usePublicRooms(allowed)
  const go = useGo()
  const open = (data ?? []).filter((r) => mine(r) || r.members.length < r.max_members)
  const rooms = [...open.filter(mine), ...open.filter((r) => !mine(r))].slice(0, SHOWN)
  if (!allowed || !rooms.length) return null
  return (
    <FocusGroup focusKey="home:rooms" as="section" className="home-notices home-together" label="Watch Together" data-testid="watching-now">
      <h2 className="home-together-title">Watch Together</h2>
      <div className="home-together-list">
        {rooms.map((room) => {
          const own = mine(room)
          const join = () => go(`/room/${room.code}?start=1`)
          const what = roomTitle(room)
          const said = room.is_host ? `You are hosting ${what}` : own ? `You are watching ${what} with ${room.host_name}` : `${room.host_name} is watching ${what}`
          // Whoever reads this is counted apart from the rest when the room is theirs.
          const others = room.members.length - (room.is_member ? 1 : 0)
          const count = own ? (others > 0 ? `${others} other${others === 1 ? '' : 's'} in the room` : room.is_member ? 'Nobody else yet' : 'Nobody in the room') : `${room.members.length} in the room`
          const action = own ? 'Rejoin' : 'Join'
          return (
            <div key={room.code} className="panel notice watching-now" data-testid="public-room" data-mine={own || undefined}>
              <Focusable focusKey={`rooms:${room.code}`} className="notice-open fx-flat" role="link" label={`${said}. ${count}. ${action}`} onEnter={join}>
                <Icon name="people" />
                <strong>{said}</strong>
                {(own || room.members.length > 0) && <span className="muted"> · {count}</span>}
              </Focusable>
              <Button focusKey={`rooms:${room.code}:join`} primary icon="play" testId="public-room-join" onEnter={join}>{action}</Button>
            </div>
          )
        })}
      </div>
    </FocusGroup>
  )
}
