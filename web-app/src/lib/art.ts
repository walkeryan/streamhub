/*
 * TMDB artwork comes at one size per kind (the hub asks for posters at w342 and backdrops at w1280,
 * hub-server/app/adapters/tmdb/client.py), whatever the tile it fills. TMDB serves each picture at a ladder of
 * widths under the same path, so the browser is offered the ladder and picks the one that fits the tile
 * on this screen. Any other art (a library's, through the hub's own image proxy) is left as it is.
 */
const TMDB = /^(https:\/\/image\.tmdb\.org\/t\/p\/)(w\d+|original)(\/[A-Za-z0-9._-]+)$/

/** The widths TMDB publishes for each kind (its /configuration), small to large. */
const LADDERS = { poster: [185, 342, 500, 780], backdrop: [300, 780, 1280] } as const
export type ArtKind = keyof typeof LADDERS

/**
 * How wide the picture is drawn. `auto` lets a lazy image be measured where it is laid out (Chrome); elsewhere
 * the length after it is used: a poster tile is about 150 to 300 css px, a landscape tile or still 220 to 400.
 */
const SIZES: Record<ArtKind, string> = { poster: 'auto, 200px', backdrop: 'auto, 360px' }

/**
 * srcset and sizes for a TMDB picture of that kind; nothing for any other URL, nor for one at a width that kind
 * does not have (a picture of another kind: its ladder may not hold the widths offered).
 */
export function artSources(src: string | null | undefined, kind: ArtKind): { srcSet: string; sizes: string } | undefined {
  const m = src ? TMDB.exec(src) : null
  const ladder: readonly number[] = LADDERS[kind]
  if (!m || !ladder.includes(Number(m[2]?.slice(1)))) return undefined
  return { srcSet: ladder.map((w) => `${m[1]}w${w}${m[3]} ${w}w`).join(', '), sizes: SIZES[kind] }
}
