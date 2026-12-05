import { create } from 'zustand'
import type { Tile } from '../api/types'
import type { OverflowItem } from '../ds'
import { inTvShell } from '../shell'
import { useLongPress, type LongPressProps } from './longPress'

/**
 * "Play on…": a long press on any Play control offers this account's other open devices, and the one
 * chosen plays it while this device becomes its remote. A plain press never changes: it plays here.
 *
 * A request carries what the control's ordinary press does (`start`). Choosing this device runs it as it
 * is; choosing another arms the next play for that device (cast/controller.ts, armPlayOn) and runs it, so
 * whatever the press would have resolved on the way (version, audio track, resume point, source) is what
 * the other device is asked to load.
 */
export interface PlayOnRequest {
  /** What is being played, for the sheet's heading. */
  title: string
  /** Exactly what a plain press on the control does. */
  start: () => void
}

interface PlayOnUi {
  request: PlayOnRequest | null
  open: (request: PlayOnRequest) => void
  close: () => void
}

export const usePlayOnUi = create<PlayOnUi>((set) => ({
  request: null,
  open: (request) => set({ request }),
  close: () => set({ request: null }),
}))

/** Inside the Android TV app this device only receives: it never offers to play somewhere else. */
export const canPlayOn = (): boolean => !inTvShell()

/** Open the sheet for `request` (from a menu entry, say). Nothing happens inside the TV app. */
export function openPlayOn(request: PlayOnRequest): void {
  if (canPlayOn()) usePlayOnUi.getState().open(request)
}

/**
 * Props for the element that wraps a Play control: a long press (finger, mouse, held OK, right click,
 * Menu key) opens the sheet, a plain press is left to the control. Inside the TV app, or with no request,
 * nothing is attached and the control behaves exactly as it always has.
 */
export function usePlayOnHold(request: PlayOnRequest | null): LongPressProps {
  return useLongPress(request && canPlayOn() ? () => usePlayOnUi.getState().open(request) : null)
}

/** The accessible way in, for a control's ⋯ menu or a card's menu: "Play on…". Null inside the TV app. */
export function playOnItem(request: PlayOnRequest, extra: Partial<OverflowItem> = {}): OverflowItem | null {
  if (!canPlayOn()) return null
  return { key: 'play-on', icon: 'tv', label: 'Play on…', testId: 'play-on-item', onEnter: () => openPlayOn(request), ...extra }
}

/* A card's Play on… plays the card's tile the way components/playAction.ts plays it (resume point, version
   and audio chosen as Play would). PlayOnHost holds that one play action, so the cards need none of their own. */
type TilePlay = (tile: Pick<Tile, 'id' | 'kind'>) => void
let tilePlay: TilePlay | null = null
export function registerTilePlay(play: TilePlay | null): void { tilePlay = play }

/** Cards that play rather than open: a channel, an episode, anything already in progress (Continue Watching). */
export function playsFromCard(tile: Pick<Tile, 'kind' | 'progress_pct' | 'sources'>): boolean {
  if (!tile.sources?.some((s) => s.playable_in_app)) return false
  return tile.kind === 'channel' || tile.kind === 'episode' || (tile.progress_pct ?? 0) > 0
}

/** "Play on…" for a card's menu, or null where it does not apply (not playable, inside the TV app). */
export function cardPlayOnItem(tile: Pick<Tile, 'id' | 'kind' | 'title' | 'progress_pct' | 'sources'>): OverflowItem | null {
  if (!playsFromCard(tile)) return null
  return playOnItem({ title: tile.title, start: () => tilePlay?.(tile) }, { group: 1 })
}
