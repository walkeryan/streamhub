/*
 * A screen fetched as a chunk of its own (App.tsx) is named by a hash of its contents. After the hub is updated,
 * a page still open from the old build asks for chunks the new build no longer has, and the import fails for
 * good: a browser keeps a failed module import and never asks again. Loading the page afresh picks up the new
 * build, so that is done once. Should the chunk still be missing just after, the error is shown (ErrorBoundary).
 */
const RELOADED_AT = 'streamhub:chunk-reload'
/** A reload this recent was ours, for the same missing chunk: not done again, or a broken build would loop. */
const AGAIN_AFTER_MS = 60_000

/** What Chrome, Firefox and Safari say when a module or one of its preloads cannot be fetched. */
const MISSING_CHUNK = /dynamically imported module|module script failed|Unable to preload|error loading dynamically/i

export function isMissingChunk(error: unknown): boolean {
  return error instanceof Error && (MISSING_CHUNK.test(error.message) || error.name === 'ChunkLoadError')
}

function reloadedRecently(): boolean {
  try { return Date.now() - Number(sessionStorage.getItem(RELOADED_AT) ?? 0) < AGAIN_AFTER_MS } catch { return true }
}

/** `import()` of a screen's chunk: a chunk gone since this page loaded reloads the page, once. */
export function loadScreen<T>(load: () => Promise<T>): Promise<T> {
  return load().catch((error: unknown) => {
    if (!isMissingChunk(error) || reloadedRecently()) throw error
    try { sessionStorage.setItem(RELOADED_AT, String(Date.now())) } catch { throw error }
    window.location.reload()
    // The page is going: nothing renders the failure meanwhile.
    return new Promise<T>(() => undefined)
  })
}
