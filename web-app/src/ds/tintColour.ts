/**
 * The page colour of a picture's pixels: the hue that carries the picture (the teal of an underwater still,
 * the blue of a winter night), deep enough that white text on it reads at TV distance (white on the result is
 * at least 6:1). No imports: the tint worker (tint.worker.ts) runs it too.
 */
type RGB = [number, number, number]

function toHsl([r, g, b]: RGB): [number, number, number] {
  const R = r / 255, G = g / 255, B = b / 255
  const max = Math.max(R, G, B), min = Math.min(R, G, B), l = (max + min) / 2
  if (max === min) return [0, 0, l]
  const d = max - min
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min)
  const h = max === R ? (G - B) / d + (G < B ? 6 : 0) : max === G ? (B - R) / d + 2 : (R - G) / d + 4
  return [h * 60, s, l]
}

function fromHsl(h: number, s: number, l: number): RGB {
  const k = (n: number) => (n + h / 30) % 12
  const a = s * Math.min(l, 1 - l)
  const f = (n: number) => l - a * Math.max(-1, Math.min(k(n) - 3, Math.min(9 - k(n), 1)))
  return [Math.round(f(0) * 255), Math.round(f(8) * 255), Math.round(f(4) * 255)]
}

function luminance([r, g, b]: RGB): number {
  const f = (v: number) => { const c = v / 255; return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4 }
  return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)
}

/** White on this luminance is (1.05 / (L + 0.05)): 0.125 gives 6:1. */
const TARGET_L = 0.125

export function tintOf(data: ArrayLike<number>): string {
  // Twelve hue buckets, each pixel weighted by how colourful and how bright it is.
  const weight = new Array<number>(12).fill(0)
  const sum = Array.from({ length: 12 }, () => [0, 0, 0])
  let grey = [0, 0, 0], greyN = 0
  for (let i = 0; i + 3 < data.length; i += 4) {
    const px: RGB = [data[i]!, data[i + 1]!, data[i + 2]!]
    const [h, s, l] = toHsl(px)
    greyN++; grey = [grey[0]! + px[0], grey[1]! + px[1], grey[2]! + px[2]]
    if (l < 0.08 || l > 0.94 || s < 0.18) continue
    const w = s * s * (1 - Math.abs(l - 0.5))
    const b = Math.floor(h / 30) % 12
    weight[b]! += w
    sum[b]![0]! += px[0] * w; sum[b]![1]! += px[1] * w; sum[b]![2]! += px[2] * w
  }
  let best = -1, bestW = 0
  for (let b = 0; b < 12; b++) {
    // A bucket is helped by its neighbours, so a hue split across a boundary still wins.
    const w = weight[b]! + 0.5 * (weight[(b + 11) % 12]! + weight[(b + 1) % 12]!)
    if (w > bestW) { bestW = w; best = b }
  }
  const total = weight.reduce((a, b) => a + b, 0)
  let h: number, s: number
  if (best < 0 || total < greyN * 0.01) {
    // Hardly any colour: a slate leaning to the picture's own cast.
    const avg: RGB = greyN ? [grey[0]! / greyN, grey[1]! / greyN, grey[2]! / greyN] : [30, 36, 48]
    ;[h] = toHsl(avg)
    s = 0.18
  } else {
    const w = weight[best]!
    ;[h, s] = toHsl([sum[best]![0]! / w, sum[best]![1]! / w, sum[best]![2]! / w])
    s = Math.min(0.78, Math.max(0.42, s))
  }
  // Find the lightness that lands on the target luminance (luminance rises with lightness).
  let lo = 0, hi = 0.6
  for (let n = 0; n < 18; n++) {
    const mid = (lo + hi) / 2
    if (luminance(fromHsl(h, s, mid)) > TARGET_L) hi = mid; else lo = mid
  }
  const [r, g, b] = fromHsl(h, s, lo)
  return `rgb(${r} ${g} ${b})`
}

