import { useRef, useState } from 'react'
import type { Channel, Programme } from '../api/types'
import { Button, GlassIconButton, Icon, Modal } from '../ds'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { doesFocusableExist, setFocus } from '../nav/spatial'
import { LiveAlternatives } from '../player/LiveAlternatives'
import { fmtTime } from '../lib/util'
import { AmbientBackdrop, Hero, leftOf, useSettled } from '../ds/Plex'
import { LogoBlock } from '../components/ui'
import { SafeImg } from '../components/SafeImg'

export interface GuideDetailsProps {
  /** The focused channel, and the programme focused on it (or what it has on now). Null: nothing to describe yet. */
  channel: Channel | null
  programme: Programme | null
  now: number
  recordable: boolean
  /** The programme's recording in words: "Will record", or why it failed. */
  recording: string | null
  hint: string
  onWatch: (channel: Channel) => void
  onRecord: (channel: Channel, programme: Programme) => void
  onCatchup: (channel: Channel, programme: Programme) => void
}

const metaOf = (c: Channel, p: Programme | null) =>
  [p && `${fmtTime(p.start)} to ${fmtTime(p.stop)}`, p?.category, `${c.number} ${c.name}`].filter(Boolean).join(' · ')
/** The same words as a meta line: time, category, channel, spaced like the title page's. */
const Meta = ({ c, p, className }: { c: Channel; p: Programme | null; className?: string }) =>
  <p className={className ? `ds-meta ${className}` : 'ds-meta'}>{metaOf(c, p)}</p>

/** What can be done with the programme: the same three things OK on its cell leads to. Watch is the one
 * primary, with words; Record and Catch-up are glass icons named by their labels (a tooltip on focus). */
function Actions({ p, scope, after, tipAt }: { p: GuideDetailsProps; scope: string; after?: () => void; tipAt?: 'above' | 'below' }) {
  const { channel: c, programme } = p
  if (!c) return null
  const over = !!programme && Date.parse(programme.stop) <= p.now
  const act = (run: () => void) => () => { after?.(); run() }
  return <>
    <Button focusKey={`${scope}:watch`} className="epg-watch" primary icon="play" onEnter={act(() => p.onWatch(c))} testId="guide-watch">{programme && !over && Date.parse(programme.start) <= p.now ? 'Join live' : 'Watch'}</Button>
    {programme && !over && Date.parse(programme.start) <= p.now && <LiveAlternatives channel={c.id} start={programme.start} scope={scope} onClose={after} />}
    {programme && !over && p.recordable && <GlassIconButton focusKey={`${scope}:record`} size="sm" icon="record" label="Record" tipAt={tipAt} onEnter={act(() => p.onRecord(c, programme))} testId="guide-record" />}
    {programme && over && programme.catchup_available && <GlassIconButton focusKey={`${scope}:catchup`} size="sm" icon="restart" label="Catch-up" tipAt={tipAt} onEnter={act(() => p.onCatchup(c, programme))} testId="guide-catchup" />}
  </>
}

/**
 * Wide screens: the focused programme as the screen's hero, over the guide: its title, the time and what is
 * left, the channel, two lines of synopsis, its art (or the channel's logo) at the right, and the actions OK on
 * its cell leads to. The hero has a fixed height, so moving over programmes never moves the grid; the page
 * behind takes the art's colour.
 */
export function GuideDetailsPanel(p: GuideDetailsProps) {
  // While focus races across the grid the words wait until it rests (~120 ms); the actions always act on
  // what is in focus now.
  const key = `${p.channel?.id ?? ''}|${p.programme?.id ?? ''}|${p.recording ?? ''}`
  const snap = useRef(p)
  if (useSettled(key) === key) snap.current = p
  const { channel: c, programme, recording } = snap.current
  const live = !!programme && Date.parse(programme.start) <= p.now && Date.parse(programme.stop) > p.now
  return (
    // Down from the hero's actions is the cell they describe (the grid restores its last focused cell), not
    // whichever cell happens to sit under the button.
    <div className="px-guide-hero-wrap" onKeyDownCapture={(e) => { if (e.key === 'ArrowDown' && e.currentTarget.contains(e.target as Node) && !(e.target as HTMLElement).closest('[role="menu"], [role="dialog"]') && doesFocusableExist('guide:grid')) { e.preventDefault(); e.stopPropagation(); void setFocus('guide:grid') } }}>
    <FocusGroup focusKey="guide:details" className="epg-details px-guide-hero" role="region" label="Programme details" data-testid="guide-info">
      <AmbientBackdrop art={programme?.icon} seed="Live TV guide" steady />
      {c ? <Hero className="epg-hero" title={<span className="epg-details-title">{programme?.title ?? c.name}</span>}
        live={live}
        facts={[
          programme && `${fmtTime(programme.start)} to ${fmtTime(programme.stop)}`,
          programme?.category,
          live && programme && leftOf(programme.stop, p.now),
          !live && programme && Date.parse(programme.stop) <= p.now && 'Aired',
          `${c.number} ${c.name}`,
        ]}
        synopsis={<span className="epg-details-text">
          {recording && <><span data-testid="guide-recording" style={{ color: 'var(--t-text)' }}>{recording}</span>{programme?.description ? ' · ' : ''}</>}
          {programme ? programme.description || 'No description supplied for this programme.' : 'No programme data supplied for this channel.'}
        </span>}
        art={<span className="epg-hero-art">{programme?.icon
          ? <SafeImg src={programme.icon} alt="" decoding="async" fallback={<LogoBlock name={c.name} logo={c.logo} />} />
          : <LogoBlock name={c.name} logo={c.logo} />}</span>}>
        <div className="epg-details-actions"><Actions p={p} scope="guide:details" /></div>
      </Hero> : <p className="muted clamp2 epg-details-hint">{p.hint}</p>}
    </FocusGroup>
    </div>
  )
}

/** Narrower screens and phones: one line under the header; OK or a tap opens the rest in a sheet. */
export function GuideDetailsLine(p: GuideDetailsProps) {
  const [open, setOpen] = useState(false)
  const { channel: c, programme } = p
  // One line has no room for the panel's hint, and a finger does not "move over" anything.
  if (!c) return <p className="epg-details-line label" data-testid="guide-info"><span className="truncate">Select a programme for its details.</span></p>
  const title = programme?.title ?? c.name
  return <>
    <Focusable focusKey="guide:details" className="epg-details-line fx-flat" label={`Details: ${title}`} data-testid="guide-info" onEnter={() => setOpen(true)}>
      <span className="epg-details-line-title truncate">{title}</span>
      <span className="label truncate epg-details-line-meta">{p.recording ? `${p.recording} · ` : ''}{metaOf(c, programme)}</span>
      <Icon name="chevR" size={14} />
    </Focusable>
    <Modal open={open} onClose={() => setOpen(false)} title={title} firstFocusKey="guide:sheet:watch" variant="sheet" testId="guide-sheet">
      <Meta c={c} p={programme} />
      {p.recording && <p className="label" data-testid="guide-recording">{p.recording}</p>}
      <p className="epg-sheet-text">{programme ? programme.description : 'No programme data supplied for this channel.'}</p>
      <FocusGroup focusKey="guide:sheet" className="epg-sheet-actions">
        <Actions p={p} scope="guide:sheet" after={() => setOpen(false)} tipAt="above" />
        <Button focusKey="guide:sheet:close" className="epg-sheet-close" ghost onEnter={() => setOpen(false)}>Close</Button>
      </FocusGroup>
    </Modal>
  </>
}
