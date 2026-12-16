import { compileSQL } from './expression.js'
import { checkMetric } from './schema.js'
import { emptyDates, isDate } from './dates.js'
import { emptyFilter } from './model.js'

const token = /\$\{([^{}]+)\}/g
export const codes = (m) => [...new Set(Array.from((m?.derived || '').matchAll(token), (x) => x[1]))]
const latest = (r) => r.versions.at(-1)

export function impacts(records, code) {
  const found = []
  const queue = [{ code, path: [code] }]
  const seen = new Set([code])
  for (const parent of queue) {
    for (const r of records) {
      for (const m of [r.live && latest(r), r.draft]) {
        if (!m || !codes(m).includes(parent.code)) continue
        const draft = m === r.draft
        if (found.some((x) => x.m === m)) continue
        const path = [...parent.path, m.code]
        found.push({ m, path, draft, version: r.versions.length })
        if (!draft && !seen.has(m.code)) {
          seen.add(m.code)
          queue.push({ code: m.code, path })
        }
      }
    }
  }
  return found
}

export function plan(records, root) {
  const live = new Map(records.filter((r) => r.live).map((r) => [latest(r).code, r]))
  const visiting = new Set(),
    nodes = new Map(),
    leaves = [],
    versions = []
  function visit(m) {
    if (visiting.has(m.code)) throw Error('循环引用：' + [...visiting, m.code].join(' → '))
    if (nodes.has(m.code)) return nodes.get(m.code)
    visiting.add(m.code)
    let node
    if (m.derived == null) {
      const id = 'v' + leaves.length
      leaves.push(m)
      node = { sql: id, value: (row) => row[id] }
    } else {
      const refs = codes(m)
      if (!refs.length) throw Error('请插入已发布指标，例如 ${RES_PAPERS}')
      const inputs = refs.map((code) => {
        if (visiting.has(code)) throw Error('循环引用：' + [...visiting, code].join(' → '))
        const r = live.get(code)
        if (!r) throw Error('指标未发布或已下线：' + code)
        if (!nodes.has(code)) versions.push({ code, name: latest(r).name, version: r.versions.length })
        return visit(latest(r))
      })
      const expr = m.derived.replace(token, (_, code) => 'SUM(x' + refs.indexOf(code) + ')')
      if (/[^0-9.()+*/\s,-]/.test(m.derived.replace(token, '0').replace(/\b(NULLIF|ROUND|COALESCE)\b/gi, '')))
        throw Error('仅支持指标引用、四则运算、ROUND、NULLIF 和 COALESCE')
      const fn = compileSQL(
        expr,
        true,
        refs.map((_, i) => ({ id: 'x' + i, type: 'DECIMAL', calc: true }))
      )
      const sql = '(' + m.derived.replace(token, (_, code) => inputs[refs.indexOf(code)].sql) + ')'
      if (sql.length > 16000) throw Error('公式展开过长，请简化引用')
      node = {
        sql,
        value(row) {
          const values = Object.fromEntries(inputs.map((input, i) => ['x' + i, input.value(row)]))
          return fn.get([values])
        },
      }
    }
    visiting.delete(m.code)
    nodes.set(m.code, node)
    return node
  }
  const output = visit(root)
  const cross = new Set(leaves.map((m) => m.dataset)).size > 1
  const allowed =
    cross || leaves.some((m) => m.mode === 2)
      ? []
      : leaves[0].allowed.filter((id) => leaves.every((m) => m.allowed.includes(id)))
  return { output, leaves, versions, allowed, cross }
}

export function calculate(records, root, scenario, groups = [], dates = emptyDates()) {
  const { output, leaves, versions, allowed } = plan(records, root)
  if (groups.some((id) => !allowed.includes(id))) throw Error('所选字段不可用于分组')
  const rows = new Map(),
    queries = [],
    values = []
  for (const [i, m] of leaves.entries()) {
    const ds = m.snapshot
    const part = { ...dates, partitionOverride: dates.parts?.[m.code] }
    const result = checkMetric(
      m,
      ds,
      scenario(ds),
      groups,
      dates.filters?.[m.code] || emptyFilter(),
      part,
      true
    )
    if (m.mode === 2 && result.results.length > 1) throw Error(m.name + ' 返回多行，无法确定总值')
    const id = 'v' + i
    const inner = result.sql.replace(/\nLIMIT 1000$/, '')
    const keys = groups.map(
      (k, j) => (isDate(ds.fields.find((f) => f.id === k)) ? k + '_period' : k) + ' AS k' + j
    )
    queries.push(
      'q' +
        i +
        ' AS (SELECT ' +
        [...keys, 'metric_value AS ' + id].join(', ') +
        ' FROM (\n' +
        inner +
        '\n) src' +
        i +
        ')'
    )
    values.push(result.results[0]?.at(-1) ?? 'NULL')
    for (const row of result.results) {
      const labels = row.slice(0, groups.length)
      const key = JSON.stringify(labels)
      if (!rows.has(key)) rows.set(key, { labels, data: {} })
      rows.get(key).data[id] = row.at(-1)
    }
  }
  const keys = groups.map((_, i) => 'k' + i)
  const join = keys.length ? ' FULL OUTER JOIN ' : ' CROSS JOIN '
  const from = queries
    .map((_, i) => 'q' + i + (i && keys.length ? ' USING (' + keys.join(', ') + ')' : ''))
    .join(join)
  const sql =
    'WITH ' +
    queries.join(',\n') +
    '\nSELECT ' +
    [...keys, output.sql + ' AS metric_value'].join(', ') +
    '\nFROM ' +
    from +
    '\nLIMIT 1000'
  const results = Array.from(rows.values(), ({ labels, data }) => {
    const value = output.value(data)
    if (value != null && !Number.isFinite(value)) throw Error('计算结果超出范围')
    return [...labels, value == null ? 'NULL' : value.toFixed(root.digits)]
  })
  return { sql, labels: groups, results, values, versions }
}

// Add examples once, including to profiles saved by the earlier demo.
export function withExamples(db) {
  if (db.hasDerivedExamples) return db
  db.hasDerivedExamples = true
  const examples = [
    ['RES_PER_AUTHOR', '发表教师人均论文篇数', 'RES_AUTHORS'],
    ['RES_PER_TEACHER', '专任教师人均论文篇数', 'HR_TEACHERS'],
  ]
  for (const [code, name, denominator] of examples) {
    const metrics = db.metrics
    if (metrics.some((r) => [latest(r), r.draft].some((m) => m && (m.code === code || m.name === name))))
      continue
    const base = latest(metrics.find((r) => r.live && latest(r).code === 'RES_PAPERS') || { versions: [] })
    if (!base || !metrics.some((r) => r.live && latest(r).code === denominator)) continue
    const m = {
      code,
      name,
      domain: base.domain,
      dept: base.dept,
      owner: base.owner,
      tech: base.tech,
      unit: '篇/人',
      digits: 2,
      definition: name + '，按已发表论文总数与对应教师人数计算。',
      derived: '${RES_PAPERS} / NULLIF(${' + denominator + '}, 0)',
      mode: 0,
      dataset: null,
      allowed: [],
      fixed: emptyFilter(),
      date: base.date,
      note: '演示样例',
    }
    if (
      base.mode === 2 ||
      metrics.find((r) => r.live && latest(r).code === denominator).versions.at(-1).mode === 2
    )
      continue
    const result = calculate(metrics, m, () => 'original')
    m.dependencies = result.versions
    m.publishedSQL = result.sql
    metrics.push({ live: true, versions: [m], draft: null })
  }
  return db
}
