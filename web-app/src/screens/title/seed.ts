import type { Tile } from '../../api/types'
import { shellBridge } from '../../shell'

/**
 * Making a title page open at once. A tile the viewer opens leaves what it knows (name, year, art, logo)
 * here, so the page draws its first screen from it while the full detail loads; a tile that takes focus
 * starts fetching the page's backdrop and logo, so they are in the cache by the time OK is pressed.
 */

const seeds = new Map<string, Tile>()

export function seedTitle(tile: Tile): void {
  seeds.delete(tile.id)
  seeds.set(tile.id, tile)
  if (seeds.size > 60) seeds.delete(seeds.keys().next().value!)
  preloadTitleArt(tile)
}

export function titleSeed(id: string): Tile | undefined {
  return seeds.get(id)
}

/**
 * The backdrop at the size the screen needs: a TV (and any window under about 1250 device pixels of art)
 * gets TMDB's w780 rather than w1280, a third of the bytes and of the decode on a TV's slow CPU.
 */
export function sizedBackdrop(src: string | null | undefined): string | null {
  if (!src) return null
  const small = !!shellBridge() || (typeof window !== 'undefined' && window.innerWidth * (window.devicePixelRatio || 1) * 0.64 < 1250)
  return small ? src.replace(/(image\.tmdb\.org\/t\/p\/)w1280\//, '$1w780/') : src
}

const warmed = new Set<string>()
function warm(src: string | null | undefined) {
  if (!src || warmed.has(src)) return
  warmed.add(src)
  if (warmed.size > 200) warmed.delete(warmed.values().next().value!)
  const img = new Image()
  img.decoding = 'async'
  img.fetchPriority = 'low'
  img.src = src
}

/** Start fetching a title page's backdrop and logo (a tile has taken focus; the page may open next). */
export function preloadTitleArt(tile: Pick<Tile, 'backdrop' | 'logo'>): void {
  warm(sizedBackdrop(tile.backdrop))
  warm(tile.logo)
}
