import { useEffect, useMemo, useState } from 'react'
import { useChannels, type ChannelFilters } from '../api/hooks'
import type { Channel, ChannelGroup } from '../api/types'
import { Button, Empty, ErrorState } from '../ds'
import { AmbientBackdrop, CardRowsSkeleton, Hero, HeroSkeleton, LiveCard, leftOf, useSettled } from '../ds/Plex'
import { FocusGroup } from '../nav/Focusable'
import { setFocus } from '../nav/spatial'
import { useGo, useRestoreFocus } from '../nav/back'
import { useHistoryState } from '../nav/historyState'
import { useUi } from '../store/ui'
import { fmtTime, progressOf, useNow } from '../lib/util'

const ROW = 20
const cardKey = (row: string, channelId: string) => `whatson:${row}:${channelId}`

interface Focused { row: string; channel: Channel }

/**
 * Live TV's What's On: what is on right now, as rows of wide cards (LIVE, how far along, how long is left),
 * favourites first, then everything the filters match, then a row per channel group. The card in focus is
 * described in the hero above, and the page takes its colour. OK plays the channel.
 */
export function WhatsOn({ filters, groups, upKey, onTotal }: {
  filters: ChannelFilters; groups: ChannelGroup[]; upKey: string; onTotal: (total: number | null) => void
}) {
  const now = useNow(30_000)
  const [focused, setFocused] = useState<Focused | null>(null)
  const [restored, setRestored] = useHistoryState<string | null>('whatson:focus', null)
  const rows = useMemo(() => [
    { id: 'favorites', title: 'On now on your favorites', filters: { ...filters, favorites: true } },
    { id: 'all', title: "Today's live TV for you", filters: { ...filters, has_epg: true } },
    ...groups.map((g) => ({ id: `g-${g.id}`, title: `Tune in now: ${g.name}`, filters: { ...filters, group: g.id, has_epg: true } })),
  ], [filters, groups])
  const all = useChannels({ ...filters, has_epg: true, limit: ROW })
  useEffect(() => { onTotal(all.data ? all.data.total ?? all.data.channels?.length ?? 0 : null) }, [all.data, onTotal])
  const [first, setFirst] = useState<string | null>(null)
  useRestoreFocus(!!first, restored ?? first ?? upKey)

  // The hero follows focus once it rests (~120 ms), not on every card a held arrow passes.
  const shown = useSettled(focused)
  const c = shown?.channel
  const p = c?.now
  return <div className="whatson" data-testid="live-whatson">
    <AmbientBackdrop art={p?.icon} seed="Live TV what's on" steady />
    <div className="whatson-hero">
      {c ? <Hero title={p?.title ?? c.name} live={!!p}
        facts={[p && `${fmtTime(p.start)} to ${fmtTime(p.stop)}`, p?.category, p && leftOf(p.stop, now), `${c.number} ${c.name}`]}
        synopsis={p ? p.description || 'No description supplied for this programme.' : 'No programme data supplied for this channel.'} />
        : all.isPending ? <HeroSkeleton /> : null}
    </div>
    {all.error ? <ErrorState error={all.error} onRetry={() => void all.refetch()} />
      : all.isPending ? <CardRowsSkeleton rows={2} count={5} testId="whatson-loading" />
      : !(all.data?.channels ?? []).some((ch) => ch.now) ? <Empty icon="tv" title="Nothing on right now" hint="No channel that matches these filters has a schedule for now. Try All channels, or the Guide.">
        <Button focusKey="whatson:guide" onEnter={() => void setFocus(upKey)}>Back to the views</Button></Empty>
      : <FocusGroup focusKey="whatson:rows" className="whatson-rows" preferred={restored ?? first ?? undefined}>
        {rows.map((r) => <WhatsOnRow key={r.id} id={r.id} title={r.title} filters={r.filters} now={now}
          onFirst={(key) => { if (r.id === 'favorites' || r.id === 'all') setFirst((f) => f ?? key) }}
          onFocus={(channel, key) => { setFocused({ row: r.id, channel }); setRestored(key) }} />)}
      </FocusGroup>}
  </div>
}

function WhatsOnRow({ id, title, filters, now, onFirst, onFocus }: {
  id: string; title: string; filters: ChannelFilters; now: number
  onFirst: (key: string) => void; onFocus: (channel: Channel, key: string) => void
}) {
  const q = useChannels({ ...filters, limit: ROW })
  const go = useGo()
  const setChannelList = useUi((s) => s.setChannelList)
  const on = useMemo(() => (q.data?.channels ?? []).filter((c) => c.now && Date.parse(c.now.stop) > now), [q.data, now])
  useEffect(() => { if (on[0]) onFirst(cardKey(id, on[0].id)) }, [on, id, onFirst])
  if (q.isPending) return <CardRowsSkeleton rows={1} count={5} />
  if (!on.length) return null
  const play = (c: Channel) => { setChannelList(q.data?.list_id ?? null, on); go(`/play/${encodeURIComponent(c.id)}`) }
  return <section className="px-row whatson-row" aria-label={title} data-testid="whatson-row">
    <h3 className="px-row-title">{title}</h3>
    <FocusGroup focusKey={`whatson:row:${id}`} className="px-row-track" role="list" label={title}>
      {on.map((c, i) => {
        const p = c.now!
        const key = cardKey(id, c.id)
        return <LiveCard key={c.id} focusKey={key} art={p.icon} logo={c.logo} name={c.name} title={p.title} testId="whatson-card"
          label={`${c.number} ${c.name}: ${p.title}, on now, ${leftOf(p.stop, now)}`}
          caption={<>On Now · {leftOf(p.stop, now)}</>} progressPct={progressOf(p.start, p.stop, now)}
          badge={c.is_favorite ? <span className="whatson-fav" aria-label="Favorite">♥</span> : undefined}
          data={{ row: id, first: i === 0 }}
          onFocus={() => onFocus(c, key)} onEnter={() => play(c)} />
      })}
    </FocusGroup>
  </section>
}
