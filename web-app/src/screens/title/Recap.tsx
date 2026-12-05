import { useState } from 'react'
import { useTitleRecap, type TitleRecap } from '../../api/titleExtras'
import { Icon, Section } from '../../ds'
import { FocusGroup, Focusable } from '../../nav/Focusable'
import { inTvShell } from '../../shell'

/** Whether a recap adds anything over the overview the page already shows. */
export function recapWorthShowing(recap: TitleRecap | undefined, overview: string | null | undefined): recap is TitleRecap {
  if (!recap?.available || !recap.paragraphs.length) return false
  const flat = (s: string) => s.replace(/\s+/g, ' ').trim()
  return flat(recap.paragraphs.join(' ')) !== flat(overview ?? '')
}

/**
 * "Full plot": the film's or episode's whole story, spoilers included, behind a button so nobody reads it by
 * accident. Nothing of it is in the page (not even for a screen reader) until the button is pressed. Each
 * paragraph is a stop for the remote, so Down reads on through a long plot and the page follows; touch and
 * a mouse simply scroll. Wikipedia text carries its credit and link (CC BY-SA).
 */
export function RecapSection({ id, overview, ready }: { id: string; overview?: string | null; ready: boolean }) {
  const recap = useTitleRecap(id, ready)
  const [open, setOpen] = useState(false)
  const data = recap.data
  if (!recapWorthShowing(data, overview)) return null
  const bodyId = `recap-${id.replace(/[^a-zA-Z0-9_-]/g, '-')}`
  const wiki = data.source === 'wikipedia'
  // The TV app opens nothing outside the hub: the credit is text there, a link elsewhere.
  const linked = !!data.source_url && !inTvShell()
  return (
    <Section className="tp-section tp-recap" title="Full plot" meta={open ? undefined : 'Contains spoilers'} testId="title-recap">
      <FocusGroup focusKey="title:recap" className="tp-recap-group" label="Full plot">
        <Focusable focusKey="title:recap:toggle" className="tp-recap-toggle" onEnter={() => setOpen((o) => !o)}
          label={open ? 'Hide the full plot' : 'Show the full plot, contains spoilers'} aria={{ expanded: open, controls: bodyId }} data-testid="title-recap-toggle">
          <Icon name={open ? 'up' : 'eye'} />
          <span>{open ? 'Hide full plot' : 'Show full plot (spoilers)'}</span>
        </Focusable>
        {open && (
          <div className="tp-recap-body" id={bodyId} data-testid="title-recap-body">
            {data.paragraphs.map((text, i) => (
              <Focusable key={i} focusKey={`title:recap:p${i}`} className="tp-recap-p" role="paragraph" scroll="center">{text}</Focusable>
            ))}
            {data.source_label && (
              <p className="tp-recap-credit" data-testid="title-recap-credit">
                {wiki ? 'From Wikipedia' : `From ${data.source_label}`}
                {data.source_title && <>{' · '}{linked ? <a href={data.source_url!} target="_blank" rel="noopener noreferrer">{data.source_title}</a> : data.source_title}</>}
                {data.license && <>{' · '}{data.license_url && !inTvShell() ? <a href={data.license_url} target="_blank" rel="noopener noreferrer license">{data.license}</a> : data.license}</>}
              </p>
            )}
          </div>
        )}
      </FocusGroup>
    </Section>
  )
}
