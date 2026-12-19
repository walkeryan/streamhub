import { create } from 'zustand'
import { z } from 'zod'

// Where the first-run wizard is, once its first step has made the owner and signed them in. The
// server's setup is closed by then, so only this tab knows the rest is still to be walked through;
// a reload goes on from the same step, and another profile never sees it.
const KEY = 'sh.setup.v1'
export const SETUP_STEPS = ['admin', 'sources', 'address', 'tv', 'done'] as const
export type SetupStep = (typeof SETUP_STEPS)[number]
const schema = z.object({ step: z.enum(SETUP_STEPS), profileId: z.string().min(1) })
type Progress = z.infer<typeof schema>

function read(): Progress | null {
  try {
    const parsed = schema.safeParse(JSON.parse(sessionStorage.getItem(KEY) ?? 'null'))
    return parsed.success ? parsed.data : null
  } catch { return null }
}
function write(value: Progress | null) {
  try { if (value === null) sessionStorage.removeItem(KEY); else sessionStorage.setItem(KEY, JSON.stringify(value)) } catch { /* this tab only holds it in memory then */ }
}

export const useSetupProgress = create<{ progress: Progress | null; go: (progress: Progress) => void; finish: () => void }>((set) => ({
  progress: read(),
  go: (progress) => { set({ progress }); write(progress) },
  finish: () => { set({ progress: null }); write(null) },
}))
