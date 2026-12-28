import test from 'node:test'
import assert from 'node:assert/strict'
import { dailyRows, gaps } from '../src/components/partitionDays.js'

const part = (a,b) => ({ PartitionKey:'dt', Range:'[types: [DATEV2]; keys: ['+a+']; ..types: [DATEV2]; keys: ['+b+']; )' })
test('date gaps use physical ranges, including leap day and optional outer bounds', () => {
  const rows = dailyRows([part('2024-03-01','2024-03-02'),part('2024-02-28','2024-02-29')])
  assert.deepEqual(gaps(rows,'2024-02-26','2024-03-02'),['2024-02-26 至 2024-02-27（2 天）','2024-02-29','2024-03-02'])
  assert.deepEqual(gaps(rows,'2024-03-01','2024-03-01'),[])
})
test('skip monthly, composite, unpartitioned and unreadable ranges', () => {
  const row = part('2026-01-01','2026-01-02')
  for (const other of [part('2026-02-01','2026-03-01'),{...row,PartitionKey:'dt,id'},{}, {...row, Range:'MAXVALUE'}])
    assert.equal(dailyRows([row,other]), null)
})
