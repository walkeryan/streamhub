import { test } from 'node:test'
import assert from 'node:assert/strict'
import { CARRY_ON_PROGRESS_MS, RETRY_AFTER_MS, castEnd } from '../src/cast/castEnd.ts'

// A 90-minute film as a converted stream that began 10 minutes in, and the same film as a plain file.
const converted = { live: false, startMs: 600_000, durationMs: 5_400_000 }
const file = { live: false, startMs: null, durationMs: 5_400_000 }
const live = { live: true, startMs: null, durationMs: null }
const long = 10 * RETRY_AFTER_MS

test('a converted stream that ends well short of the film carries on from there', () => {
  // The film was left paused long enough to give its source back: the server closed the playlist at 40 minutes.
  assert.equal(castEnd(converted, 'FINISHED', 2_400_000, null, long), 'carry-on')
  // Carried on before, and has played on since: carried on again.
  assert.equal(castEnd(converted, 'FINISHED', 3_000_000, 2_400_000, long), 'carry-on')
})

test('a carried-on stream that ends again without playing on is given up, not marked watched', () => {
  assert.equal(castEnd(converted, 'FINISHED', 2_400_000 + CARRY_ON_PROGRESS_MS, 2_400_000, long), 'failed')
})

test('a stream that reaches the film\'s end is finished', () => {
  assert.equal(castEnd(converted, 'FINISHED', 5_390_000, null, long), 'finished')
  assert.equal(castEnd(converted, 'FINISHED', 5_380_000, 5_000_000, long), 'finished')
  assert.equal(castEnd(file, 'FINISHED', 1_000, null, long), 'finished')
  // Stopped in its last seconds still counts as watched.
  assert.equal(castEnd(file, 'CANCELLED', 5_397_000, null, long), 'finished')
  // Without a length the device saying so is all there is.
  assert.equal(castEnd({ ...converted, durationMs: null }, 'FINISHED', 2_400_000, null, long), 'finished')
})

test('a stream stopped on the device or from here is stopped where it was', () => {
  assert.equal(castEnd(converted, 'CANCELLED', 2_400_000, null, long), 'stopped')
  assert.equal(castEnd(file, 'INTERRUPTED', 1_000_000, null, long), 'stopped')
  assert.equal(castEnd(file, null, 1_000_000, null, long), 'stopped')
  assert.equal(castEnd(live, 'CANCELLED', 0, null, long), 'stopped')
})

test('an error is asked for again once a minute at most', () => {
  assert.equal(castEnd(converted, 'ERROR', 2_400_000, null, long), 'retry')
  assert.equal(castEnd(live, 'ERROR', 0, null, RETRY_AFTER_MS + 1), 'retry')
  assert.equal(castEnd(converted, 'ERROR', 2_400_000, null, 5_000), 'failed')
  // An error near the end is still an error, not the end.
  assert.equal(castEnd(file, 'ERROR', 5_398_000, null, 5_000), 'failed')
})
