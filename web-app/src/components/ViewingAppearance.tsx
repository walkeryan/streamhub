import { useEffect, useRef, useState } from 'react'
import { useHome } from '../api/hooks'
import { readingSizes, useReadingSize, artSizes, captionBackgrounds, captionColors, captionSizes, useArtSize, useCaptions } from '../api/viewingPreferences'
import { GlassPanel, SectionHeader } from '../ds'
import { Focusable, FocusGroup } from '../nav/Focusable'
import { Button } from './ui'
import { SafeImg } from './SafeImg'

/**
 * One choice among a few, as chips. Chip itself is a toggle button with no disabled state; these are radios
 * (exactly one is chosen) that stay locked until the saved value has loaded, so they are drawn on a Focusable.
 */
function Choices<T extends string>({ label, items, value, change, disabled }: {
  label: string; items: readonly T[]; value: T; change: (item: T) => void; disabled: boolean
}) {
  return <section className="acct-field">
    <h3 className="acct-kicker">{label}</h3>
    <FocusGroup focusKey={'appearance:' + label} className="acct-chips" role="radiogroup" label={label}>
      {items.map((item) => <Focusable key={item} focusKey={label + ':' + item} role="radio"
        aria={{ checked: item === value }} disabled={disabled} onEnter={() => change(item)}
        className="chip fx-flat">{item.charAt(0).toUpperCase() + item.slice(1)}</Focusable>)}
    </FocusGroup>
  </section>
}

/** A preference that did not load or save: what went wrong, then the way to try again. */
function PreferenceError({ scope, error, retry }: { scope: string; error: string; retry: () => unknown }) {
  return <div className="acct-actions">
    <p role="alert" className="acct-error">{error}</p>
    <Button focusKey={`appearance:${scope}:retry`} onEnter={() => void retry()}>Retry</Button>
  </div>
}

export function ViewingAppearance() {
  const reading = useReadingSize()
  const art = useArtSize()
  const captions = useCaptions()
  const [draft, setDraft] = useState<typeof captions.value | null>(null)
  const preview = draft ?? captions.value
  const saveCaptions = () => {
    if (!draft) return
    captions.update(draft)
    setDraft(null)
  }
  const home = useHome()
  const poster = home.data?.rows?.flatMap((row) => row.tiles).find((tile) => tile.poster)
  const video = useRef<HTMLVideoElement>(null)
  useEffect(() => {
    const track = video.current?.textTracks[0]
    if (track) track.mode = 'showing'
  }, [])
  return <>
    <GlassPanel as="section" className="acct-group">
      <SectionHeader title="Reading size" />
      <p className="acct-note">The size of text across StreamHub. It follows this profile to every device.</p>
      <Choices label="Text size" items={readingSizes} value={reading.value} disabled={!reading.ready} change={reading.update} />
      <p className="reading-sample">Preview programme descriptions, navigation labels and viewing details at this size.</p>
      {reading.error && <PreferenceError scope="reading" error={reading.error} retry={reading.retry} />}
    </GlassPanel>
    <GlassPanel as="section" className="acct-group">
      <SectionHeader title="Box art" />
      <p className="acct-note">How large posters are drawn on shelves and in grids. It follows this profile to every device.</p>
      <Choices label="Box art size" items={artSizes} value={art.value} disabled={!art.ready} change={art.update} />
      <div className="appearance-poster-preview" data-size={art.value} data-testid="poster-preview" aria-hidden="true">
        <SafeImg src={poster?.poster} art="poster" alt="" fallback={null} />
      </div>
      {art.error && <PreferenceError scope="art" error={art.error} retry={art.retry} />}
    </GlassPanel>
    <GlassPanel as="section" className="acct-group">
      <SectionHeader title="Captions" />
      <p className="acct-note">How captions look in the player. Try a look on the sample, then save it to this profile.</p>
      <div className="caption-preview" data-caption-size={preview.size} data-caption-color={preview.color}
        data-caption-background={preview.background}>
        <video ref={video} src="/appearance/sample.mp4" loop autoPlay muted playsInline controls aria-label="Caption preview">
          <track kind="captions" src="/appearance/sample.vtt" srcLang="en" label="Preview captions" default />
        </video>
      </div>
      <Choices label="Caption size" items={captionSizes} value={preview.size} disabled={!captions.ready}
        change={(size) => setDraft({ ...preview, size })} />
      <Choices label="Caption color" items={captionColors} value={preview.color} disabled={!captions.ready}
        change={(color) => setDraft({ ...preview, color })} />
      <Choices label="Caption background" items={captionBackgrounds} value={preview.background} disabled={!captions.ready}
        change={(background) => setDraft({ ...preview, background })} />
      <div className="acct-actions">
        <Button focusKey="captions:save" primary disabled={!draft || !captions.ready || captions.saving} onEnter={saveCaptions}>
          {captions.saving ? 'Saving…' : 'Save caption appearance'}
        </Button>
      </div>
      {captions.error && <PreferenceError scope="captions" error={captions.error} retry={captions.retry} />}
    </GlassPanel>
  </>
}
