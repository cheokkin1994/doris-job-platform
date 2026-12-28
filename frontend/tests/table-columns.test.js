import { test } from 'node:test'
import assert from 'node:assert/strict'
import { editableColumn, fieldChanges } from '../src/components/tableColumns.js'

test('only edited fields appear in a mixed change preview', () => {
  const base = { type: 'int(11)', nullable: 'YES', defaultValue: '', comment: '' }
  const a = editableColumn({ ...base, name: 'papers' })
  const b = editableColumn({ ...base, name: 'obsolete' })
  assert.deepEqual(fieldChanges([a, b]), [])
  a.type = 'BIGINT'
  b.deleted = true
  const c = { name: 'amount', type: 'decimal(18,2)', nullable: false, defaultValue: '0', inserted: true }
  assert.deepEqual(
    fieldChanges([a, b, c]).map((c) => c.clause),
    [
      'MODIFY COLUMN `papers` BIGINT NULL',
      'DROP COLUMN `obsolete`',
      "ADD COLUMN `amount` DECIMAL(18,2) NOT NULL DEFAULT '0' AFTER `papers`",
    ]
  )
})

test('complex value columns retain their aggregation when edited', async () => {
  const { syncAggregation, valueOnly } = await import('../src/components/tableColumns.js')
  const field = { type: 'bitmap', agg: 'SUM' }
  for (const [type,agg] of [['bitmap','BITMAP_UNION'],['HLL','HLL_UNION'],['JSON','REPLACE'],['ARRAY<INT>','REPLACE']]) {
    field.type = type
    syncAggregation(field)
    assert.equal(field.agg, agg)
    assert.equal(valueOnly(type), true)
    const edited = editableColumn({name:'v',type,extra:agg,defaultValue:'',comment:''})
    edited.comment = '统计'
    assert.match(fieldChanges([edited])[0].clause, new RegExp(agg))
  }
})
