import '../styles/artbackdrop.css'
import { useEffect, useState } from 'react'
import { Crossfade } from '../components/ui'
import { artTint, type ArtTint } from './artTint'

/**
 * The whole page tinted by the artwork in focus, with that artwork on the right fading into the tint to the
 * left and at its foot (Home's hero). Fixed behind the page; the tint glides from one title's colours to the
 * next while the art crossfades. `tintFrom` is the image the colours are read from (a poster carries a title's
 * colours better than a still), `art` the wide picture shown.
 */
export function ArtBackdrop({ art, tintFrom }: { art: string | null | undefined; tintFrom?: string | null }) {
  const [tint, setTint] = useState<ArtTint | null>(null)
  const from = tintFrom ?? art
  useEffect(() => {
    if (!from) return
    let live = true
    void artTint(from).then((t) => { if (live && t) setTint(t) })
    return () => { live = false }
  }, [from])
  const style = tint ? { '--ab-top': tint.top, '--ab-bottom': tint.bottom } as React.CSSProperties : undefined
  return (
    <div className="art-backdrop" style={style} aria-hidden="true" data-testid="art-backdrop" data-tinted={!!tint}>
      <div className="art-backdrop-art"><Crossfade src={art} priority /></div>
      <div className="art-backdrop-scrim" />
    </div>
  )
}
