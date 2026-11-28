import { useMemo } from 'react'
import { useQuery } from '@tanstack/react-query'
import { playbackOptions } from '../api/hooks'
import type { PlaybackOption } from '../api/types'
import { useSession } from '../store/session'
import { Button, Modal } from '../components/ui'
import { languageName } from '../lib/util'
import { FocusGroup } from '../nav/Focusable'
import type { PlaybackReq } from './usePlayback'

const MAX_NAMED = 3

export function audioDescription(option: PlaybackOption): string {
  if (!option.audio_verified) return 'Audio unverified'
  // A file dubbed into many languages names three, the default first, and counts the rest: the row must fit a phone.
  const first = option.default_audio_language
  // A short list keeps the file's own order; only a list that will be cut puts the default where it survives the cut.
  const codes = option.audio_languages.length > MAX_NAMED ? [...option.audio_languages].sort((x, y) => Number(y === first) - Number(x === first)) : option.audio_languages
  const names = codes.map(languageName)
  const tracks = names.length > MAX_NAMED ? `${names.slice(0, MAX_NAMED).join(', ')} +${names.length - MAX_NAMED} more` : names.join(', ')
  const defaultAudio = option.default_audio_language ? languageName(option.default_audio_language) : 'unverified'
  return `Verified tracks: ${tracks || 'unknown'} · Default audio: ${defaultAudio}`
}

export function useChannelAudio(req: PlaybackReq, forceChoice: boolean) {
  const profile = useSession((s) => s.profile)
  const enabled = req.id.startsWith('ch:') || req.id.startsWith('prog:')
  const query = useQuery({
    queryKey: ['playback-options', profile?.id, req.id, req.sourceId, profile?.languages.join(',')],
    enabled,
    queryFn: ({ signal }) => playbackOptions(req.id, req.sourceId ?? undefined, signal),
    staleTime: 0,
  })
  const automatic = query.data?.options.find((option) => option.variant_id === query.data?.automatic_variant_id)
  const requested = query.data?.options.find((option) => option.variant_id === req.variantId)
  const approved = req.variantId ? requested && (req.allowUnverifiedAudio || requested.variant_id === automatic?.variant_id) ? requested : undefined : automatic
  const blocked = enabled && (forceChoice || !approved)
  const variantId = enabled ? approved?.variant_id : req.variantId
  const request = useMemo(() => blocked ? null : { ...req, variantId }, [blocked, req, variantId])
  return { enabled, query, blocked, request }
}

export function ChannelAudioPrompt({ audio, onChoose, onCancel }: {
  audio: ReturnType<typeof useChannelAudio>; onChoose: (option: PlaybackOption, explicit: boolean) => void; onCancel: () => void;
}) {
  return <Modal open={audio.blocked} onClose={onCancel} title="Choose channel audio" firstFocusKey="channel-audio:cancel" wide>
    {audio.query.isPending ? <p role="status" className="muted">Checking audio evidence before starting playback…</p>
      : audio.query.error ? <p role="alert" className="acct-error">Audio could not be checked. No new stream has started.</p> : <>
      <p className="acct-note">Preferred audio: {audio.query.data?.preferred_languages.map(languageName).join(', ') || 'All languages'}. A provider name or language hint does not prove spoken audio.</p>
      <p className="acct-small">Choosing a source below explicitly accepts its listed audio for this playback. Cancel leaves this playback request without starting a new stream.</p>
      {!!audio.query.data?.options.length && <FocusGroup focusKey="channel-audio:options" className="acct-list">
        {audio.query.data.options.map((option) => <Button key={option.variant_id} focusKey={`channel-audio:${option.variant_id}`} className="secret-choice" onEnter={() => onChoose(option, option.variant_id !== audio.query.data?.automatic_variant_id)}>
          <span className="flex flex-col">
            <strong>Play {option.source_name}</strong>
            <span className="acct-small">{audioDescription(option)}{option.language_hint ? ` · Provider hint: ${languageName(option.language_hint)}` : ''}</span>
            <span className="acct-small">{option.provider_label}</span>
          </span>
        </Button>)}
      </FocusGroup>}
      {!audio.query.data?.options.length && <p className="muted">No authorized channel source is available.</p>}
    </>}
    {/* Cancel stays under the sources and takes the focus first: Up from it reaches the last source. */}
    <div className="acct-actions">
      {!audio.query.isPending && audio.query.error && <Button focusKey="channel-audio:retry" primary onEnter={() => void audio.query.refetch()}>Retry audio check</Button>}
      <Button focusKey="channel-audio:cancel" ghost onEnter={onCancel}>Cancel playback</Button>
    </div>
  </Modal>
}
