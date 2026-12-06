import { useEffect, useMemo, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { useLocation, useNavigate, useParams, useSearchParams } from 'react-router'
import {
  createRoom, useCreateRequest, useOpenRequestFor, usePlaybackOptions, useSimilarTitles, useTitle, useTitleActivity, useToggleFavorite, useToggleWatchlist, useWatchlist,
} from '../api/hooks'
import { api, ok } from '../api/client'
import type { EpisodeTile, PlaybackOption, Room, SourceBadge } from '../api/types'
import { Attribution, Button, Chip, ErrorState, Modal } from '../components/ui'
import { HRow, Icon, Section, SectionHeader, type OverflowItem } from '../ds'
import { CircleAction, ProgressRing } from '../ds/CircleAction'
import { useArtTint } from '../ds/pageTint'
import { creditLine, useTitleExtras, type TitleMetadata, type TitleReview, type TitleVideo } from '../api/titleExtras'
import { useMediaActions } from '../api/mediaActions'
import { SavedScenes } from '../components/ViewingScenes'
import { OfflineEpisodeAction } from '../components/OfflineEpisodes'
import { CatalogPicker } from '../components/CatalogPicker'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { useBackHandler, useGo, useRestoreFocus } from '../nav/back'
import { useHistoryState } from '../nav/historyState'
import { usePlayAction } from '../components/playAction'
import { PlayOnHold } from '../cast/PlayOnSheet'
import { playOnItem } from '../cast/usePlayOn'
import { useAdaptiveAccent } from '../lib/theme'
import { useSession } from '../store/session'
import { audioDescription } from '../player/channelAudio'
import { initialTrack, trackLabel } from '../player/audioTracks'
import { useLayout, usePhone } from '../lib/layout'
import { fmtDuration, languageName } from '../lib/util'
import { isOpenRequest, requestOf, tmdbRef } from '../lib/requests'
import { RequestStatus } from '../components/RequestStatus'
import { useUi } from '../store/ui'
import { ShareSheet } from '../room/ShareSheet'
import { useCan } from '../api/me'
import { handOff, inTvShell, prepareNativePlayback } from '../shell'
import { ActivityLine, ActivityRow, CastMoreRow, CastRow, EpisodeCard, EpisodeSpotlight, ExtrasRow, ReviewsRow, SimilarRow, StudioRow, personPath } from './title/Sections'
import { AfterFirstPaint, TitleFrame, TitlePreviewBody } from './title/Preview'
import { sizedBackdrop, titleSeed } from './title/seed'
import { Scores, audioChip, qualitySummary, shownRatings, subtitleChip, videoChip } from './title/Badges'

/** Seasons shown as chips; a series with more gets one drop-down. */
const MAX_SEASON_CHIPS = 8
const NO_EPISODES: EpisodeTile[] = []
/** Audio tracks shown as chips; a file with more gets one drop-down. */
const MAX_AUDIO_CHIPS = 4
const titlePath = (id: string) => `/title/${encodeURIComponent(id)}`

export function TitleScreen() {
  const id = decodeURIComponent(useParams().id ?? '')
  const profileId = useSession((s) => s.profile?.id)
  return <TitleDetails key={`${profileId}:${id}`} id={id} />
}

function formatDate(iso: string | null | undefined): string | null {
  if (!iso || !/^\d{4}-\d{2}-\d{2}/.test(iso)) return null
  const [y, m, d] = iso.slice(0, 10).split('-').map(Number)
  return new Date(Date.UTC(y!, m! - 1, d!)).toLocaleDateString(undefined, { month: 'short', day: 'numeric', year: 'numeric', timeZone: 'UTC' })
}

/** "1h 46m", "52m", "2h". */
export function runtimeText(min: number | null | undefined): string | null {
  if (!min || min <= 0) return null
  const h = Math.floor(min / 60), m = Math.round(min % 60)
  return h ? (m ? `${h}h ${m}m` : `${h}h`) : `${m}m`
}

function TitleDetails({ id }: { id: string }) {
  const { data: t, error, refetch } = useTitle(id)
  const [params] = useSearchParams()
  const location = useLocation()
  const navigate = useNavigate()
  const audio = usePlaybackOptions(t?.kind !== 'channel' && t?.sources.some((s) => s.playable_in_app) ? id : undefined)
  // In the TV app: Play on this page should start at once (instant start; only a hint, nothing plays).
  const playsHere = t?.kind !== 'channel' && t?.sources.some((s) => s.playable_in_app) === true
  useEffect(() => { if (playsHere) prepareNativePlayback(id) }, [id, playsHere])
  // null until the viewer picks one: the server then plays the preferred language, else the file's default.
  const [editionTracks, setEditionTracks] = useState<Record<string, number>>({})
  const [rememberEdition, setRememberEdition] = useState(false)
  const [savingEdition, setSavingEdition] = useState(false)
  const [pickedTrack, setPickedTrack] = useState<number | null>(null)
  const qc = useQueryClient()
  const watchlist = useWatchlist()
  const toggleFav = useToggleFavorite()
  const toggleWatch = useToggleWatchlist()
  const play = usePlayAction()
  const toast = useUi((s) => s.toast)
  const go = useGo()
  const phone = usePhone()
  const [picker, setPicker] = useState<null | 'play'>(params.get('choose') ? 'play' : null)
  // The ⋯ More Actions panel and the household activity panel, both from the right edge.
  const [panel, setPanel] = useState<null | 'more' | 'activity'>(null)
  // A review opened from Ratings & Reviews, read in full in a panel.
  const [review, setReview] = useState<TitleReview | null>(null)
  // A clear logo that failed to load: the name in type instead.
  const [logoBroken, setLogoBroken] = useState<string | null>(null)
  useEffect(() => {
    if (!picker) return
    const frame = requestAnimationFrame(() => setFocus('pick:cancel'))
    return () => cancelAnimationFrame(frame)
  }, [picker])

  // Where this title sits: an episode and a season name their show (and season) and link to them.
  const parent = t?.parent ?? null
  const nested = t?.kind === 'episode' || t?.kind === 'season'
  const showId = nested ? parent?.show?.id : undefined
  // The show's page has the seasons to switch between and the cast; an episode's or a season's page borrows them.
  const showQ = useTitle(showId)
  const ownSeasons = t?.seasons ?? []
  const pageSeason = parent?.season
  const seasons: EpisodeTile[] = ownSeasons.length ? ownSeasons
    : showQ.data?.seasons?.length ? showQ.data.seasons
      : pageSeason ? [{ id: pageSeason.id, kind: 'season', title: pageSeason.title, season_number: pageSeason.number, sources: [], is_favorite: false }] : []
  // The season the strip opens on: a series' first; for a season or an episode, its own (matched by number
  // when the show's list comes from another library copy).
  const defaultSeason = !nested ? seasons[0]?.id
    : pageSeason ? (seasons.find((s) => s.id === pageSeason.id) ?? seasons.find((s) => pageSeason.number != null && s.season_number === pageSeason.number))?.id ?? pageSeason.id : undefined
  const [pickedSeason, setPickedSeason] = useHistoryState<string | null>('season', null)
  const stripSeason = pickedSeason ?? defaultSeason ?? null
  // The episodes already in this page's payload (a series' first season, a season's own), else the season's page.
  const inline = (t?.kind === 'season' && stripSeason === defaultSeason) || (!nested && (!seasons.length || stripSeason === seasons[0]?.id))
  const fetchSeason = inline || !t ? undefined : t.kind === 'episode' && stripSeason === defaultSeason ? pageSeason?.id : stripSeason ?? undefined
  const seasonQ = useTitle(fetchSeason)
  const episodes: EpisodeTile[] = (inline ? t?.episodes : seasonQ.data?.episodes) ?? NO_EPISODES
  // The episode whose summary shows under the strip: the one in focus, else this page's own, else the next to watch.
  const [spotId, setSpotId] = useState<string | null>(null)
  const spotlit = episodes.find((e) => e.id === spotId) ?? episodes.find((e) => e.id === id)
    ?? episodes.find((e) => (e.progress_pct ?? 0) < 100) ?? episodes[0]
  // A touch screen has no focus to follow: each card carries its own two lines instead.
  const touch = useLayout() !== 'tv'
  // A fast Down press can reach the strip before its cards register. Complete that
  // move on the current episode, unless the viewer has already moved elsewhere.
  useEffect(() => {
    if (!episodes.length || getCurrentFocusKey() !== 'title:episodes') return
    const card = episodes.find(e => e.id === id) ?? episodes[0]!
    void setFocus(`episodes::${card.id}`)
  }, [episodes, id])

  // The household's activity and More like this are about the series, so its episodes share one answer.
  const extrasId = t && t.kind !== 'channel' ? (showId ?? t.id) : undefined
  const activity = useTitleActivity(extrasId)
  const similar = useSimilarTitles(extrasId)
  useAdaptiveAccent(parent?.show?.backdrop ?? t?.backdrop ?? t?.poster)
  // The page colour comes from the picture behind it (computed once per picture, then cached), and is read
  // from what the opening tile knew while the detail loads.
  const seed = titleSeed(id)
  const rawArt = t ? t.backdrop ?? parent?.show?.backdrop ?? t.poster : seed?.backdrop ?? seed?.poster
  const pageArt = sizedBackdrop(rawArt)
  const tint = useArtTint(rawArt)
  // Directors, studios, extras and reviews: shown once the hub carries them (api/titleExtras.ts).
  const meta = (t ?? {}) as TitleMetadata
  const extras = useTitleExtras(extrasId, !!t)
  const castNames = (t?.cast?.length ? t.cast : nested ? showQ.data?.cast ?? [] : []).flatMap((c) => (c.name ? [c.name] : []))
  // Thumbs up and down for this profile: read when the More Actions panel opens.
  const rating = useMediaActions(t ?? { id, kind: 'movie', title: '', sources: [], is_favorite: false }, panel === 'more' && !!t && t.kind !== 'channel')

  const createRequest = useCreateRequest()
  // null = closed; otherwise the seasons picked so far in the request dialog
  const [seasonPick, setSeasonPick] = useState<number[] | null>(null)
  // Watch together: the room made for this title, kept so opening the sheet again does not make another.
  const [room, setRoom] = useState<{ key: string; room: Room } | null>(null)
  const [sharing, setSharing] = useState(false)
  const [startingRoom, setStartingRoom] = useState(false)
  const mayStartRoom = useCan('rooms.create')
  const requestOpen = isOpenRequest(t?.request_state)
  // The open request itself, when this profile may list it: it has the time left and the detail the title does not carry.
  const request = useOpenRequestFor(t?.id, requestOpen)
  const followed = useRef(false)
  useEffect(() => {
    // It was open and no longer is (it arrived, failed or was declined): what this page shows of the title is out of date.
    if (followed.current && !request) void qc.invalidateQueries({ queryKey: ['title'] })
    followed.current = !!request
  }, [request, qc])
  const canRequest = !!t?.requestable && !requestOpen && !!tmdbRef(t.id)
  const { inApp, handoff } = useMemo(() => {
    const seen = new Set<string>()
    const uniq = (t?.sources ?? []).filter((s) => (seen.has(s.source_id + s.kind) ? false : (seen.add(s.source_id + s.kind), true)))
    return { inApp: uniq.filter((s) => s.playable_in_app), handoff: uniq.filter((s) => !s.playable_in_app) }
  }, [t])
  useRestoreFocus(!!t, inApp.length || handoff.length ? 'title:play' : canRequest ? 'title:request' : 'title:watchlist')
  // The Request button leaves once a request is open (also when another profile asked first); do not strand focus on it.
  useEffect(() => {
    if (requestOpen && !doesFocusableExist(getCurrentFocusKey())) void setFocus('title:watchlist')
  }, [requestOpen])

  // Back climbs: from an episode to its season, from a season to its show. Arriving from another title page
  // (the show's strip, More like this) Back simply returns there. Arriving from anywhere else (Home, search,
  // a link, the first page of the TV app) the episode's entry is replaced by its season's, so the next Back
  // reaches the show, and the one after that where the viewer came from.
  const from = (location.state as { from?: unknown } | null)?.from
  const up = t?.kind === 'episode' ? (parent?.season?.id ?? parent?.show?.id) : t?.kind === 'season' ? parent?.show?.id : undefined
  useBackHandler(() => {
    if (!up || (typeof from === 'string' && from.startsWith('/title/'))) return false
    navigate(titlePath(up), { replace: true, state: { from } })
    return true
  }, !!up)

  if (error) return <div className="page-pad"><ErrorState error={error} onRetry={() => void refetch()} /></div>
  if (!t) return <TitleFrame tint={tint} art={pageArt} loaded={false}><TitlePreviewBody seed={seed} /></TitleFrame>

  const onWatchlist = (watchlist.data ?? []).some((w) => w.id === t.id)
  const pct = t.progress_pct ?? 0
  const watched = pct >= 100
  const inProgress = (pct > 0 || (t.resume_position_ms ?? 0) > 0) && !watched
  const left = inProgress && pct > 0 && t.runtime_min ? Math.max(1, Math.round(t.runtime_min * (1 - pct / 100))) : null
  const canPlay = inApp.length > 0
  const requestShown = requestOf(t)

  // The file whose audio tracks are listed: the variant that plays by default, or the only one there is.
  const options = audio.data?.options ?? []
  const trackOption = t.kind === 'channel' ? undefined : options.find((o) => o.variant_id === audio.data?.automatic_variant_id) ?? (options.length === 1 ? options[0] : undefined)
  const tracks = trackOption?.audio_tracks ?? []
  const shownTrack = pickedTrack ?? audio.data?.remembered_audio_track ?? initialTrack(tracks, trackOption?.preferred_audio_track)
  const playing = tracks.find((track) => track.index === shownTrack)
  const playLabel = canPlay ? (t.kind !== 'channel' && audio.data && !audio.data.options.length ? 'Choose audio / source' : inProgress ? (left ? `Resume · ${left} min left` : 'Resume') : 'Play') : 'Open in app'

  const primary = () => {
    if (canPlay) {
      if (t.kind === 'channel') return void play(t)
      if (!audio.data) return void play(t)
      if (audio.data.remembered && audio.data.selection_required) { setPicker('play'); return }
      // A picked track is an explicit choice of that file's audio, so it needs no second confirmation.
      if (trackOption && pickedTrack !== null) return void play(t, null, { variantId: trackOption.variant_id, audioTrack: pickedTrack })
      if (audio.data?.automatic_variant_id) return void play(t, null, { variantId: audio.data.automatic_variant_id })
      // Never held for an audio choice (the owner's decision: "if one Spanish one sneaks through, my ears
      // aren't going to bleed"): an older server that names no automatic source still plays its best one.
      const best = options.find((o) => o.preferred_audio_available) ?? options[0]
      if (best) return void play(t, null, { variantId: best.variant_id, allowUnverifiedAudio: true })
      setPicker('play'); return
    }
    if (handoff.length === 1) return void play(t, handoff[0])
    setPicker('play')
  }
  // Picking a source is the choice: it plays, with no second "play this anyway?".
  const saveEdition = async (variant?: string, track?: number | null) => {
    setSavingEdition(true)
    try {
      await ok(api.PUT('/playback/preference', { params: { query: { id: t.id, variant_id: variant, audio_track: track ?? undefined } } }))
      await audio.refetch()
      return true
    } catch {
      toast('Could not save this edition. Check its audio and try again.', 'error')
      return false
    } finally { setSavingEdition(false) }
  }
  const editionTrack = (option: PlaybackOption) => editionTracks[option.variant_id]
    ?? (option.variant_id === trackOption?.variant_id ? pickedTrack : null)
    ?? initialTrack(option.audio_tracks ?? [], option.preferred_audio_track)
  const chooseVariant = async (option: PlaybackOption) => {
    const track = rememberEdition ? editionTrack(option) : option.variant_id === trackOption?.variant_id ? pickedTrack : null
    if (rememberEdition && !await saveEdition(option.variant_id, track)) return
    setPicker(null); void play(t, null, { variantId: option.variant_id, allowUnverifiedAudio: true, audioTrack: track })
  }
  const choose = (s: SourceBadge) => { setPicker(null); void play(t, s) }
  const sendRequest = (picked?: number[]) => {
    const ref = tmdbRef(t.id)
    if (!ref || createRequest.isPending) return
    setSeasonPick(null)
    createRequest.mutate({ ...ref, seasons: picked?.length ? [...picked].sort((a, b) => a - b) : null }, {
      onSuccess: (r) => {
        // The button is about to be replaced by the request state; move on before it goes.
        if (getCurrentFocusKey() === 'title:request') void setFocus('title:watchlist')
        toast(r.state === 'pending_approval' ? 'Requested. Waiting for approval.' : 'Requested.', 'success')
      },
      onError: (e) => toast(e.message, 'error'),
    })
  }
  const startRequest = () => { if ((t.kind === 'show' || t.kind === 'series') && (t.request_seasons?.length ?? 0) > 1) setSeasonPick([]); else sendRequest() }
  // The library has part of this series: the request is for the seasons it is missing.
  const missing = t.request_missing ? t.request_seasons ?? [] : []
  const requestLabel = missing.length === 1 ? `Request season ${missing[0]}` : missing.length ? 'Request missing seasons'
    : t.request_state === 'declined' || t.request_state === 'failed' ? 'Request again' : 'Request'
  const toggleFavorite = () => toggleFav.mutate({ kind: t.kind, id: t.id, on: !t.is_favorite })
  const openTrailer = () => {
    // The TV app loads only this server's pages, so a new YouTube tab opens nowhere there. It is asked to
    // play `trailer:<id>` instead: the server answers with a hand-off to the TV's YouTube app, at the
    // trailer itself when TMDB knows it. A refusal is said by handOff. An episode's trailer is its show's.
    if (inTvShell()) return void handOff({ v: 1, kind: 'title', id: `trailer:${showId ?? t.id}` })
    const name = parent?.show?.title ?? t.title
    window.open(`https://www.youtube.com/results?search_query=${encodeURIComponent(`${name} ${t.year ?? ''} trailer`)}`, '_blank', 'noopener')
  }
  // A trailer or extra from Trailers & Extras: its page on its site (the TV hands trailers to its YouTube app).
  const openVideo = (v: TitleVideo) => {
    if (inTvShell()) return void handOff({ v: 1, kind: 'title', id: `trailer:${showId ?? t.id}` })
    window.open(v.url, '_blank', 'noopener')
  }
  const watchTogether = async () => {
    if (startingRoom) return
    // The room plays what Play would: the picked track's file, else the automatic variant.
    const variant = t.kind === 'channel' ? null : pickedTrack !== null && trackOption ? trackOption.variant_id : audio.data?.automatic_variant_id ?? null
    const track = pickedTrack !== null && trackOption ? pickedTrack : null
    const key = `${variant}|${track}`
    if (room?.key === key) { setSharing(true); return }
    setStartingRoom(true)
    try {
      setRoom({ key, room: await createRoom({ id: t.id, variant_id: variant, audio_track: track }) })
      setSharing(true)
    } catch (e) { toast(e instanceof Error ? e.message : 'Could not start a room.', 'error') } finally { setStartingRoom(false) }
  }
  const choosable = t.kind !== 'channel' && inApp.length > 0
  const refresh = () => { for (const key of ['home', 'search', 'browse', 'title', 'title-activity', 'history']) void qc.invalidateQueries({ queryKey: [key] }) }
  const report = (atEnd: boolean) => {
    const dur = (t.runtime_min ?? 0) * 60_000
    return ok(api.POST('/playback/progress', { body: { id: t.id, watched: atEnd, position_ms: atEnd ? dur : 0, duration_ms: dur || null, state: 'stopped' } }))
  }
  const toggleWatched = async () => {
    try {
      await report(!watched)
      refresh()
      toast(watched ? 'Marked as unwatched.' : 'Marked as watched.', 'success')
    } catch { toast('Could not save watched status. Try again.', 'error') }
  }
  const startOver = async () => {
    try { await report(false) } catch { toast('Could not restart this title. Try again.', 'error'); return }
    refresh()
    primary()
  }

  // The next episode of this one's season, when the strip lists it.
  const at = t.kind === 'episode' ? episodes.findIndex((e) => e.id === t.id) : -1
  const next = at >= 0 ? episodes[at + 1] : undefined
  const openEpisode = (e: EpisodeTile) => {
    if (e.id === t.id) return
    // Moving along a season replaces this episode, so Back still leads where it would have from here.
    if (t.kind === 'episode') go(titlePath(e.id), { replace: true, state: { from } })
    else go(titlePath(e.id))
  }

  // A long press on Play (or the ⋯ menu's Play on…) sends what Play would play to another of the account's devices.
  const playOnRequest = canPlay || handoff.length > 0 ? { title: t.title, start: primary } : null
  // The ⋯ menu: what is seldom used. The pickers it opens are the ones the page always had.
  const menu: OverflowItem[] = [
    ...(canPlay && mayStartRoom ? [{ key: 'together', icon: 'people', label: startingRoom ? 'Starting a room…' : 'Watch together', onEnter: () => void watchTogether(), testId: 'title-together', disabled: startingRoom, group: 1 } as OverflowItem] : []),
    ...(next ? [{ key: 'next', icon: 'next', label: 'Play next episode', onEnter: () => void play(next), testId: 'title-next', group: 1 } as OverflowItem] : []),
    // "Play on…": the same choice a long press on Play offers, for a keyboard or a screen reader.
    ...(playOnRequest ? [playOnItem(playOnRequest, { group: 1 })].filter((i): i is OverflowItem => !!i) : []),
    // The favourite toggles in place, so the list then says what it has become.
    ...(t.kind !== 'channel' ? [{ key: 'fav', icon: 'heart', label: t.is_favorite ? 'Remove from favorites' : 'Add to favorites', onEnter: toggleFavorite, testId: 'title-fav', pressed: !!t.is_favorite, fillWhenPressed: true, keepOpen: true, group: 1 } as OverflowItem] : []),
    ...(choosable && tracks.length ? [{ key: 'audio', icon: 'audio', label: `Audio · ${playing ? trackLabel(playing) : 'Choose'}`, onEnter: () => setPicker('play'), testId: 'title-audio', group: 2 } as OverflowItem] : []),
    ...(choosable ? [{ key: 'source', icon: 'version', label: `Version · ${trackOption?.source_name ?? (inApp.length === 1 ? inApp[0]!.name : 'Choose')}`, onEnter: () => setPicker('play'), testId: 'title-source', group: 2 } as OverflowItem] : []),
    ...(canRequest && (canPlay || handoff.length > 0) ? [{ key: 'request', icon: 'plus', label: requestLabel, onEnter: startRequest, testId: 'title-request', group: 2 } as OverflowItem] : []),
    // This profile's thumbs, which tune For You: they toggle in place, like the cards' fan.
    ...(t.kind !== 'channel' ? [
      { key: 'rate-up', icon: 'thumbUp', label: rating.vote === 'up' ? 'Remove thumbs up' : 'Thumbs up', pressed: rating.vote === 'up', fillWhenPressed: true, keepOpen: true, testId: 'title-thumb-up', disabled: !rating.ready || rating.busy, group: 3,
        onEnter: () => void rating.rate(rating.vote === 'up' ? null : 'up') } as OverflowItem,
      { key: 'rate-down', icon: 'thumbDown', label: rating.vote === 'down' ? 'Remove thumbs down' : 'Thumbs down', pressed: rating.vote === 'down', fillWhenPressed: true, keepOpen: true, testId: 'title-thumb-down', disabled: !rating.ready || rating.busy, group: 3,
        onEnter: () => void rating.rate(rating.vote === 'down' ? null : 'down') } as OverflowItem,
    ] : []),
  ]
  const runItem = (item: OverflowItem) => { if (!item.keepOpen) setPanel(null); item.onEnter() }

  const audioChips = tracks.length > 0 && (
    <section className="flex flex-col gap-2" aria-label="Audio" data-testid="title-audio-tracks">
      <h2 className="label">Audio</h2>
      <FocusGroup focusKey="title:audio" className="lib-chips">
        {/* A file dubbed into many languages gets one control, like a long list of seasons. */}
        {tracks.length > MAX_AUDIO_CHIPS
          ? <CatalogPicker scope="title:audio-pick" label="Audio" search={false} testId="audio-picker" value={String(shownTrack ?? '')}
              options={tracks.map((track) => ({ id: String(track.index), label: trackLabel(track) }))} onChange={(picked) => setPickedTrack(Number(picked))} />
          : tracks.map((track) => (
            <Chip key={track.index} focusKey={`title:audio:${track.index}`} pressed={track.index === shownTrack} onEnter={() => setPickedTrack(track.index)}>{trackLabel(track)}</Chip>
          ))}
      </FocusGroup>
    </section>
  )

  const showTitle = nested ? parent?.show?.title : undefined
  const episodeCount = parent?.episode_count
  // The best copy that plays here, as the server describes it; an older server only names it on a source badge.
  const media = t.media_quality ?? null
  const badgeQuality = media ? null : inApp.find((s) => s.quality)?.quality ?? null
  const scores = shownRatings(t.ratings, t.rating)
  const cast = t.cast?.length ? t.cast : nested ? showQ.data?.cast ?? [] : []
  const stripTitle = seasons.find((s) => s.id === stripSeason)?.title ?? (t.kind === 'season' ? t.title : undefined)
  // The clear logo of the film or series (an episode borrows its show's), else its name in heavy type.
  const logo = nested ? showQ.data?.logo ?? null : t.logo ?? null
  const heading = showTitle ?? t.title
  const mark = logo && logoBroken !== logo
    ? <><img className="tp-logo-img" src={logo} alt="" fetchPriority="high" onError={() => setLogoBroken(logo)} /><span className="sr-only">{heading}</span></>
    : <span className="tp-logo-text">{heading}</span>
  const year = t.release_date && t.kind === 'episode' ? formatDate(t.release_date) : t.year ? String(t.year) : formatDate(t.release_date)
  const runtime = runtimeText(t.runtime_min)
  const genres = (t.genres?.length ? t.genres : nested ? showQ.data?.genres ?? [] : []).slice(0, 2).join(', ')
  const starring = cast.flatMap((c) => (c.name ? [c.name] : [])).slice(0, 4)
  const credit = creditLine(meta.crew) ?? (starring.length ? `Starring ${starring.join(', ')}` : null)
  // The right end of the actions line: the picture, the sound (and later subtitles) of the copy that plays.
  const video = t.kind === 'channel' ? null : videoChip(media ?? trackOption?.media_quality, badgeQuality)
  const sound = t.kind === 'channel' ? null : audioChip(playing, languageName, media)
  const subs = t.kind === 'channel' ? null : subtitleChip((media as { subtitles?: { language: string; codec?: string; forced: boolean }[] | null } | null)?.subtitles, languageName)
  const resume = canPlay && inProgress && t.kind !== 'channel'
  const leftText = left ? `${left >= 60 ? runtimeText(left) : `${left}m`} left` : null
  const entries = activity.data?.entries ?? []
  const crumbs = (t.kind === 'episode' && (parent?.season || parent?.episode_number != null)) || (t.kind === 'season' && episodes.length > 0)

  return (
    <TitleFrame kind={t.kind} tint={tint} art={pageArt} loaded>
      <div className="tp-page">
        <div className="tp-hero">
          {showId && showTitle ? (
            <h1 className="tp-logo">
              <Focusable focusKey="title:show" className="tp-show" role="link" label={`${showTitle}, open the show`} onEnter={() => go(titlePath(showId))} data-testid="title-show-link">{mark}</Focusable>
            </h1>
          ) : <h1 className="tp-logo"><span className="tp-show">{mark}</span></h1>}
          {t.kind === 'episode' && <p className="tp-sub">{parent?.episode_title ?? t.title}</p>}
          {t.kind === 'season' && showTitle && <p className="tp-sub">{t.title}</p>}
          {crumbs && (
            <FocusGroup focusKey="title:crumbs" className="tp-se">
              {t.kind === 'episode' && parent?.season && (
                <Focusable focusKey="title:season" className="ds-pill" role="link" label={`${parent.season.title}, open the season`} onEnter={() => go(titlePath(parent.season!.id))} data-testid="title-season-link">
                  {parent.season.title}
                </Focusable>
              )}
              {t.kind === 'episode' && parent?.episode_number != null && <span>Episode {parent.episode_number}{episodeCount ? ` of ${episodeCount}` : ''}</span>}
              {t.kind === 'season' && <span>{episodes.length} episode{episodes.length === 1 ? '' : 's'}</span>}
            </FocusGroup>
          )}
          <p className="tp-meta" data-testid="title-meta">
            {year && <span>{year}</span>}
            {runtime && <span>{runtime}</span>}
            {genres && <span>{genres}</span>}
            {t.content_rating && <span className="tp-rating" aria-label={`Rated ${t.content_rating}`}>{t.content_rating}</span>}
            {/* TMDB's own score only when no critic or audience score is known. */}
            {t.rating && !scores.length ? <span className="ds-star"><b>★</b> {t.rating.toFixed(1)}</span> : null}
          </p>
          <Scores ratings={scores} />
          {t.overview && <p className="tp-overview">{t.overview}</p>}
          {credit && <p className="tp-credit" data-testid="title-starring">{credit}</p>}

          <div className="tp-actrow">
            <FocusGroup focusKey="title:actions" className="tp-actions ds-circle-row" preferred="title:play">
              {(canPlay || handoff.length > 0) && (
                <PlayOnHold request={playOnRequest}>
                  <CircleAction pill focusKey="title:play" testId="title-play" className="tp-play" onEnter={primary}
                    label={resume && leftText ? `Resume, ${leftText}` : playLabel}
                    lead={resume ? <ProgressRing pct={pct} /> : <Icon name="play" filled />}
                    text={resume ? (leftText && !phone ? `Resume · ${leftText}` : 'Resume') : playLabel} />
                </PlayOnHold>
              )}
              {canRequest && !canPlay && !handoff.length && (
                <CircleAction pill focusKey="title:request" testId="title-request" className="tp-play" icon="plus" label={requestLabel} onEnter={startRequest} />
              )}
              {resume && <CircleAction focusKey="title:restart" icon="restart" label="Start over" onEnter={() => void startOver()} testId="title-restart" />}
              {t.kind !== 'channel' && (
                <CircleAction focusKey="title:watchlist" icon="bookmark" fillWhenPressed pressed={onWatchlist} label={onWatchlist ? 'On My List' : 'Add to My List'}
                  onEnter={() => toggleWatch.mutate({ id: t.id, on: !onWatchlist })} testId="title-watchlist" />
              )}
              {t.kind !== 'channel' && <CircleAction focusKey="title:trailer" icon="trailer" label="Watch Trailer" onEnter={openTrailer} testId="title-trailer" />}
              {canPlay && t.kind !== 'channel' && (
                <CircleAction focusKey="title:watched" icon="watched" pressed={watched} label={watched ? 'Mark unwatched' : 'Mark watched'} onEnter={() => void toggleWatched()} testId="title-watched" />
              )}
              {t.kind === 'episode' && t.sources.some(s => s.source_type === 'jellyfin') && <OfflineEpisodeAction id={id} focusKey="title:offline" />}
              {menu.length > 0 && (
                <CircleAction focusKey="title:more" icon="dots" label="More actions" text="More" expanded={panel === 'more'} popup="dialog" onEnter={() => setPanel('more')} testId="title-more" />
              )}
            </FocusGroup>
            {(video || sound || subs) && (
              <FocusGroup focusKey="title:formats" className="tp-formats" label="Picture and sound">
                {video && (choosable
                  ? <Focusable focusKey="title:fmt:video" className="tp-fmt" label={`Picture ${video}. Choose the version`} onEnter={() => setPicker('play')} data-testid="title-format-video"><span>{video}</span></Focusable>
                  : <span className="tp-fmt" data-testid="title-format-video">{video}</span>)}
                {sound && (choosable
                  ? <Focusable focusKey="title:fmt:audio" className="tp-fmt" label={`Audio ${sound}. Choose the audio`} onEnter={() => setPicker('play')} data-testid="title-format-audio"><Icon name="volume" /><span>{sound}</span></Focusable>
                  : <span className="tp-fmt" data-testid="title-format-audio"><Icon name="volume" /><span>{sound}</span></span>)}
                {subs && <span className="tp-fmt" data-testid="title-format-subtitles"><Icon name="cc" /><span>{subs}</span></span>}
              </FocusGroup>
            )}
          </div>

          {/* A finished earlier request says nothing about the seasons still missing. */}
          {requestShown && !(t.request_missing && !requestOpen) && (
            <div className="tp-status">
              <RequestStatus testId="title-request-state" progress={request?.progress ?? requestShown}>
                {requestShown.phase === 'available' ? 'Not in your library yet: it appears after the next library sync.' : null}
              </RequestStatus>
            </div>
          )}
          {!canPlay && !handoff.length && t.kind !== 'channel' && <p className="tp-note" data-testid="title-unavailable">Not available from your sources.</p>}
          <ActivityLine entries={entries} onOpen={() => setPanel('activity')} />
        </div>

        {(seasons.length > 0 || episodes.length > 0) && (
          <Section className="tp-section" label="Seasons and episodes" testId="episodes">
            {seasons.length > 1 ? (
              <FocusGroup focusKey="title:seasons" className="tp-seasons">
                {/* A long-running series would fill the screen with chips: past a row's worth, one control opens the list. */}
                {seasons.length > MAX_SEASON_CHIPS
                  ? <CatalogPicker scope="title:season" label="Season" search={false} testId="season-picker" value={stripSeason ?? ''}
                      options={seasons.map((s) => ({ id: s.id, label: s.title }))} onChange={(picked) => setPickedSeason(picked === defaultSeason ? null : picked)} />
                  : seasons.map((s) => (
                    <Chip key={s.id} focusKey={`season:${s.id}`} pressed={stripSeason === s.id} onEnter={() => setPickedSeason(s.id === defaultSeason ? null : s.id)}>{s.title}</Chip>
                  ))}
                {episodes.length > 0 && <small className="tp-count">{episodes.length} episode{episodes.length === 1 ? '' : 's'}</small>}
              </FocusGroup>
            ) : <SectionHeader title={stripTitle ?? 'Episodes'} meta={episodes.length > 0 && `${episodes.length} episode${episodes.length === 1 ? '' : 's'}`} />}
            <HRow focusKey="title:episodes" preferred={episodes.some((e) => e.id === t.id) ? `episodes::${t.id}` : undefined}>
              {episodes.map((e) => <EpisodeCard key={e.id} e={e} current={e.id === t.id} onOpen={() => openEpisode(e)} onFocus={() => setSpotId(e.id)} summary={touch} />)}
              {!episodes.length && <p className="muted">{fetchSeason && seasonQ.isPending ? 'Loading episodes…' : 'No episodes listed.'}</p>}
            </HRow>
            {!touch && episodes.length > 0 && <EpisodeSpotlight e={spotlit} />}
          </Section>
        )}

        <CastRow cast={cast} onOpen={(c) => go(personPath(c.name, c.id), { state: { photo: c.photo ?? null, character: c.character || null } })} />
        {/* The rows below the first screen mount after its first paint (only this part renders then). */}
        <AfterFirstPaint>{() => <>
          <ReviewsRow reviews={extras.data?.reviews ?? []} onOpen={setReview} />
          {(t.kind === 'movie' || t.kind === 'vod' || t.kind === 'episode') && <SavedScenes id={id} />}
          <ExtrasRow videos={extras.data?.videos ?? []} onOpen={openVideo} />
          <SimilarRow tiles={similar.data?.tiles ?? []} />
          {t.kind !== 'channel' && <CastMoreRow names={castNames} exclude={[extrasId ?? '', id]} />}
          {meta.studios?.[0] && <StudioRow studio={meta.studios[0]} kind={t.kind === 'movie' || t.kind === 'vod' ? 'movies' : 'shows'} exclude={showId ?? id} />}
          <div className="tp-attribution"><Attribution text={t.attribution || 'Availability data by JustWatch'} /></div>
        </>}</AfterFirstPaint>
      </div>

      <Modal open={panel === 'more'} onClose={() => setPanel(null)} title="More Actions" firstFocusKey={`title:menu:${(menu.find((m) => !m.disabled) ?? menu[0])?.key ?? ''}`} variant="panel" testId="title-more-panel">
        <FocusGroup focusKey="title:menu" className="tp-more-list" role="menu" label="More actions" data-testid="title-more-menu">
          {menu.map((item, i) => <span key={item.key} style={{ display: 'contents' }}>
            {i > 0 && (item.group ?? 0) !== (menu[i - 1]!.group ?? 0) && <hr className="tp-more-sep" />}
            <Focusable focusKey={`title:menu:${item.key}`} className="tp-more-item" role="menuitem" label={item.label} aria-pressed={item.pressed} disabled={item.disabled}
              data-testid={item.testId} onEnter={() => runItem(item)}>
              <Icon name={item.icon} filled={item.fillWhenPressed && item.pressed ? true : undefined} /><span>{item.label}</span>
            </Focusable>
          </span>)}
        </FocusGroup>
      </Modal>

      <Modal open={review !== null} onClose={() => setReview(null)} title={review ? `Review by ${review.username || review.author}` : 'Review'} firstFocusKey="title:review:close" variant="panel" testId="title-review-panel">
        {review && <div className="tp-review-full">
          {review.rating != null && <p className="tp-review-score">★ {(review.rating / 2).toFixed(1)} / 5</p>}
          <p>{review.content}</p>
        </div>}
        <div className="lib-actions"><Button focusKey="title:review:close" ghost onEnter={() => setReview(null)}>Close</Button></div>
      </Modal>
      <Modal open={panel === 'activity'} onClose={() => setPanel(null)} title="Activity" firstFocusKey="title:activity:close" variant="panel" testId="title-activity-panel">
        <ActivityRow entries={entries} bare />
        <div className="lib-actions"><Button focusKey="title:activity:close" ghost onEnter={() => setPanel(null)}>Close</Button></div>
      </Modal>
      <Modal open={picker !== null} onClose={() => setPicker(null)} title={canPlay ? 'Audio & version' : 'Open in'} firstFocusKey="pick:cancel" variant="sheet">
        {canPlay ? <>
          {audioChips}
          {audio.isPending && <p className="muted" role="status">Checking available sources…</p>}
          {audio.error && <ErrorState error={audio.error} onRetry={() => void audio.refetch()} />}
          {audio.data?.remembered && audio.data.selection_required && <p className="muted" role="status">Your remembered edition or audio changed. Choose an available version.</p>}
          {audio.data?.options.some(o => o.audio_verified) && (
            <section className="flex flex-col gap-2">
              <h2 className="label">Remember my next verified edition and audio choice</h2>
              <FocusGroup focusKey="pick:remember" className="lib-chips" role="group" label="Remember my next verified edition and audio choice">
                <Chip focusKey="pick:remember:on" pressed={rememberEdition} onEnter={() => setRememberEdition(true)}>On</Chip>
                <Chip focusKey="pick:remember:off" pressed={!rememberEdition} onEnter={() => setRememberEdition(false)}>Off</Chip>
              </FocusGroup>
            </section>
          )}
          {audio.data?.remembered && <div className="lib-actions"><Button focusKey="pick:forget" disabled={savingEdition} onEnter={() => void saveEdition()}>Forget saved edition</Button></div>}
          {!!audio.data?.options.length && (
            <section className="flex flex-col gap-2" aria-label="Version">
              {tracks.length > 0 && <h2 className="label">Version</h2>}
              {/* Two short lines per source, each cut with an ellipsis: a long label must never widen the sheet. */}
              {audio.data.options.map((option, i) => <div key={option.variant_id} className="flex flex-col gap-1">
                {rememberEdition && (option.audio_tracks?.length ?? 0) > 1 && <CatalogPicker scope={`pick:audio:${i}`} label={`Audio for ${option.source_name} · ${option.provider_label ?? t.title}`} search={false}
                  value={String(editionTrack(option) ?? '')} options={(option.audio_tracks ?? []).filter(track => track.language && track.language !== 'und').map(track => ({ id: String(track.index), label: trackLabel(track) }))}
                  onChange={value => setEditionTracks(old => ({ ...old, [option.variant_id]: Number(value) }))} />}
                <Button disabled={savingEdition || (rememberEdition && !option.audio_verified)} focusKey={`pick:${i}`} className="source-choice" onEnter={() => chooseVariant(option)}
                label={`${option.source_name} · ${audioDescription(option)}${option.provider_label ? ` · ${option.provider_label}` : ''}`}>
                <span className="truncate"><strong>{option.source_name}</strong>{option.provider_label && option.provider_label !== option.source_name ? ` · ${option.provider_label}` : ''}</span>
                {option.edition_label && <span className="label truncate">{option.edition_label}{option.runtime_ms ? ` · ${fmtDuration(option.runtime_ms / 1000)}` : ''}{(audio.data?.options.filter(copy => copy.edition_id === option.edition_id).length ?? 0) > 1 ? ' · Same cut, alternate encode' : ''}</span>}
                <span className="label truncate">{qualitySummary(option.media_quality) ? `${qualitySummary(option.media_quality)} · ` : ''}{audioDescription(option)}{!option.audio_verified && option.language_hint ? ` · Listed as ${languageName(option.language_hint)}` : ''}</span>
              </Button></div>)}
            </section>
          )}
          {audio.data && !audio.data.options.length && <p className="muted">No playable sources are available.</p>}
        </> : (
          <div className="flex flex-col gap-2">
            {handoff.map((s, i) => <Button key={s.source_id + s.kind} focusKey={`pick:${i}`} onEnter={() => choose(s)}>{s.name}</Button>)}
          </div>
        )}
        <div className="lib-actions"><Button focusKey="pick:cancel" ghost onEnter={() => setPicker(null)}>Cancel</Button></div>
      </Modal>

      <ShareSheet room={sharing ? room?.room ?? null : null} onClose={() => setSharing(false)} onStart={() => room && go(`/room/${room.room.code}?start=1`)} />

      <Modal open={seasonPick !== null} onClose={() => setSeasonPick(null)} title={missing.length ? `Request the rest of ${t.title}` : `Request ${t.title}`} firstFocusKey="reqpick:all">
        <div className="flex flex-col gap-3" data-testid="request-seasons">
          <Button focusKey="reqpick:all" primary onEnter={() => sendRequest()}>{missing.length ? 'All missing seasons' : 'All seasons'}</Button>
          <p className="label">Or pick seasons</p>
          <FocusGroup focusKey="reqpick:seasons" className="flex gap-2 flex-wrap">
            {(t.request_seasons ?? []).map((n) => (
              <Chip key={n} focusKey={`reqpick:s:${n}`} pressed={!!seasonPick?.includes(n)}
                onEnter={() => setSeasonPick((cur) => (cur === null ? cur : cur.includes(n) ? cur.filter((x) => x !== n) : [...cur, n]))}>Season {n}</Chip>
            ))}
          </FocusGroup>
          <Button focusKey="reqpick:some" disabled={!seasonPick?.length} onEnter={() => sendRequest(seasonPick ?? [])}>Request selected seasons</Button>
          <Button focusKey="reqpick:cancel" ghost onEnter={() => setSeasonPick(null)}>Cancel</Button>
        </div>
      </Modal>
    </TitleFrame>
  )
}
