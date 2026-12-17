import { sources, evaluate, partitionDays } from './model.js'
import { isDate } from './dates.js'

export const scenarios = {
  original: '原始表结构',
  extended: '新增字段与兼容变更',
  broken: '删除字段与不兼容变更',
  denied: '无读取权限',
  missing: '表不存在',
  partition: '分区字段缺失',
}

export function sourceFields(d, scenario = 'original') {
  const table = sources[d.source]
  if (!table || scenario === 'missing') throw Error('找不到来源表 ' + d.source)
  if (scenario === 'denied') throw Error('没有来源表的读取权限')
  const fields = table.fields.map((f) => ({ ...f, comment: f.label }))
  const measure = fields.find((f) => f.type === 'BIGINT' && f.id !== 'publish_year')
  if (scenario === 'extended' || scenario === 'broken') {
    fields.push({ id: 'source_batch', type: 'VARCHAR', label: '导入批次', comment: '导入批次' })
    fields.find((f) => f.id === 'faculty').comment = '归属学院'
    if (measure) measure.type = scenario === 'broken' ? 'VARCHAR' : 'DECIMAL'
  }
  if (scenario === 'partition') return fields.filter((f) => f.id !== 'dt')
  if (scenario === 'broken') return fields.filter((f) => f.id !== 'campus')
  return fields
}

export function verify(d, scenario) {
  const fields = sourceFields(d, scenario)
  if (d.partitionColumn && !isDate(fields.find(f => f.id === d.partitionColumn)))
    throw Error('生产分区字段 ' + d.partitionColumn + ' 缺失或类型无效')
  const selected = partitionDays(d)
  return { fields, selected }
}

export function previewRows(d, scenario) {
  const { fields } = verify(d, scenario)
  return sources[d.source].data
    .slice(0, 20)
    .map((row) => Object.fromEntries(fields.map((f) => [f.id, row[f.id] ?? '—'])))
}

const compatible = (before, after) => before === after || (before === 'BIGINT' && after === 'DECIMAL')
export function compare(d, scenario, records = []) {
  const incoming = sourceFields(d, scenario)
  const old = new Map(d.fields.map((f) => [f.id, f]))
  const changes = []
  function diff(id, kind, before, after, risk = false) {
    changes.push({ id, kind, before, after, risk, affected: [] })
  }
  const merged = incoming.map((f) => {
    const prev = old.get(f.id)
    if (!prev) {
      diff(f.id, '新增', null, f.type)
      return { ...f, group: false, filter: false, calc: false }
    }
    old.delete(f.id)
    if (prev.type !== f.type) diff(f.id, '类型变更', prev.type, f.type, !compatible(prev.type, f.type))
    const comment = prev.comment ?? sources[d.source].fields.find((x) => x.id === f.id)?.label
    if (comment !== f.comment) diff(f.id, '注释变更', comment, f.comment)
    return { ...f, label: prev.label, group: prev.group, filter: prev.filter, calc: prev.calc }
  })
  for (const f of old.values()) diff(f.id, '删除', f.type, null, true)
  if (changes.length)
    for (const r of records) {
      for (const m of [r.versions.at(-1), r.draft]) {
        if (m?.dataset !== d.code) continue
        const base = m.snapshot || d
        const { refs, calc } = evaluate(m, base)
        const used = new Set([...refs, ...calc, ...m.allowed, d.partitionColumn])
        for (const change of changes)
          if (used.has(change.id) && !change.affected.includes(m.name)) change.affected.push(m.name)
      }
    }
  const blocked = changes.some((c) => c.risk && (c.affected.length || c.id === d.partitionColumn))
  return { changes, merged, blocked }
}

export function health(d, scenario, records) {
  try {
    verify(d, scenario)
    const { changes, blocked } = compare(d, scenario, records)
    return blocked ? '字段异常' : changes.length ? '结构有变更' : '正常'
  } catch (e) {
    return e.message
  }
}

export function checkMetric(m, d, scenario, groups = [], extra, dates, raw = false) {
  const result = evaluate(m, d, groups, extra, dates, raw)
  const fields = sourceFields(d, scenario)
  const used = new Set([d.partitionColumn, ...m.allowed, ...result.refs, ...result.calc])
  for (const id of used) {
    const found = fields.find((f) => f.id === id)
    if (!found || !compatible(d.fields.find((f) => f.id === id)?.type, found.type))
      throw Error('来源字段 ' + id + ' 缺失或类型不兼容，请到数据集管理核对表结构')
  }
  return result
}
