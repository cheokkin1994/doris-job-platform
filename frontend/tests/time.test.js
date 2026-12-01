import test from 'node:test'
import assert from 'node:assert/strict'
import { platformTime, timestamp, matchesRange, newestFirst } from '../src/time.js'

test('UTC and Doris local timestamps display the same UTC+8 instant, including next day', () => {
  assert.equal(platformTime('2026-11-27T16:00:05Z'), '2026-11-28 00:00:05')
  assert.equal(platformTime('2026-11-28 00:00:05'), '2026-11-28 00:00:05')
  assert.equal(timestamp('2026-11-28T00:00'), timestamp('2026-11-27T16:00:00Z'))
})
test('minute range includes both endpoint minutes and rejects following minute', () => {
  const start = '2026-11-28T00:00', end = '2026-11-28T00:01'
  assert.equal(matchesRange('2026-11-27T16:01:59.999Z', start, end), true)
  assert.equal(matchesRange('2026-11-28 00:02:00', start, end), false)
  assert.equal(matchesRange('2026-11-27 23:59:59', start, end), false)
  assert.equal(matchesRange('2026-11-28 00:00:00', start, ''), true)
  assert.equal(matchesRange('2026-11-28 00:00:00', end, start), false)
})
test('sort mixed platform and Doris times by real instant, using numeric ID to break ties', () => {
  const rows = [{ id: '2', createdAt: '2026-11-27T16:00:00Z' }, { id: '10', createdAt: '2026-11-28 00:00:00' }, { id: '3', createdAt: '2026-11-28 00:01:00' }]
  assert.deepEqual(newestFirst(rows).map(r => r.id), ['3', '10', '2'])
  assert.equal(rows[0].id, '2')
})
