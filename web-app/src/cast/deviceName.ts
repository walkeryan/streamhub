/** What kind of device a receiver is: the sender's icon, and the hub's `kind` (cast/targets). */
export type DeviceKind = 'tv' | 'xbox' | 'phone' | 'tablet' | 'desktop' | 'browser'

export interface DeviceGuess { kind: DeviceKind; name: string }

const possessive = (name: string) => (/s$/i.test(name) ? `${name}'` : `${name}'s`)

/**
 * A name and kind for this browser from its user agent: "Xbox", "Ryan's iPhone", "Ryan's Android tablet",
 * "Chrome on Windows". Phones and tablets carry the profile's name, since a household has several of them;
 * a console or a computer is named for what it is. The viewer can rename it (cast/ReceiveSettings).
 */
export function guessDevice(ua: string, profileName?: string | null, touchPoints = 0): DeviceGuess {
  const who = profileName?.trim()
  const mine = (thing: string) => (who ? `${possessive(who)} ${thing}` : thing)
  if (/Xbox/i.test(ua)) return { kind: 'xbox', name: 'Xbox' }
  if (/PlayStation/i.test(ua)) return { kind: 'tv', name: 'PlayStation' }
  if (/SMART-TV|SmartTV|Tizen|Web0S|webOS|BRAVIA|AFT[A-Z]|CrKey|GoogleTV|Android TV/i.test(ua)) return { kind: 'tv', name: 'TV browser' }
  if (/iPhone|iPod/.test(ua)) return { kind: 'phone', name: mine('iPhone') }
  // iPadOS asks for desktop sites and reports a Mac; only a Mac with a touch screen is an iPad.
  if (/iPad/.test(ua) || (/Macintosh/.test(ua) && touchPoints > 1)) return { kind: 'tablet', name: mine('iPad') }
  if (/Android/.test(ua)) return /Mobile/.test(ua) ? { kind: 'phone', name: mine('Android phone') } : { kind: 'tablet', name: mine('Android tablet') }
  const browser = /Edg\//.test(ua) ? 'Edge' : /OPR\//.test(ua) ? 'Opera' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser'
  const os = /Windows/.test(ua) ? 'Windows' : /Macintosh|Mac OS X/.test(ua) ? 'Mac' : /CrOS/.test(ua) ? 'Chromebook' : /Linux/.test(ua) ? 'Linux' : null
  return { kind: os ? 'desktop' : 'browser', name: os ? `${browser} on ${os}` : browser }
}

export const deviceKindLabel: Record<DeviceKind, string> = { tv: 'TV', xbox: 'Xbox', phone: 'Phone', tablet: 'Tablet', desktop: 'Computer', browser: 'Browser' }
