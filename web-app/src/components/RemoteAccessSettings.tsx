import { useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { api, ok, unwrap } from '../api/client'
import { qk, useSettings } from '../api/hooks'
import type { components } from '../api/schema'
import { FocusGroup, FocusableInput } from '../nav/Focusable'
import { useUi } from '../store/ui'
import { GlassPanel } from '../ds/States'
import { SectionHeader } from '../ds/Section'
import { GlassIconButton } from '../ds/GlassIconButton'
import { Button, Chip } from './ui'

type Report = components['schemas']['RemoteAccessReport']
type Check = components['schemas']['RemoteAccessCheck']
type Proxy = 'caddy' | 'nginx' | 'traefik' | 'cloudflare'

const STATUS: Record<Check['status'], { label: string; tone?: 'ok' | 'warn' }> = {
  ok: { label: 'OK', tone: 'ok' },
  warning: { label: 'Check this' },
  problem: { label: 'Problem', tone: 'warn' },
  skipped: { label: 'Not checked' },
}

const PROXIES: Array<[Proxy, string]> = [['caddy', 'Caddy'], ['nginx', 'nginx'], ['traefik', 'Traefik'], ['cloudflare', 'Cloudflare Tunnel']]

/** The host the snippets are written for: the address entered, else a placeholder. */
export function snippetHost(url: string): string {
  try { return new URL(url).hostname || 'streamhub.example.com' } catch { return 'streamhub.example.com' }
}

/**
 * Copy-paste configuration for each proxy, from what README.md documents: forward to port 8787, append the
 * client to X-Forwarded-For, say the scheme in X-Forwarded-Proto, pass WebSocket upgrades, do not buffer.
 */
export function proxySnippet(proxy: Proxy, host: string): { config: string; trust: string; note: string } {
  switch (proxy) {
    case 'caddy': return {
      config: `${host} {\n    reverse_proxy streamhub:8787\n}`,
      trust: 'FORWARDED_ALLOW_IPS=caddy   # the Caddy container\'s name, or the Docker network it is on',
      note: 'Caddy gets the certificate itself, sets X-Forwarded-For and X-Forwarded-Proto and passes WebSockets with nothing more to add.',
    }
    case 'nginx': return {
      config: [
        'server {',
        '    listen 443 ssl;',
        `    server_name ${host};`,
        '    # ssl_certificate and ssl_certificate_key as your setup issues them (SWAG and Certbot do it for you)',
        '',
        '    location / {',
        '        proxy_pass http://streamhub:8787;',
        '        proxy_http_version 1.1;',
        '        proxy_set_header Upgrade $http_upgrade;',
        '        proxy_set_header Connection "upgrade";',
        '        proxy_set_header Host $host;',
        '        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;',
        '        proxy_set_header X-Forwarded-Proto $scheme;',
        '        proxy_buffering off;   # live streams',
        '    }',
        '}',
      ].join('\n'),
      trust: 'FORWARDED_ALLOW_IPS=172.18.0.0/16   # the Docker network nginx is on, or its container name',
      note: 'In Nginx Proxy Manager: turn on Websockets Support, and add proxy_buffering off; under Advanced.',
    }
    case 'traefik': return {
      config: [
        'labels:',
        '  - traefik.enable=true',
        `  - traefik.http.routers.streamhub.rule=Host(\`${host}\`)`,
        '  - traefik.http.routers.streamhub.entrypoints=websecure',
        '  - traefik.http.routers.streamhub.tls.certresolver=letsencrypt',
        '  - traefik.http.services.streamhub.loadbalancer.server.port=8787',
      ].join('\n'),
      trust: 'FORWARDED_ALLOW_IPS=traefik   # or the Docker network Traefik is on',
      note: 'Traefik passes WebSockets and sets X-Forwarded-For and X-Forwarded-Proto by default.',
    }
    case 'cloudflare': return {
      config: [
        '# cloudflared config.yml',
        'tunnel: <your tunnel id>',
        'credentials-file: /etc/cloudflared/<your tunnel id>.json',
        'ingress:',
        `  - hostname: ${host}`,
        '    service: http://streamhub:8787',
        '  - service: http_status:404',
      ].join('\n'),
      trust: 'FORWARDED_ALLOW_IPS=127.0.0.1,cloudflared   # the connector, never the tunnel\'s public address',
      note: 'No port to open on your router. Cloudflare passes WebSockets and the visitor\'s address. Its terms limit serving mostly video through its network, so read them before relying on a tunnel for streaming.',
    }
  }
}

async function copyText(text: string): Promise<boolean> {
  try { await navigator.clipboard.writeText(text); return true } catch { return false }
}

/**
 * Settings, Remote access (administrators): the address the household opens StreamHub at from outside, a check
 * that asks the hub through that address everything a player away from home depends on, and how to set up a proxy.
 */
export function RemoteAccessSettings() {
  const { data } = useSettings()
  const qc = useQueryClient()
  const toast = useUi((s) => s.toast)
  // null = untouched, so the saved address shows until the admin types
  const [typed, setTyped] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [report, setReport] = useState<Report | null>(null)
  const [proxy, setProxy] = useState<Proxy>('caddy')
  const saved = data?.public_url ?? ''
  const shown = typed ?? saved

  const check = async () => {
    setBusy(true)
    try {
      if (typed !== null && typed.trim() !== saved) {
        await ok(api.PATCH('/settings', { body: { public_url: typed.trim() || null } }))
        setTyped(null)
        void qc.invalidateQueries({ queryKey: qk.settings })
      }
      setReport(await unwrap<Report>(api.POST('/settings/remote_access/check')))
    } catch (e) { toast(e instanceof Error ? e.message : 'Could not run the check.', 'error') } finally { setBusy(false) }
  }
  const snippet = proxySnippet(proxy, snippetHost(shown))
  const copy = async () => {
    if (await copyText(`${snippet.config}\n`)) toast('Copied.', 'success')
    else toast('Copying is blocked here. Select the text and copy it.', 'error')
  }
  const problems = report?.checks.filter((c) => c.status === 'problem').length ?? 0

  return (
    <>
      <GlassPanel as="section" className="acct-group" testId="remote-access">
        <SectionHeader title="Remote access" />
        <p className="acct-note">Watch away from home through your own reverse proxy or tunnel: full quality, no relay, nothing to subscribe to. Enter the address you open StreamHub at from outside, then check it. The check runs from this server, through that address and back.</p>
        <FocusGroup focusKey="remote" className="acct-actions">
          <div style={{ width: '24rem', maxWidth: '100%' }}>
            <FocusableInput focusKey="remote:url" label="Public address" inputMode="url" placeholder={report?.detected_url ?? 'https://streamhub.example.com'} value={shown} onChange={setTyped} onSubmit={() => void check()} />
          </div>
          <Button focusKey="remote:check" primary disabled={busy} onEnter={() => void check()} testId="remote-check">{busy ? 'Checking…' : 'Check'}</Button>
          {!shown && report?.detected_url && <Button focusKey="remote:use" onEnter={() => setTyped(report.detected_url ?? '')} testId="remote-use-detected">Use {report.detected_url}</Button>}
        </FocusGroup>
        {busy && <p className="acct-small" role="status">This takes up to half a minute: it times a test download through your proxy.</p>}
        {report && !busy && (
          <div className="acct-list" role="status" data-testid="remote-report">
            <p className="acct-note">{problems ? `${problems} ${problems === 1 ? 'problem' : 'problems'} to fix.` : 'Nothing stands in the way.'}{report.mbps != null ? ` Test download: about ${report.mbps} Mbps, with no cap from StreamHub.` : ''}</p>
            {report.checks.map((c) => (
              <div key={c.id} className="acct-row" data-testid={`remote-${c.id}`} data-status={c.status}>
                <div className="acct-row-main">
                  <span className="acct-row-title"><strong>{c.title}</strong><span className="ds-pill acct-pill" data-tone={STATUS[c.status].tone}>{STATUS[c.status].label}</span></span>
                  <span className="acct-row-meta">{c.summary}</span>
                  {c.fix && c.status !== 'skipped' && <span className="acct-small">{c.status === 'ok' ? '' : 'Fix: '}{c.fix}</span>}
                </div>
              </div>
            ))}
          </div>
        )}
      </GlassPanel>
      <GlassPanel as="section" className="acct-group" testId="remote-snippets">
        <SectionHeader title="Set up a proxy" />
        <p className="acct-note">StreamHub serves port 8787. Whatever sits in front of it has to pass WebSocket upgrades, add the visitor to X-Forwarded-For, say https in X-Forwarded-Proto and not buffer video, and the hub has to be told to trust it with FORWARDED_ALLOW_IPS (never *).</p>
        <FocusGroup focusKey="remote:proxy" className="acct-chips" role="group" label="Proxy">
          {PROXIES.map(([id, name]) => <Chip key={id} focusKey={`remote:proxy:${id}`} pressed={proxy === id} onEnter={() => setProxy(id)} testId={`remote-proxy-${id}`}>{name}</Chip>)}
        </FocusGroup>
        <pre className="remote-snippet" data-testid="remote-snippet"><code>{snippet.config}</code></pre>
        <pre className="remote-snippet"><code>{snippet.trust}</code></pre>
        <p className="acct-small">{snippet.note} Devices on Tailscale need no proxy at all: 100.64.0.0/10 counts as home unless you remove it from home networks.</p>
        <FocusGroup focusKey="remote:copy" className="acct-actions">
          <GlassIconButton focusKey="remote:copy:config" icon="copy" label="Copy configuration" onEnter={() => void copy()} testId="remote-copy" />
        </FocusGroup>
      </GlassPanel>
    </>
  )
}
