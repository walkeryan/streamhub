/**
 * The two colours a page is tinted with when artwork is in focus (the hero on Home): the most vivid hue of
 * the art's upper half and of its lower half, toned down so white text stays readable on them. Read from a
 * 32×32 copy of the image; cached per image.
 */
export interface ArtTint { top: string; bottom: string }

const cache = new Map<string, Promise<ArtTint | null>>()
const canvas = typeof document !== 'undefined' ? document.createElement('canvas') : null

type Rgb = [number, number, number]

function rgbToHsl([r, g, b]: Rgb): Rgb {
  r /= 255; g /= 255; b /= 255
  const max = Math.max(r, g, b), min = Math.min(r, g, b), l = (max + min) / 2
  if (max === min) return [0, 0, l]
  const d = max - min
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min)
  const h = max === r ? (g - b) / d + (g < b ? 6 : 0) : max === g ? (b - r) / d + 2 : (r - g) / d + 4
  return [h * 60, s, l]
}

/** The most vivid hue of a block of pixels: hue bins weighted by saturation and brightness, averaged within the best. */
function vivid(d: Uint8ClampedArray, from: number, to: number): Rgb | null {
  const bins = Array.from({ length: 12 }, () => ({ w: 0, r: 0, g: 0, b: 0 }))
  let grey = { w: 0, r: 0, g: 0, b: 0 }
  for (let i = from; i < to; i += 4) {
    const px: Rgb = [d[i]!, d[i + 1]!, d[i + 2]!]
    const [h, s, l] = rgbToHsl(px)
    const w = s * (1 - Math.abs(l - 0.5) * 1.6)
    if (s < 0.18 || w <= 0) { grey = { w: grey.w + 1, r: grey.r + px[0], g: grey.g + px[1], b: grey.b + px[2] }; continue }
    const bin = bins[Math.floor(h / 30) % 12]!
    bin.w += w; bin.r += px[0] * w; bin.g += px[1] * w; bin.b += px[2] * w
  }
  const best = bins.reduce((a, b) => (b.w > a.w ? b : a))
  if (best.w > 0.6) return [best.r / best.w, best.g / best.w, best.b / best.w]
  return grey.w ? [grey.r / grey.w, grey.g / grey.w, grey.b / grey.w] : null
}

/** Keep the hue, cap the lightness and lift the saturation: vivid, but white text reads on it. */
function tone(rgb: Rgb, maxL: number): string {
  const [h, s, l] = rgbToHsl(rgb)
  return `hsl(${h.toFixed(0)} ${(Math.min(0.9, s * 1.15) * 100).toFixed(0)}% ${(Math.min(maxL, Math.max(0.12, l)) * 100).toFixed(0)}%)`
}

async function read(src: string): Promise<ArtTint | null> {
  if (!canvas) return null
  try {
    const img = new Image()
    img.crossOrigin = 'anonymous'
    img.decoding = 'async'
    img.src = src
    await img.decode()
    canvas.width = canvas.height = 32
    const ctx = canvas.getContext('2d', { willReadFrequently: true })
    if (!ctx) return null
    ctx.drawImage(img, 0, 0, 32, 32)
    const d = ctx.getImageData(0, 0, 32, 32).data
    const half = d.length / 2
    const top = vivid(d, 0, half), bottom = vivid(d, half, d.length)
    if (!top && !bottom) return null
    return { top: tone(top ?? bottom!, 0.36), bottom: tone(bottom ?? top!, 0.3) }
  } catch {
    // A cross-origin image without CORS headers cannot be read: the page keeps its own colours.
    return null
  }
}

export function artTint(src: string): Promise<ArtTint | null> {
  let hit = cache.get(src)
  if (!hit) {
    hit = read(src)
    cache.set(src, hit)
    if (cache.size > 200) cache.delete(cache.keys().next().value!)
  }
  return hit
}
