import { test } from 'node:test'
import assert from 'node:assert/strict'
import { OWNER_STOPPED, stopMatches, streamRefusal } from '../src/player/sourceBusy.ts'

test('a stop matches the id the player asked for, the id it got, or the edition', () => {
  const stop = { content_ids: ['ch:panel:101', 'tmdb:movie:12'], at: '2026-12-28T18:00:00Z' }
  assert.equal(stopMatches(stop, ['ch:panel:101', null, undefined]), true)
  assert.equal(stopMatches(stop, ['other', 'tmdb:movie:12', null]), true)
  assert.equal(stopMatches(stop, ['other', null, 'tmdb:movie:12']), true)
})

test('a stop for another title, or one that names nothing, is not for this player', () => {
  assert.equal(stopMatches({ content_ids: ['ch:panel:102'] }, ['ch:panel:101', 'ch:panel:10', undefined]), false)
  assert.equal(stopMatches({ content_ids: [] }, ['ch:panel:101']), false)
  assert.equal(stopMatches({}, ['ch:panel:101']), false)
  assert.equal(stopMatches({ content_ids: ['ch:panel:101'] }, [null, undefined, '']), false)
})

test('a stream that answers stream_stopped is refused for good, with the owner-stopped notice', () => {
  assert.deepEqual(streamRefusal({ code: 'stream_stopped', message: 'The owner stopped this stream.' }), { denied: OWNER_STOPPED })
  // Not the pause that players retry, and not a session problem.
  assert.equal(streamRefusal({ code: 'playback_paused' }), null)
})
