import '../styles/artbackdrop.css'
import { useEffect, useRef, useState } from 'react'
import { Crossfade } from '../components/ui'
import { artTint } from './pageTint'

/** The page's two colours: the art's tint (ds/pageTint.ts, the title page's) at the top, deepened towards the foot. */
interface ArtTint { top: string; bottom: string }
const DEFAULT: ArtTint = { top: '#1b2230', bottom: '#0f141d' }
const pair = (colour: string): ArtTint => ({ top: colour, bottom: `color-mix(in srgb, ${colour} 62%, #000)` })
const gradient = (t: ArtTint) =>
  `linear-gradient(180deg, ${t.top} 0%, color-mix(in srgb, ${t.top} 55%, ${t.bottom}) 42%, ${t.bottom} 78%, color-mix(in srgb, ${t.bottom} 70%, #000) 100%)`

/**
 * The whole page tinted by the artwork in focus, with that artwork on the right fading into the tint to the
 * left and at its foot (Home's hero). Fixed behind the page. A new tint fades in over the last one on its own
 * layer (opacity only: the compositor does it, nothing is repainted per frame) while the art crossfades.
 * `tintFrom` is the image the colours are read from (a poster carries a title's colours better than a still),
 * `art` the wide picture shown.
 */
export function ArtBackdrop({ art, tintFrom }: { art: string | null | undefined; tintFrom?: string | null }) {
  // Two tint layers: the last one, and the new one fading in over it.
  const [layers, setLayers] = useState<{ prev: ArtTint; cur: ArtTint; n: number }>({ prev: DEFAULT, cur: DEFAULT, n: 0 })
  const shown = useRef<ArtTint>(DEFAULT)
  const from = tintFrom ?? art
  useEffect(() => {
    if (!from) return
    let live = true
    void artTint(from).then((colour) => {
      if (!live || !colour || colour === shown.current.top) return
      const t = pair(colour)
      shown.current = t
      setLayers((l) => ({ prev: l.cur, cur: t, n: l.n + 1 }))
    })
    return () => { live = false }
  }, [from])
  return (
    <div className="art-backdrop" aria-hidden="true" data-testid="art-backdrop">
      <div className="art-backdrop-tint" style={{ background: gradient(layers.prev) }} />
      <div key={layers.n} className="art-backdrop-tint art-backdrop-tint-in" style={{ background: gradient(layers.cur) }} />
      <div className="art-backdrop-art"><Crossfade src={art} priority /></div>
      <div className="art-backdrop-scrim" />
    </div>
  )
}
