import type { TitleDetail } from '../../api/types'

// The picture, sound and critics' lines of a title page: badges in the meta line (4K, Dolby Vision, Atmos)
// and the scores under it (Rotten Tomatoes, IMDb, Metacritic). Both come as structured fields from the
// server (media_quality, ratings); nothing here parses a display string. Plain text and small drawn
// marks only: no service's logo is shipped.

export type MediaQuality = NonNullable<TitleDetail['media_quality']>
export type TitleRating = NonNullable<TitleDetail['ratings']>[number]
type Badge = { key: string; text: string; label: string }

const RESOLUTION: Record<string, [string, string]> = {
  '4k': ['4K', '4K Ultra HD'],
  '1080p': ['1080p', '1080p HD'],
  '720p': ['720p', '720p HD'],
  sd: ['SD', 'Standard definition'],
}
const RANGE: Record<string, string> = { dolby_vision: 'Dolby Vision', hdr10_plus: 'HDR10+', hdr10: 'HDR10', hlg: 'HLG' }
const LAYOUT: Record<number, string> = { 6: '5.1', 7: '6.1', 8: '7.1' }

/** The badges for one copy's quality, best known first: resolution, dynamic range, then sound. */
export function qualityBadges(q: MediaQuality | null | undefined): Badge[] {
  if (!q) return []
  const out: Badge[] = []
  const res = q.resolution ? RESOLUTION[q.resolution] : undefined
  if (res) out.push({ key: 'res', text: res[0], label: res[1] })
  const range = q.dynamic_range ? RANGE[q.dynamic_range] : undefined
  if (range) out.push({ key: 'range', text: range, label: range })
  // Stereo and mono are what everything has: only surround and Atmos are worth a badge.
  if (q.atmos) out.push({ key: 'audio', text: 'Atmos', label: 'Dolby Atmos' })
  else if (q.audio_channels && LAYOUT[q.audio_channels]) out.push({ key: 'audio', text: LAYOUT[q.audio_channels]!, label: `${LAYOUT[q.audio_channels]} surround` })
  return out
}

/** One line for a version in the picker ("4K · Dolby Vision · Atmos"); empty when nothing is known. */
export function qualitySummary(q: MediaQuality | null | undefined): string {
  return qualityBadges(q).map((b) => b.text).join(' · ')
}

export function QualityBadges({ quality, fallback }: { quality?: MediaQuality | null; fallback?: string | null }) {
  const badges = qualityBadges(quality)
  // An older server only names a quality in words on the source badge.
  if (!badges.length && fallback) badges.push({ key: 'res', text: fallback, label: fallback })
  return <>{badges.map((b) => <span key={b.key} className="tp-badge ds-rating" data-badge={b.key} aria-label={b.label} title={b.label}>{b.text}</span>)}</>
}

/** Rotten Tomatoes calls a score of 60% or more fresh. */
export const FRESH_AT = 60
/** The scores a title page shows, in this order (IMDb first, as a TV's title page reads). Letterboxd and Trakt stay in the API. */
const SHOWN = ['imdb', 'rt_critics', 'rt_audience', 'metacritic', 'tmdb'] as const

/** The shown scores. TMDB's own vote (`fallbackTmdb`, the tile's rating) stands in when MDBList has no TMDB score. */
export function shownRatings(ratings: TitleRating[] | null | undefined, fallbackTmdb?: number | null): TitleRating[] {
  const by = new Map((ratings ?? []).map((r) => [r.source, r]))
  if (!by.has('tmdb') && fallbackTmdb && by.size) by.set('tmdb', { source: 'tmdb', value: fallbackTmdb, max: 10 })
  return SHOWN.flatMap((source) => by.get(source) ?? [])
}

const fmt = (r: TitleRating) => (r.max === 100 && r.source !== 'tmdb' ? String(Math.round(r.value)) : (r.max === 100 ? r.value / 10 : r.value).toFixed(1))

/** A tomato (fresh) or a splat (rotten); a full or a tipped bucket of popcorn. Drawn here, at text size. */
function Mark({ source, fresh }: { source: string; fresh: boolean }) {
  if (source === 'rt_critics') return fresh
    ? <svg viewBox="0 0 16 16" className="tp-score-mark" aria-hidden="true"><circle cx="8" cy="9.2" r="6" fill="#f93208" /><path d="M5.2 3.4c1.2.5 2 .5 2.8-.4.6 1 1.6 1.2 2.8.6-.4 1-1.4 1.6-2.8 1.5-1.4.1-2.4-.5-2.8-1.7z" fill="#00a843" /></svg>
    : <svg viewBox="0 0 16 16" className="tp-score-mark" aria-hidden="true"><path d="M8 1.5l1.4 3.3 3.4-1.6-1.2 3.5 3.4 1.3-3.4 1.4 1.3 3.5-3.5-1.6L8 14.5l-1.4-3.3-3.5 1.7 1.3-3.6L1 8l3.4-1.3-1.2-3.5 3.4 1.6z" fill="#0ac855" /></svg>
  if (source === 'rt_audience') return fresh
    ? <svg viewBox="0 0 16 16" className="tp-score-mark" aria-hidden="true"><circle cx="5.5" cy="4.5" r="2.2" fill="#f5e6c8" /><circle cx="10.5" cy="4.5" r="2.2" fill="#f5e6c8" /><circle cx="8" cy="3.4" r="2.2" fill="#fff4dd" /><path d="M3 6h10l-1.4 8.5H4.4z" fill="#f93208" /><path d="M6.3 6l.4 8.5M9.7 6l-.4 8.5" stroke="#fff" strokeWidth="1.1" /></svg>
    : <svg viewBox="0 0 16 16" className="tp-score-mark" aria-hidden="true"><path d="M2.5 9.5l8.4-5.3 3.2 7.9-8.6.6z" fill="#0ac855" /><circle cx="3" cy="13.6" r="1.4" fill="#f5e6c8" /><circle cx="6.2" cy="14.4" r="1.2" fill="#f5e6c8" /></svg>
  return null
}

/** Metacritic's own colours: green from 61, yellow from 40, red below. */
const metaBand = (v: number) => (v >= 61 ? 'good' : v >= 40 ? 'mixed' : 'bad')

/** One compact line of scores: a small mark, then the number. The source is in each item's accessible name. */
export function Scores({ ratings }: { ratings: TitleRating[] }) {
  if (!ratings.length) return null
  return (
    <ul className="tp-scores" aria-label="Ratings" data-testid="title-ratings">
      {ratings.map((r) => {
        const fresh = r.value >= FRESH_AT
        const value = fmt(r)
        if (r.source === 'rt_critics' || r.source === 'rt_audience') {
          const who = r.source === 'rt_critics' ? 'critics' : 'audience'
          const label = `Rotten Tomatoes ${who} ${value}%, ${fresh ? 'fresh' : 'rotten'}`
          return (
            <li key={r.source} className="tp-score" data-source={r.source} data-fresh={fresh} aria-label={label} title={label}>
              <Mark source={r.source} fresh={fresh} /><b>{value}%</b>
            </li>
          )
        }
        if (r.source === 'imdb') return (
          <li key={r.source} className="tp-score" data-source="imdb" aria-label={`IMDb ${value} out of 10`} title={`IMDb ${value} out of 10`}>
            <span className="tp-score-box tp-score-imdb" aria-hidden="true">IMDb</span><b>{value}</b>
          </li>
        )
        if (r.source === 'tmdb') return (
          <li key={r.source} className="tp-score" data-source="tmdb" aria-label={`TMDB ${value} out of 10`} title={`TMDB ${value} out of 10`}>
            <span className="tp-score-box tp-score-tmdb" aria-hidden="true">TMDB</span><b>{value}</b>
          </li>
        )
        return (
          <li key={r.source} className="tp-score" data-source="metacritic" aria-label={`Metacritic ${value} out of 100`} title={`Metacritic ${value} out of 100`}>
            <b className="tp-score-meta" data-band={metaBand(r.value)}>{value}</b>
          </li>
        )
      })}
    </ul>
  )
}

/** The picture of the copy that plays, in one chip's words: "4K Dolby Vision", "1080p HDR10", "720p". */
const VIDEO_CODEC: Record<string, string> = { hevc: 'HEVC', h264: 'H.264', av1: 'AV1', vp9: 'VP9', mpeg2video: 'MPEG-2', vc1: 'VC-1' }

/**
 * The picture, as "4K Dolby Vision (HEVC Main 10)": resolution and range, then the codec and its profile when
 * the hub knows them (video_codec and video_profile arrive with the next hub; optional until then).
 */
export function videoChip(q: (MediaQuality & { video_codec?: string | null; video_profile?: string | null }) | null | undefined, fallback?: string | null): string | null {
  const res = q?.resolution ? RESOLUTION[q.resolution]?.[0] : null
  const range = q?.dynamic_range ? RANGE[q.dynamic_range] : null
  const text = [res, range].filter(Boolean).join(' ') || fallback || ''
  const codec = q?.video_codec ? [VIDEO_CODEC[q.video_codec] ?? q.video_codec.toUpperCase(), q.video_profile].filter(Boolean).join(' ') : ''
  return [text, codec && (text ? `(${codec})` : codec)].filter(Boolean).join(' ') || null
}

/**
 * The subtitles, as "English (SRT)" for a forced or single track, "3 subtitles" for more, "No subtitles"
 * for none; null while the hub does not list them (media_quality.subtitles, next hub).
 */
export function subtitleChip(subs: { language: string; codec?: string; forced: boolean }[] | null | undefined, languageName: (code: string) => string): string | null {
  if (!subs) return null
  if (!subs.length) return 'No subtitles'
  const one = subs.find((s) => s.forced) ?? (subs.length === 1 ? subs[0] : undefined)
  if (!one) return `${subs.length} subtitles`
  const lang = one.language === 'und' ? 'Unknown' : languageName(one.language)
  return `${lang}${one.codec ? ` (${one.codec.toUpperCase()})` : ''}${one.forced ? ' forced' : ''}`
}

const CODEC_SHORT: Record<string, string> = { ac3: 'AC3', eac3: 'EAC3', aac: 'AAC', dts: 'DCA', truehd: 'TrueHD', flac: 'FLAC', opus: 'Opus', mp3: 'MP3', mp2: 'MP2', vorbis: 'Vorbis' }

/** The sound that plays, as "English (DCA 7.1)": the track's language, then its codec and layout. */
export function audioChip(track: { language?: string; codec?: string | null; channels?: number | null } | undefined, languageName: (code: string) => string, q?: MediaQuality | null): string | null {
  if (track) {
    const lang = !track.language || track.language === 'und' ? 'Unknown' : languageName(track.language)
    const codec = track.codec ? CODEC_SHORT[track.codec] ?? track.codec.toUpperCase() : null
    const layout = track.channels ? LAYOUT[track.channels] ?? (track.channels === 2 ? 'Stereo' : track.channels === 1 ? 'Mono' : `${track.channels}ch`) : null
    const inner = [codec, layout].filter(Boolean).join(' ')
    return inner ? `${lang} (${inner})` : lang
  }
  if (q?.atmos) return 'Dolby Atmos'
  if (q?.audio_channels && LAYOUT[q.audio_channels]) return `${LAYOUT[q.audio_channels]} surround`
  return null
}
