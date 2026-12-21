import { Component, useEffect, useState, type ErrorInfo, type ReactNode } from 'react'
import { copyText } from '../lib/clipboard'
import { isMissingChunk } from '../lib/lazyScreen'
import { FocusGroup } from '../nav/Focusable'
import { setFocus } from '../nav/spatial'
import { Icon } from './Icon'
import { Button } from './ui'

export interface Crash { error: unknown; componentStack?: string }

/**
 * Catches an error thrown while a part of the app draws, so one broken screen does not blank the whole app.
 * `resetKey` starts afresh when it changes (the screen's path: going elsewhere leaves the broken screen behind).
 */
export class ErrorBoundary extends Component<{ children: ReactNode; resetKey?: string; fallback: (crash: Crash, reset: () => void) => ReactNode }, { crash: Crash | null }> {
  state: { crash: Crash | null } = { crash: null }

  static getDerivedStateFromError(error: unknown): { crash: Crash } {
    return { crash: { error } }
  }

  componentDidCatch(error: unknown, info: ErrorInfo): void {
    // React logs the error to the console itself; the component stack is kept for Copy details.
    this.setState({ crash: { error, componentStack: info.componentStack ?? undefined } })
  }

  componentDidUpdate(previous: { resetKey?: string }): void {
    if (this.state.crash && previous.resetKey !== this.props.resetKey) this.setState({ crash: null })
  }

  reset = (): void => { this.setState({ crash: null }) }

  render(): ReactNode {
    return this.state.crash ? this.props.fallback(this.state.crash, this.reset) : this.props.children
  }
}

/** The error, the build and the screen, to paste into a bug report. The path only: a query or an invite can hold a token. */
export function crashDetails({ error, componentStack }: Crash): string {
  const path = window.location.pathname.replace(/^\/(invite|room)\/[^/]+/, '/$1/…')
  // Chrome's stack opens with the name and message; Firefox's and Safari's do not.
  const stack = error instanceof Error ? error.stack ?? '' : ''
  const what = !(error instanceof Error) ? String(error) : stack.startsWith(error.name) ? stack : `${error.name}: ${error.message}\n${stack}`
  return [`StreamHub web ${__BUILD_ID__}`, `Screen: ${path}`, `Browser: ${navigator.userAgent}`, '', what.trim(), componentStack?.trim() ?? '']
    .filter((line, i, all) => line || all[i - 1])
    .join('\n')
    .trim()
}

const explain = (error: unknown) => (isMissingChunk(error)
  ? 'StreamHub was updated while this page was open. Reload the page to get the new version.'
  : 'Something went wrong while showing this screen. Try again, or go back to Home.')

function useCopyDetails(crash: Crash) {
  const [copied, setCopied] = useState<boolean | null>(null)
  return { copied, copy: async () => setCopied(await copyText(crashDetails(crash))) }
}

const copiedNote = (copied: boolean | null) => (copied === null ? null
  : <p className="muted" role="status">{copied ? 'Details copied. Paste them into your bug report.' : 'Copying is blocked here. The details are in the browser console.'}</p>)

/** A screen that failed, inside the app's frame: the navigation stays, the remote can reach the buttons. */
export function ScreenCrash({ crash, onRetry, onHome }: { crash: Crash; onRetry: () => void; onHome: () => void }) {
  const { copied, copy } = useCopyDetails(crash)
  // Focus was on a control of the screen that is gone: the remote starts again on Try again.
  useEffect(() => {
    const id = window.setTimeout(() => void setFocus('crash:retry'), 30)
    return () => window.clearTimeout(id)
  }, [])
  return (
    <div className="page-pad">
      <div className="ds-empty" role="alert" data-testid="screen-crash">
        <span className="ds-empty-icon ds-empty-icon-alert" aria-hidden="true"><Icon name="alert" /></span>
        <h2 className="title-xl">This screen stopped working</h2>
        <p className="muted max-w-prose">{explain(crash.error)}</p>
        <FocusGroup className="ds-empty-actions">
          <Button focusKey="crash:retry" primary icon="refresh" onEnter={isMissingChunk(crash.error) ? () => window.location.reload() : onRetry}>Try again</Button>
          <Button focusKey="crash:home" icon="home" onEnter={onHome}>Go home</Button>
          <Button focusKey="crash:copy" ghost icon="copy" onEnter={() => void copy()}>Copy details</Button>
        </FocusGroup>
        {copiedNote(copied)}
      </div>
    </div>
  )
}

/**
 * The whole app failed: drawn with plain buttons, since the app's own controls and navigation may be what broke.
 * Try again loads the page afresh.
 */
export function AppCrash({ crash }: { crash: Crash }) {
  const { copied, copy } = useCopyDetails(crash)
  return (
    <main className="page-pad">
      <div className="ds-empty" role="alert" data-testid="app-crash">
        <h1 className="title-xl">StreamHub stopped working</h1>
        <p className="muted max-w-prose">{explain(crash.error)}</p>
        <div className="ds-empty-actions">
          {/* The only thing on the screen: a remote's OK needs focus on it. */}
          <button type="button" className="btn btn-primary" autoFocus onClick={() => window.location.reload()}>Try again</button>
          <button type="button" className="btn" onClick={() => window.location.assign('/')}>Go home</button>
          <button type="button" className="btn btn-ghost" onClick={() => void copy()}>Copy details</button>
        </div>
        {copiedNote(copied)}
      </div>
    </main>
  )
}
