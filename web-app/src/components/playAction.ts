import { dispatchCastPlay } from '../cast/controller'
import { useEffect, useRef } from 'react'
import { useGo } from '../nav/back'
import { playbackOptions } from '../api/hooks'
import { grantAudioConsent } from '../player/audioConsent'
import { resolve } from '../player/usePlayback'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { handOff, inTvShell } from '../shell'
import type { SourceBadge, Tile } from '../api/types'

/** Start playback for a tile. In-app sources open the player directly; hand-off sources open the service's web URL. */
export function usePlayAction() {
  const go = useGo()
  const pending = useRef<AbortController | null>(null)
  useEffect(() => () => pending.current?.abort(), [])
  const toast = useUi((s) => s.toast)
  return async (t: Pick<Tile, 'id' | 'kind'>, source?: SourceBadge | null, opts?: { catchup?: string; variantId?: string; allowUnverifiedAudio?: boolean; audioTrack?: number | null }) => {
    if (source && !source.playable_in_app) {
      if (dispatchCastPlay('/play/' + encodeURIComponent(t.id) + '?' + new URLSearchParams({ source: source.source_id }))) return
      // Inside the Android TV app the TV opens the service's own app (it resolves the hand-off itself).
      if (inTvShell()) { handOff({ v: 1, kind: 'title', id: t.id, source_id: source.source_id }); return }
      try {
        const d = await resolve({ id: t.id, sourceId: source.source_id })
        const url = d.handoff?.web_url
        if (url) { window.open(url, '_blank', 'noopener'); toast(`Opened ${source.name} in a new tab.`) }
        else toast(`${source.name} cannot be opened from the web. Use the app on your TV or phone.`, 'error')
      } catch (e) { toast(e instanceof Error ? e.message : 'Could not open that service.', 'error') }
      return
    }
    pending.current?.abort()
    const controller = new AbortController()
    pending.current = controller
    const profileId = useSession.getState().profile?.id
    let variantId = opts?.variantId
    let allowUnverified = opts?.allowUnverifiedAudio
    if (!variantId && t.kind !== 'channel' && !opts?.catchup) {
      try {
        const choices = await playbackOptions(t.id, source?.source_id, controller.signal)
        if (controller.signal.aborted || useSession.getState().profile?.id !== profileId) return
        variantId = choices.automatic_variant_id ?? undefined
        if (!variantId && !choices.remembered) {
          const best = choices.options.find(o => o.preferred_audio_available) ?? choices.options[0]
          variantId = best?.variant_id
          allowUnverified = !!best
        }
        if (!variantId) { go(`/title/${encodeURIComponent(t.id)}?choose=1`); return }
      } catch (e) { if (controller.signal.aborted) return; toast(e instanceof Error ? e.message : 'Could not check audio. Choose a source from title details.', 'error'); return }
    }
    const q = new URLSearchParams()
    if (variantId) q.set('variant', variantId)
    if (allowUnverified && variantId) q.set('audio_choice', grantAudioConsent(t.id, variantId, { sourceId: source?.source_id, catchupProgrammeId: opts?.catchup }))
    // An audio track belongs to one variant's file; without the variant the index means nothing.
    if (opts?.audioTrack != null && variantId) q.set('audio', String(opts.audioTrack))
    if (source) q.set('source', source.source_id)
    if (opts?.catchup) q.set('catchup', opts.catchup)
    const qs = q.toString()
    go(`/play/${encodeURIComponent(t.id)}${qs ? `?${qs}` : ''}`)
  }
}
