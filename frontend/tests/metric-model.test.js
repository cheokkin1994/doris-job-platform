import test from 'node:test'
import assert from 'node:assert/strict'
import { seed, evaluate, emptyFilter, query } from '../src/metrics/model.js'

test('unselected dimensions give a single aggregate but keep direct values separate', () => {
  const { sets, metrics } = seed()
  const [ratio, papers, authors, teachers, funds, graduation] = metrics.map((r) => r.versions[0])
  for (const [m, expected] of [
    [ratio, '37.26'],
    [papers, '212'],
    [authors, '6'],
    [teachers, '201'],
    [funds, '43283.58'],
  ]) {
    const result = evaluate(m, m.snapshot)
    assert.deepEqual(result.results, [[expected]])
    assert.doesNotMatch(result.sql, /GROUP BY/)
  }
  assert.deepEqual(
    evaluate(graduation, sets[2]).results.map((row) => row.at(-1)),
    ['95.00', '97.00', '94.00']
  )
  assert.equal(evaluate(papers, sets[0], ['publish_year']).results.length, 2)
})

test('combines local filters, checks field permissions and preserves published snapshot', () => {
  const { sets, metrics } = seed()
  const metric = metrics[0].versions[0]
  const filter = {
    ...emptyFilter(),
    manual: true,
    sql: "publish_year = 2025 AND (campus LIKE '主%' OR faculty = '医学院')",
  }
  assert.deepEqual(
    evaluate(metric, sets[0], ['faculty'], filter).results.map((row) => row[1]),
    ['37.21', '32.43', '44.83']
  )
  assert.doesNotMatch(query(metric, sets[0]).sql, /publish_year/)
  sets[0].fields.find((f) => f.id === 'campus').filter = false
  assert.throws(() => evaluate(metric, sets[0], [], filter), /campus/)
  assert.equal(evaluate(metric, metric.snapshot, [], filter).results.length, 1)
  metric.expr = 'SUM(papers) / NULLIF(SUM(papers) - SUM(papers),0)'
  assert.deepEqual(evaluate(metric, sets[0]).results, [['NULL']])
  metric.expr = 'SUM(papers); SELECT 1'
  assert.throws(() => evaluate(metric, sets[0]), /单一表达式/)
})

test('date boundaries, independent date dimensions and calendar weeks', () => {
  const m = seed().metrics[1].versions[0]
  const dates = { grains: { create_time: '周' } }
  const rule = { id: 'create_time', op: 'BETWEEN', value: '2025-12-31', end: '2025-12-31' }
  const filter = { ...emptyFilter(), rules: [rule] }
  const run = (keys = []) => evaluate(m, m.snapshot, keys, filter, dates)
  assert.deepEqual(run().results, [['26']])
  assert.match(run().sql, /create_time < '2026-01-01'/)
  assert.deepEqual(run(['create_time']).results, [['2025-12-29', '26']])
  rule.value = '2026-01-01'
  assert.throws(() => run(), /开始日期/)
  rule.value = '2025-01-01'
  rule.id = 'accept_date'
  dates.grains.publish_date = '季'
  assert.deepEqual(run(['publish_date']).results, [
    ['2025-04-01', '27'],
    ['2025-07-01', '26'],
    ['2025-10-01', '26'],
  ])
  rule.id = 'unknown'
  assert.throws(() => run(), /筛选字段/)
})

import { compare, health, verify, checkMetric } from '../src/metrics/schema.js'

test('source checks respect the configured partition and detect schema drift', () => {
  const { sets, metrics } = seed()
  const ds = sets[0]
  assert.equal(health(ds, 'original', metrics), '正常')
  assert.throws(() => verify(ds, 'partition'), /分区字段/)
  assert.throws(() => verify(ds, 'missing'), /找不到/)
  assert.throws(() => verify(ds, 'denied'), /读取权限/)
  assert.throws(() => verify({ ...ds, partitionColumn: 'faculty' }, 'original'), /分区字段/)
  assert.equal(verify({ ...ds, partitionColumn: '' }, 'original').selected.length, 0)
  assert.equal(health(ds, 'extended', metrics), '结构有变更')
  const next = { ...ds, fields: compare(ds, 'extended', metrics).merged }
  assert.equal(health(next, 'extended', metrics), '正常')
  assert.equal(health(next, 'broken', metrics), '字段异常')
  assert.throws(() => checkMetric(metrics[0].versions[0], ds, 'broken'), /来源字段/)
  assert.deepEqual(checkMetric(metrics[0].versions[0], ds, 'extended').results, [['37.26']])
})

import { withExamples, calculate, plan, impacts } from '../src/metrics/derived.js'

test('derived totals, shared fields, transitive references and cycle rejection', () => {
  const { metrics } = withExamples(seed())
  const same = metrics.at(-2).versions[0]
  const cross = metrics.at(-1).versions[0]
  const scenario = () => 'original'
  assert.equal(calculate(metrics, same, scenario, ['faculty']).results.length, 3)
  assert.deepEqual(calculate(metrics, cross, scenario).results, [['1.05']])
  assert.throws(() => calculate(metrics, cross, scenario, ['faculty']), /分组/)
  assert.throws(() => plan(metrics, { ...same, derived: '${RES_PER_AUTHOR}' }), /循环/)
  assert.throws(() => plan(metrics, { ...same, derived: '${MISSING}' }), /未发布/)
  const nested = { ...same, code: 'TEST', derived: '${RES_PER_TEACHER} * 100' }
  metrics.push({ live: true, versions: [nested] })
  assert.equal(impacts(metrics, 'HR_TEACHERS').at(-1).path.length, 3)
  assert.deepEqual(calculate(metrics, nested, scenario).results, [['105.47']])
  assert.throws(() => plan(metrics, { ...cross, derived: '${TEST}' }), /循环/)
})

test('restricted trial fields apply to manual SQL without changing the fixed predicate', () => {
  const m = seed().metrics[1].versions[0]
  m.filterFields = ['faculty']
  assert.deepEqual(evaluate(m, m.snapshot).results, [['212']])
  assert.throws(() => evaluate(m, m.snapshot, [], { manual: true, sql: "campus = '主校区'" }), /campus/)
})

test('rolling partitions follow Shanghai midnight and clamp the previous month', async () => {
  const { resolvePartitionRule } = await import('../src/metrics/dates.js')
  const resolve = partition => resolvePartitionRule({ partition }, new Date('2024-03-30T16:00:00Z'))
  assert.equal(resolve('今天').start, '2024-03-31')
  assert.equal(resolve('昨天').start, '2024-03-30')
  assert.equal(resolve('近7天').start, '2024-03-25')
  assert.equal(resolve('近30天').start, '2024-03-02')
  assert.equal(resolve('最近一个月').start, '2024-03-01')
})

test('shared trial partition uses each source column and ignores unpartitioned sources', async () => {
  const { trialPartitions } = await import('../src/metrics/dates.js')
  const leaves = ['dt', 'batch_day', null].map((column, id) => ({ id, config: { partition: { column } } }))
  const shared = { mode: 'LATEST', start: '2026-06-29' }
  const separate = { 1: { mode: 'DAY', start: '2026-06-30' } }
  assert.deepEqual(trialPartitions(leaves, 'shared', shared, separate), {
    0: { column: 'dt', mode: 'LATEST', start: null, end: null },
    1: { column: 'batch_day', mode: 'LATEST', start: null, end: null },
  })
  assert.deepEqual(trialPartitions(leaves, 'inherit', shared, separate), {})
  assert.deepEqual(trialPartitions(leaves, 'individual', shared, separate), {
    1: { column: 'batch_day', mode: 'DAY', start: '2026-06-30', end: null },
  })
  assert.throws(() => trialPartitions(leaves, 'shared', { mode: 'RANGE' }, separate), /分区范围/)
})
