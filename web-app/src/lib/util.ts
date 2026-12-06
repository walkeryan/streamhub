import { useEffect, useState } from 'react'

export const cn = (...a: Array<string | false | null | undefined>) => a.filter(Boolean).join(' ')

export function useNow(intervalMs: number | null = 30_000): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    if (intervalMs === null) return
    const id = window.setInterval(() => setNow(Date.now()), intervalMs)
    return () => window.clearInterval(id)
  }, [intervalMs])
  return now
}

export function useDebounced<T>(value: T, ms: number): T {
  const [v, setV] = useState(value)
  useEffect(() => {
    const id = window.setTimeout(() => setV(value), ms)
    return () => window.clearTimeout(id)
  }, [value, ms])
  return v
}

export const reducedMotion = (): boolean =>
  typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches

// One formatter for the visit: toLocaleTimeString builds a new one per call, which the guide makes thousands of.
let timeFormat: Intl.DateTimeFormat | null = null
export function fmtTime(iso: string | number | Date): string {
  timeFormat ??= new Intl.DateTimeFormat([], { hour: 'numeric', minute: '2-digit' })
  return timeFormat.format(new Date(iso))
}

export function fmtDuration(totalSec: number): string {
  const s = Math.max(0, Math.floor(totalSec))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = s % 60
  const mm = h ? String(m).padStart(2, '0') : String(m)
  return `${h ? `${h}:` : ''}${mm}:${String(sec).padStart(2, '0')}`
}

export function progressOf(start: string, stop: string, now: number): number {
  const a = Date.parse(start)
  const b = Date.parse(stop)
  if (!(b > a)) return 0
  return Math.min(100, Math.max(0, ((now - a) / (b - a)) * 100))
}

export function hueOf(text: string): number {
  let h = 0
  for (let i = 0; i < text.length; i++) h = (h * 31 + text.charCodeAt(i)) % 360
  return h
}

export function safeJson<T>(raw: string | null, fallback: T): T {
  if (!raw) return fallback
  try {
    return JSON.parse(raw) as T
  } catch {
    return fallback
  }
}

export function lsGet(key: string): string | null {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}
export function lsSet(key: string, value: string | null): void {
  try {
    if (value === null) localStorage.removeItem(key)
    else localStorage.setItem(key, value)
  } catch {
    /* storage unavailable */
  }
}

export const LANG_NAMES: Record<string, string> = {
  eng: 'English', spa: 'Spanish', fra: 'French', deu: 'German', ita: 'Italian', por: 'Portuguese',
  hin: 'Hindi', ara: 'Arabic', rus: 'Russian', zho: 'Chinese', jpn: 'Japanese', kor: 'Korean', tur: 'Turkish', und: 'Unknown',
}

/** ISO 639-2 "bibliographic" codes some files carry, mapped to the terminology code a browser knows. */
const LANG_ALIASES: Record<string, string> = {
  cze: 'ces', ger: 'deu', fre: 'fra', chi: 'zho', dut: 'nld', gre: 'ell', rum: 'ron', per: 'fas', slo: 'slk', ice: 'isl',
  mac: 'mkd', may: 'msa', arm: 'hye', baq: 'eus', geo: 'kat', alb: 'sqi', bur: 'mya', tib: 'bod', wel: 'cym',
}
let languageNames: Intl.DisplayNames | null | undefined

/**
 * A language code as a name a viewer recognises ("ces" is Czech). The short table above covers
 * the common ones; the rest come from the browser, and a code nothing knows is shown as it is.
 */
export function languageName(code: string): string {
  const key = code.toLowerCase()
  const known = LANG_NAMES[key] ?? LANG_NAMES[LANG_ALIASES[key] ?? '']
  if (known) return known
  if (languageNames === undefined) {
    try { languageNames = new Intl.DisplayNames(['en'], { type: 'language', fallback: 'none' }) } catch { languageNames = null }
  }
  try { return languageNames?.of(LANG_ALIASES[key] ?? key) ?? code.toUpperCase() } catch { return code.toUpperCase() }
}
