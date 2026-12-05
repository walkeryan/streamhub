// Procedural artwork for mock mode: no network, no bundled third-party images.
const enc = (svg: string) => `data:image/svg+xml;utf8,${encodeURIComponent(svg)}`

function rng(seed: number) {
  let s = seed >>> 0
  return () => ((s = (s * 1664525 + 1013904223) >>> 0) / 4294967296)
}
const hash = (t: string) => [...t].reduce((a, c) => (a * 31 + c.charCodeAt(0)) >>> 0, 7)

function shapes(r: () => number, w: number, h: number, hue: number) {
  let out = ''
  for (let i = 0; i < 6; i++) {
    const cx = r() * w, cy = r() * h, rad = (0.15 + r() * 0.45) * Math.min(w, h) * (w > h ? 1.4 : 1)
    const hh = (hue + (r() - 0.5) * 70 + 360) % 360
    out += `<circle cx="${cx.toFixed(0)}" cy="${cy.toFixed(0)}" r="${rad.toFixed(0)}" fill="hsl(${hh.toFixed(0)} ${40 + r() * 30}% ${25 + r() * 25}%)" opacity="${0.35 + r() * 0.4}"/>`
  }
  return out
}

export function poster(title: string, year?: number): string {
  const seed = hash(title), r = rng(seed), hue = seed % 360
  const words = title.split(' ')
  const lines: string[] = []
  let cur = ''
  for (const w of words) {
    if ((cur + ' ' + w).trim().length > 11 && cur) { lines.push(cur); cur = w } else cur = (cur + ' ' + w).trim()
  }
  if (cur) lines.push(cur)
  const text = lines.slice(0, 4).map((l, i) => `<text x="24" y="${300 + i * 40}" font-family="Inter,Arial,sans-serif" font-weight="800" font-size="34" fill="#fff" letter-spacing="-1">${l.replace(/&/g, '&amp;')}</text>`).join('')
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 450"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="hsl(${hue} 55% 30%)"/><stop offset="1" stop-color="hsl(${(hue + 50) % 360} 60% 12%)"/></linearGradient></defs><rect width="300" height="450" fill="url(#g)"/>${shapes(r, 300, 450, hue)}<rect y="250" width="300" height="200" fill="#000" opacity=".35"/>${text}${year ? `<text x="24" y="430" font-family="Inter,Arial" font-size="16" fill="#fff" opacity=".7">${year}</text>` : ''}</svg>`)
}

export function backdrop(title: string): string {
  const seed = hash(title) + 99, r = rng(seed), hue = (seed * 7) % 360
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1280 720" preserveAspectRatio="xMidYMid slice"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="hsl(${hue} 50% 24%)"/><stop offset="1" stop-color="hsl(${(hue + 60) % 360} 55% 10%)"/></linearGradient></defs><rect width="1280" height="720" fill="url(#g)"/>${shapes(r, 1280, 720, hue)}</svg>`)
}

export function logo(name: string): string {
  const hue = hash(name) % 360
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 120 60"><text x="60" y="38" text-anchor="middle" font-family="Inter,Arial" font-weight="800" font-size="22" fill="hsl(${hue} 80% 85%)">${name.replace(/&/g, '&amp;').slice(0, 7)}</text></svg>`)
}

/**
 * Stand-in for generated matchup art: a night-field gradient with two soft glows and a scatter of
 * sparks. Neutral on purpose: no helmets, no logos, no text.
 */
export function matchupArt(seed: string): string {
  const r = rng(hash(seed))
  let sparks = ''
  for (let i = 0; i < 40; i++) sparks += `<circle cx="${(560 + (r() - 0.5) * 260).toFixed(0)}" cy="${(250 + (r() - 0.5) * 300).toFixed(0)}" r="${(1 + r() * 2.5).toFixed(1)}" fill="hsl(${30 + r() * 20} 95% ${60 + r() * 25}%)" opacity="${(0.4 + r() * 0.6).toFixed(2)}"/>`
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1120 630" preserveAspectRatio="xMidYMid slice"><defs><linearGradient id="n" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#0b1220"/><stop offset=".62" stop-color="#121a28"/><stop offset="1" stop-color="#1d3a24"/></linearGradient><radialGradient id="l"><stop offset="0" stop-color="#cfd8e6" stop-opacity=".55"/><stop offset="1" stop-color="#cfd8e6" stop-opacity="0"/></radialGradient><radialGradient id="g"><stop offset="0" stop-color="#ffb35c" stop-opacity=".5"/><stop offset="1" stop-color="#ffb35c" stop-opacity="0"/></radialGradient></defs><rect width="1120" height="630" fill="url(#n)"/><circle cx="150" cy="90" r="120" fill="url(#l)"/><circle cx="970" cy="90" r="120" fill="url(#l)"/><ellipse cx="300" cy="270" rx="230" ry="190" fill="#5c6b80" opacity=".35"/><ellipse cx="820" cy="270" rx="230" ry="190" fill="#7b8698" opacity=".35"/><circle cx="560" cy="270" r="170" fill="url(#g)"/>${sparks}</svg>`)
}

/** A film's clear logo for mock mode: its name in heavy display type on a transparent ground. */
export function titleLogo(title: string): string {
  // Heavy capitals in a tight box, as a real clear logo is cut; a long name on two lines.
  const words = title.toUpperCase().split(' ')
  const lines = title.length > 9 && words.length > 1 ? [words.slice(0, Math.ceil(words.length / 2)).join(' '), words.slice(Math.ceil(words.length / 2)).join(' ')] : [words.join(' ')]
  const size = 120, w = Math.round(Math.max(...lines.map((l) => l.length)) * size * 0.66), h = Math.round(size * 0.92 * lines.length)
  const text = lines.map((l, i) => `<text x="0" y="${Math.round(size * (0.84 + 0.92 * i))}" textLength="${w}" lengthAdjust="spacingAndGlyphs" font-family="Impact,'Arial Black',Inter,sans-serif" font-weight="900" font-size="${size}" fill="#f4f6f8">${l.replace(/&/g, '&amp;')}</text>`).join('')
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}">${text}</svg>`)
}

/** A stand-in head-and-shoulders portrait (no real person): a soft silhouette on a coloured ground. */
export function portrait(name: string): string {
  const seed = hash(name), hue = seed % 360, skin = 20 + (seed % 25), lit = 52 + (seed % 22)
  return enc(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 300"><rect width="200" height="300" fill="hsl(${hue} 45% 48%)"/><circle cx="100" cy="118" r="52" fill="hsl(${skin} 40% ${lit}%)"/><path d="M100 60c-34 0-54 20-54 46 10-14 30-22 54-22s44 8 54 22c0-26-20-46-54-46z" fill="hsl(${(hue + 180) % 360} 25% 22%)"/><path d="M20 300c4-60 40-96 80-96s76 36 80 96z" fill="hsl(${(hue + 200) % 360} 30% 18%)"/></svg>`)
}
