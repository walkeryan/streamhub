import { TabPanels } from '../components/ui'
import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router'
import { useDeleteRecording, useDeleteRecordingRule, usePatchRecordingRule, useRecordingRules, useRecordings } from '../api/hooks'
import { captureTime, DvrReview } from '../recordings/DvrPlan'
import { automaticPadding, RulePadding } from '../recordings/RulePadding'
import type { Recording, RecordingRule } from '../api/types'
import { Button, Chip, Empty, ErrorState, GlassIconButton, Icon, Modal, OverflowMenu, PageHeader, SectionHeader, Skeleton } from '../ds'
import { FocusGroup, FocusableInput } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { useHistoryState } from '../nav/historyState'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { RecordingBadge } from '../recordings/RecordingBadge'
import { useCan } from '../api/me'
import { RULE_KIND_LABEL, episodeLabel, recordingSize, sidesLabel } from '../lib/recordings'
import { useUi } from '../store/ui'

type Tab = 'upcoming' | 'recorded' | 'rules'
const TABS: Array<{ id: Tab; label: string }> = [{ id: 'upcoming', label: 'Upcoming' }, { id: 'recorded', label: 'Recorded' }, { id: 'rules', label: 'Rules' }]
const KEEP = [null, 3, 5, 10, 20]

const day = (iso: string) => {
  const d = new Date(iso), today = new Date()
  const days = Math.round((new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime() - new Date(today.getFullYear(), today.getMonth(), today.getDate()).getTime()) / 86_400_000)
  return days === 0 ? 'Today' : days === 1 ? 'Tomorrow' : days === -1 ? 'Yesterday' : d.toLocaleDateString([], { weekday: 'short', month: 'short', day: 'numeric' })
}
const when = (r: Recording) => `${day(r.starts_at)} · ${captureTime(r.starts_at, r.ends_at)}`

export function Recordings() {
  const [sp] = useSearchParams()
  // ?tab= opens on a tab; changing tabs stays on this history entry, so Back and focus memory are undisturbed.
  const [tab, setTab] = useHistoryState<Tab>('rec:tab', TABS.find((t) => t.id === sp.get('tab'))?.id ?? 'upcoming')
  const allowed = useCan('recordings')
  const isAdmin = useCan('settings.admin')
  // An administrator without recordings.view still asks: the answer may be that recording is not set up.
  const list = useRecordings(allowed || isAdmin)
  const rules = useRecordingRules(allowed && !!list.data?.enabled)
  const remove = useDeleteRecording()
  const patchRule = usePatchRecordingRule()
  const removeRule = useDeleteRecordingRule()
  const toast = useUi((s) => s.toast)
  const go = useGo()
  const [deleting, setDeleting] = useState<Recording | null>(null)
  const [deletingRule, setDeletingRule] = useState<RecordingRule | null>(null)
  const [review, setReview] = useState<Recording | null>(null)
  const [editing, setEditing] = useState<RecordingRule | null>(null)
  const [draft, setDraft] = useState({ ...automaticPadding, match: '', new_only: false, keep: null as number | null })
  useRestoreFocus(!(allowed || isAdmin) || !!list.data || !!list.error, list.data?.enabled && allowed ? `rec:tab:${tab}` : 'rec:guide')

  const all = list.data?.recordings ?? []
  const upcoming = all.filter((r) => r.state === 'scheduled' || r.state === 'recording')
  const recorded = all.filter((r) => r.state === 'done' || r.state === 'failed' || r.state === 'missed').reverse()
  const ruleList = rules.data?.rules ?? []
  const mayChange = list.data?.can_schedule !== false
  const shown = tab === 'upcoming' ? upcoming.length : tab === 'recorded' ? recorded.length : ruleList.length
  // A cancelled or deleted row takes the focused button with it: land on the tab instead of nowhere.
  useEffect(() => {
    if (list.data && !document.querySelector('.scrim') && !doesFocusableExist(getCurrentFocusKey())) void setFocus(`rec:tab:${tab}`)
  }, [list.data, rules.data, tab, shown])

  /* ds-request: OverflowMenu could hand focus back to its button before it runs an item. Until it does, an item
     that opens a dialog waits for the menu to close (its list holds focus until then), puts focus on the ⋯, and
     then opens, so the dialog gives focus back to the ⋯ when it closes. */
  const fromMenu = (button: string, open: () => void) => () => { window.setTimeout(() => { void setFocus(button); open() }, 0) }
  const failed = (e: Error) => toast(e.message, 'error')
  const cancel = (r: Recording) => {
    if (remove.isPending) return
    remove.mutate(r.id, { onSuccess: () => toast(r.state === 'recording' ? `Stopped recording ${r.title}.` : `${r.title} will not be recorded.`, 'success'), onError: failed })
  }
  const confirmDelete = () => {
    const r = deleting
    setDeleting(null)
    if (r) remove.mutate(r.id, { onSuccess: () => toast(`Deleted ${r.title}.`, 'success'), onError: failed })
  }
  const toggleRule = (rule: RecordingRule) => {
    if (patchRule.isPending) return
    patchRule.mutate({ id: rule.id, patch: { enabled: !rule.enabled } }, {
      onSuccess: (r) => toast(r.enabled ? `Rule on: matching programmes are being scheduled.` : `Rule off. Its upcoming recordings were removed.`, 'success'), onError: failed,
    })
  }
  const edit = (rule: RecordingRule) => { setDraft({ pad_before_s: rule.pad_before_s ?? null, pad_after_s: rule.pad_after_s ?? null, match: rule.match, new_only: rule.new_only, keep: rule.keep ?? null }); setEditing(rule) }
  const saveRule = () => {
    const rule = editing
    if (!rule || !draft.match.trim() || patchRule.isPending) return
    patchRule.mutate({ id: rule.id, patch: { match: draft.match.trim(), new_only: draft.new_only, keep: draft.keep, pad_before_s: draft.pad_before_s, pad_after_s: draft.pad_after_s } }, { onSuccess: () => { setEditing(null); toast('Rule saved.', 'success') }, onError: failed })
  }
  const nextForRule = list.data?.recordings.find(r => editing && r.rule_id === editing.id && r.state === 'scheduled')
  const confirmDeleteRule = () => {
    const rule = deletingRule
    setDeletingRule(null)
    if (rule) removeRule.mutate(rule.id, { onSuccess: () => toast('Rule deleted.', 'success'), onError: failed })
  }

  const rowsLoading = <div className="lib-list" aria-hidden="true">{Array.from({ length: 3 }, (_, i) => <Skeleton key={i} className="lib-row-skel" />)}</div>
  const barred = <Empty icon="lock" title="Recordings are not available" hint="This profile cannot use recordings. Ask the person who runs this StreamHub." />
  let body
  // The tabs belong in the title line only when there is a list to choose from.
  const tabbed = allowed && !!list.data?.enabled && !list.error
  if (!allowed && !isAdmin) body = barred
  else if (list.data && !list.data.enabled) body = isAdmin ? (
    <div className="ds-panel rec-off" role="status" data-testid="recordings-off">
      <span className="ds-empty-icon" aria-hidden="true"><Icon name="record" /></span>
      <SectionHeader title="Recording is not set up on this server" />
      <p className="muted">Nothing can be recorded until the server has a folder to record into. Set RECORDINGS_DIR to a writable folder on the library disk and restart the server; Record then appears on the guide.</p>
      <FocusGroup className="lib-actions"><Button focusKey="rec:guide" primary icon="guide" onEnter={() => go('/live?view=guide')}>Open the guide</Button></FocusGroup>
    </div>
  ) : <Empty icon="record" title="Recording is not available" hint="Recording has not been set up on this server." />
  else if (!allowed) body = barred
  else if (list.error) body = <ErrorState error={list.error} onRetry={() => void list.refetch()} />
  else if (!list.data) body = rowsLoading
  else body = <>
    {tab === 'upcoming' && (upcoming.length === 0 ? (
      <Empty icon="record" title="Nothing is set to record" hint="Choose a programme on the guide, then Record: that programme, every new episode, or every game of a team.">
        <Button focusKey="rec:guide" primary icon="guide" onEnter={() => go('/live?view=guide')}>Open the guide</Button>
      </Empty>
    ) : (
      <FocusGroup focusKey="rec:list" className="lib-list" preferred={mayChange && upcoming[0] ? `rec:${upcoming[0].id}:cancel` : undefined}>
        {upcoming.map((r) => (
          <div key={r.id} className="ds-panel lib-row rec-row" data-testid="recording-row" data-state={r.state}>
            <span className="rec-mark" data-state={r.state} aria-hidden="true"><Icon name="record" /></span>
            <div className="lib-row-copy">
              <span className="lib-row-line"><span className="lib-row-title">{r.title}</span>{r.guide_review && <span className="badge">Guide changed</span>}{r.replacement_for && <span className="badge">Recovery airing</span>}<RecordingBadge state={r.state} /></span>
              <span className="label">{[r.subtitle, episodeLabel(r), sidesLabel(r.teams), r.channel_name, when(r), r.rule_id ? 'From a rule' : null, r.state === 'scheduled' ? r.error : null].filter(Boolean).join(' · ')}</span>
            </div>
            {mayChange && <div className="lib-row-actions">
              {r.state === 'scheduled' && <Button focusKey={`rec:${r.id}:plan`} onEnter={() => setReview(r)}>{r.guide_review ? 'Review airing' : 'Recording plan'}</Button>}
              <GlassIconButton focusKey={`rec:${r.id}:cancel`} icon="x" label={`${r.state === 'recording' ? 'Stop recording' : 'Cancel'}: ${r.title}`} tip={r.state === 'recording' ? 'Stop recording' : 'Cancel'} onEnter={() => cancel(r)} testId="recording-cancel" />
            </div>}
          </div>
        ))}
      </FocusGroup>
    ))}
    {tab === 'recorded' && (recorded.length === 0 ? <Empty icon="record" title="No recordings yet" hint="Finished recordings are listed here, newest first." /> : (
      <FocusGroup focusKey="rec:list" className="lib-list">
        {recorded.map((r) => (
          <div key={r.id} className="ds-panel lib-row rec-row" data-testid="recording-row" data-state={r.state}>
            <span className="rec-mark" data-state={r.state} aria-hidden="true"><Icon name={r.state === 'done' ? 'play' : 'alert'} /></span>
            <div className="lib-row-copy">
              <span className="lib-row-line"><span className="lib-row-title">{r.title}</span>{r.protected && <span className="badge">Protected</span>}{r.recovered_at && <span className="badge">Full rerun available</span>}{r.state !== 'done' && <RecordingBadge state={r.state} />}</span>
              <span className="label">{[r.subtitle, episodeLabel(r), sidesLabel(r.teams), r.channel_name, when(r), recordingSize(r.size_bytes)].filter(Boolean).join(' · ')}</span>
              {r.state !== 'done' && <span className="muted" data-testid="recording-reason">{r.error ?? (r.state === 'missed' ? 'No connection was free when it started.' : 'The recording did not finish.')}</span>}
              {r.state === 'done' && r.error && <span className="muted" data-testid="recording-note">{r.error}</span>}
            </div>
            <div className="lib-row-actions">
              {(r.has_file ?? r.state === 'done') && <GlassIconButton focusKey={`rec:${r.id}:play`} icon="play" label={`${r.state === 'failed' ? 'Play partial' : 'Play'}: ${r.title}`} tip="Play" onEnter={() => go(`/play/${encodeURIComponent(`rec:${r.id}`)}`)} testId="recording-play" />}
              {/* Deleting is seldom and final: behind ⋯, and it still asks. */}
              {mayChange && <OverflowMenu focusKey={`rec:${r.id}:more`} menuKey={`rec:${r.id}:menu`} title={r.title} label={`More actions: ${r.title}`} testId="recording-more"
                items={[{ key: 'delete', icon: 'trash', label: r.state === 'done' ? 'Delete' : 'Remove', testId: 'recording-delete', onEnter: fromMenu(`rec:${r.id}:more`, () => setDeleting(r)) }, ...(r.has_file ? [{ key: 'manage', icon: 'settings' as const, label: 'Manage recording', onEnter: fromMenu(`rec:${r.id}:more`, () => setReview(r)) }] : [])]} />}
            </div>
          </div>
        ))}
      </FocusGroup>
    ))}
    {tab === 'rules' && (rules.error ? <ErrorState error={rules.error} onRetry={() => void rules.refetch()} /> : !rules.data ? rowsLoading : ruleList.length === 0 ? (
      <Empty icon="record" title="No recording rules" hint="A rule records every new episode of a series, every game of a team, or every programme with a word in its title. Make one from a programme on the guide.">
        <Button focusKey="rec:guide" primary icon="guide" onEnter={() => go('/live?view=guide')}>Open the guide</Button>
      </Empty>
    ) : (
      <FocusGroup focusKey="rec:list" className="lib-list">
        {ruleList.map((rule) => (
          <div key={rule.id} className="ds-panel lib-row rec-row" data-testid="rule-row" data-enabled={rule.enabled}>
            <span className="rec-mark" data-state={rule.enabled ? 'rule' : 'off'} aria-hidden="true"><Icon name="list" /></span>
            <div className="lib-row-copy">
              <span className="lib-row-title">{rule.match}</span>
              <span className="label">{[RULE_KIND_LABEL[rule.kind], rule.channel_name ?? 'Any channel', rule.new_only ? 'New only' : 'Repeats too', rule.keep ? `Keeps the last ${rule.keep}` : 'Keeps all', rule.enabled ? null : 'Off'].filter(Boolean).join(' · ')}</span>
            </div>
            {mayChange && <div className="lib-row-actions">
              <Chip focusKey={`rule:${rule.id}:on`} pressed={rule.enabled} label={`${rule.enabled ? 'On' : 'Off'}: ${rule.match}`} onEnter={() => toggleRule(rule)} testId="rule-toggle">{rule.enabled ? 'On' : 'Off'}</Chip>
              <OverflowMenu focusKey={`rule:${rule.id}:more`} menuKey={`rule:${rule.id}:menu`} title={rule.match} label={`More actions: ${rule.match}`} testId="rule-more" items={[
                { key: 'edit', icon: 'settings', label: 'Edit', testId: 'rule-edit', onEnter: fromMenu(`rule:${rule.id}:more`, () => edit(rule)) },
                { key: 'delete', icon: 'trash', label: 'Delete', testId: 'rule-delete', onEnter: fromMenu(`rule:${rule.id}:more`, () => setDeletingRule(rule)), group: 1 },
              ]} />
            </div>}
          </div>
        ))}
      </FocusGroup>
    ))}
  </>

  return (
    <div className="page-pad lib-page" data-testid="recordings">
      <PageHeader title="Recordings" className="lib-head">
        {tabbed && <FocusGroup focusKey="rec:tabs" className="lib-chips" role="tablist" label="Recordings">
          {TABS.map((t) => <Chip tab key={t.id} focusKey={`rec:tab:${t.id}`} pressed={tab === t.id} onEnter={() => setTab(t.id)} testId={`recordings-tab-${t.id}`}>{t.label}</Chip>)}
        </FocusGroup>}
      </PageHeader>
      {tabbed ? <TabPanels tabs={TABS.map(t => `rec:tab:${t.id}`)} active={`rec:tab:${tab}`}>{body}</TabPanels> : body}
      <Modal open={!!deleting} onClose={() => setDeleting(null)} title={`${deleting?.state === 'done' ? 'Delete' : 'Remove'} ${deleting?.title ?? ''}?`} firstFocusKey="recdel:cancel" testId="recording-delete-confirm">
        <p className="muted">{deleting?.state === 'done' ? 'The recording and its file are deleted from the server. This cannot be undone.' : 'It is taken off this list. Nothing was recorded.'}</p>
        <div className="lib-actions">
          <Button focusKey="recdel:cancel" ghost onEnter={() => setDeleting(null)}>Keep</Button>
          <Button focusKey="recdel:ok" danger icon="trash" onEnter={confirmDelete} testId="recording-delete-go">{deleting?.state === 'done' ? 'Delete recording' : 'Remove'}</Button>
        </div>
      </Modal>
      {review && <DvrReview row={review} onClose={() => setReview(null)} />}
      <Modal open={!!deletingRule} onClose={() => setDeletingRule(null)} title={`Delete the rule for ${deletingRule?.match ?? ''}?`} firstFocusKey="ruledel:cancel" testId="rule-delete-confirm">
        <p className="muted">Deleting a rule also removes the upcoming recordings it scheduled. Recordings that are already finished stay.</p>
        <div className="lib-actions">
          <Button focusKey="ruledel:cancel" ghost onEnter={() => setDeletingRule(null)}>Keep rule</Button>
          <Button focusKey="ruledel:ok" danger icon="trash" onEnter={confirmDeleteRule} testId="rule-delete-go">Delete rule</Button>
        </div>
      </Modal>
      <Modal open={!!editing} onClose={() => setEditing(null)} title={editing ? `${RULE_KIND_LABEL[editing.kind]} rule` : 'Rule'} firstFocusKey="ruleedit:match" testId="rule-edit-dialog">
        <FocusGroup focusKey="ruleedit" className="flex flex-col gap-3">
          <span className="label">{editing?.kind === 'series' ? 'Series title' : editing?.kind === 'team' ? 'Team' : 'Title contains'}</span>
          <FocusableInput focusKey="ruleedit:match" label="Match" maxLength={80} value={draft.match} onChange={(match) => setDraft((d) => ({ ...d, match }))} onSubmit={saveRule} />
          <div className="lib-chips">
            <Chip focusKey="ruleedit:new" pressed={draft.new_only} onEnter={() => setDraft((d) => ({ ...d, new_only: !d.new_only }))}>New only (skip repeats)</Chip>
          </div>
          <RulePadding value={draft} update={v => setDraft(d => ({ ...d, ...v }))}
            example={nextForRule ? { start: nextForRule.starts_at, stop: nextForRule.ends_at, sport: !!nextForRule.is_sport } : undefined} />
          <span className="label">Keep</span>
          <FocusGroup focusKey="ruleedit:keep" className="lib-chips">
            {KEEP.map((n) => <Chip key={n ?? 'all'} focusKey={`ruleedit:keep:${n ?? 'all'}`} pressed={draft.keep === n} onEnter={() => setDraft((d) => ({ ...d, keep: n }))}>{n ? `Last ${n}` : 'All'}</Chip>)}
          </FocusGroup>
          <p className="muted label">Changing what a rule matches removes the upcoming recordings it scheduled and schedules the new matches.</p>
          <div className="lib-actions">
            <Button focusKey="ruleedit:save" primary disabled={!draft.match.trim() || patchRule.isPending} onEnter={saveRule} testId="rule-save">Save</Button>
            <Button focusKey="ruleedit:cancel" ghost onEnter={() => setEditing(null)}>Cancel</Button>
          </div>
        </FocusGroup>
      </Modal>
    </div>
  )
}
