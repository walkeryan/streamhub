/** Copies text, also where the page is not a secure context (a hub reached by its address on plain http),
 *  through the old selection copy. False when the browser refused both. */
export async function copyText(text: string): Promise<boolean> {
  try { await navigator.clipboard.writeText(text); return true } catch { /* not a secure context, or refused: fall back */ }
  const area = document.createElement('textarea')
  area.value = text
  area.setAttribute('readonly', '')
  area.style.position = 'fixed'
  area.style.opacity = '0'
  document.body.appendChild(area)
  area.select()
  let done: boolean
  try { done = document.execCommand('copy') } catch { done = false }
  area.remove()
  return done
}
