import { resolvePartitionRule } from './dates.js'
import { shortcuts, offset, isDate, units, dateWhere, bucket, emptyDates } from './dates.js'
import { compileSQL } from './expression.js'

export const copy = (obj) => JSON.parse(JSON.stringify(obj))
export const emptyFilter = () => ({ manual: false, sql: '', join: 'AND', rules: [] })
export const modes = ['标准聚合', '自定义 AGG', '直接取值']
export const formula = (m) =>
  m.mode === 2
    ? m.field
    : m.mode === 1
    ? m.expr.trim()
    : m.fn === 'COUNT DISTINCT'
    ? 'COUNT(DISTINCT ' + m.field + ')'
    : m.fn + '(' + m.field + ')'
export const example = 'ROUND(SUM(intl_papers) * 100.0 / NULLIF(SUM(papers), 0), 2)'
const rows = [
  ['创新工程学院', '主校区', 'T01', 32, 12, 90, 3600000, 94],
  ['商学院', '主校区', 'T02', 26, 8, 60, 2100000, 96],
  ['医学院', '北校区', 'T03', 18, 9, 45, 2700000, 93],
]
const common = 'faculty:学院 campus:校区 dt:生产分区'
function table(name, desc, grain, schema, makeRows) {
  const fields = (common + ' ' + schema).split(' ').map((spec) => {
    const [id, label, numeric] = spec.split(':')
    return {
      id,
      label,
      type: numeric
        ? 'BIGINT'
        : id === 'create_time'
        ? 'DATETIME'
        : id === 'dt' || id.endsWith('_date')
        ? 'DATE'
        : 'VARCHAR',
      group: (!numeric && id !== 'dt') || id === 'publish_year',
      filter: true,
      calc: (!!numeric && id !== 'publish_year') || ['teacher_id', 'publish_status', 'campus'].includes(id),
    }
  })
  const data = ['2025-12-31', '2026-06-30'].flatMap((dt, k) =>
    rows.flatMap(([faculty, campus, ...args]) =>
      makeRows(...args, k).map((r) => ({
        faculty,
        campus,
        dt,
        source_batch: 'B' + dt.replaceAll('-', ''),
        ...r,
      }))
    )
  )
  return { name, desc, grain, fields, data }
}
// Split each annual sample across dates without changing its totals or distinct teachers.
function datedBatches(row) {
  return ['01-12', '04-09', '07-21', '12-31']
    .map((suffix, i) => {
      const publish_date = row.publish_year + '-' + suffix
      const share = (n) => Math.floor(n / 4) + Number(i < n % 4)
      return {
        ...row,
        papers: share(row.papers),
        intl_papers: share(row.intl_papers),
        publish_date,
        accept_date: offset(publish_date, -45),
        create_time: publish_date + (i === 3 ? ' 23:59:59' : ' 09:30:00'),
      }
    })
    .filter((r) => r.papers > 0)
}
export const sources = {
  'ads.research_output': table(
    '科研成果统计',
    '按论文第一作者的主聘学院归属统计。',
    '每分区、教师、发表日期、发布状态',
    'teacher_id:教师编号 publish_year:发表年度:n publish_date:论文发表日期 accept_date:论文录用日期 create_time:数据建立时间 publish_status:发布状态 papers:论文篇数:n intl_papers:国际合作篇数:n',
    (id, papers, intl, a, b, c, k) =>
      [2024, 2025]
        .flatMap((year, i) => [
          {
            teacher_id: id,
            publish_year: year,
            publish_status: 'PUBLISHED',
            papers: papers + i + k,
            intl_papers: intl + i,
          },
          {
            teacher_id: id + 'B',
            publish_year: year,
            publish_status: 'PUBLISHED',
            papers: 8 + i,
            intl_papers: 3,
          },
          { teacher_id: id, publish_year: year, publish_status: 'DRAFT', papers: 2, intl_papers: 0 },
        ])
        .flatMap(datedBatches)
  ),
  'ads.faculty_snapshot': table(
    '师资及科研经费',
    '在岗专任教师及当期科研经费。',
    '每分区、学院',
    'teachers:专任教师人数:n funds:科研经费:n',
    (id, p, i, teachers, funds, c, k) => [{ teachers: teachers + k * 2, funds: funds + k * 100000 }]
  ),
  'ads.graduation': table(
    '毕业情况统计',
    '教务处核定的各学院毕业率。',
    '每分区、学院',
    'school_year:学年 graduation_rate:毕业率:n',
    (id, p, i, t, f, rate, k) => [{ school_year: k ? '2025/26' : '2024/25', graduation_rate: rate + k }]
  ),
  'dwd.staff': table(
    '教职员明细',
    '教师在职状态示例。',
    '每分区、教师',
    'teacher_id:教师编号 status:在职状态',
    (id) => [
      { teacher_id: id, status: '在职' },
      { teacher_id: id + 'B', status: '离职' },
    ]
  ),
}
export function dataset(source, index) {
  const { name, desc, grain, fields } = sources[source]
  return {
    source,
    code: 'DS_' + index,
    name,
    desc,
    grain,
    fields: copy(fields),
    frequency: '每日',
    owner: 'ITDO',
    partitionColumn: 'dt',
  }
}
export function seed() {
  const domains = [
    ['RES', '研究成果', '科研管理处', '陈老师'],
    ['HR', '人力资源', '人力资源处', '李老师'],
    ['EDU', '教学质量', '教务处', '王老师'],
    ['STU', '学生管理', '学生事务处', '林老师'],
  ].map(([code, name, dept, owner]) => ({ code, name, dept, owner, enabled: true, desc: '' }))
  const sets = Object.keys(sources).slice(0, 3).map(dataset)
  const metrics = []
  function add(name, code, d, s, unit, definition, field, fn = 'SUM', expr = '', direct = false) {
    const { code: domain, dept, owner } = domains[d]
    const ds = sets[s]
    const fixed = emptyFilter()
    if (!s) fixed.rules.push({ id: 'publish_status', op: '=', value: 'PUBLISHED' })
    const m = {
      name,
      code,
      domain,
      dept,
      owner,
      tech: 'ITDO',
      unit,
      definition,
      field,
      fn,
      expr,
      mode: direct ? 2 : expr ? 1 : 0,
      digits: unit === '%' || expr ? 2 : 0,
      tags: domains[d].name,
      remarks: '',
      note: '首次发布',
      date: '2026-06-30',
      dataset: ds.code,
      allowed: ds.fields.filter((f) => f.group).map((f) => f.id),
      fixed,
    }
    m.publishedSQL = query(m, ds).sql
    m.snapshot = copy(ds)
    metrics.push({ versions: [m], draft: null, live: true })
  }
  add(
    '国际合作论文占比',
    'RES_INTL_RATE',
    0,
    0,
    '%',
    '国际合作论文篇数占全部已发表论文篇数的百分比。',
    'intl_papers',
    'SUM',
    example
  )
  add('论文篇数', 'RES_PAPERS', 0, 0, '篇', '统计范围内已发表论文的总篇数。', 'papers')
  add(
    '发表论文教师人数',
    'RES_AUTHORS',
    0,
    0,
    '人',
    '按教师编号去重，统计至少发表一篇论文的教师人数。',
    'teacher_id',
    'COUNT DISTINCT'
  )
  add('专任教师人数', 'HR_TEACHERS', 1, 1, '人', '统计截止日各学院在岗专任教师人数。', 'teachers')
  add(
    '人均科研经费',
    'RES_FUNDS_PER_CAPITA',
    0,
    1,
    'MOP/人',
    '科研经费总额除以同期在岗专任教师人数。',
    'funds',
    'SUM',
    'SUM(funds) / NULLIF(SUM(teachers), 0)'
  )
  add(
    '毕业率',
    'EDU_GRAD_RATE',
    2,
    2,
    '%',
    '按学院直接读取已核定的毕业率，不跨学院相加。',
    'graduation_rate',
    'SUM',
    '',
    true
  )
  return { domains, sets, metrics }
}

function literal(value, field) {
  const v = String(value ?? '').trim()
  if (!v) throw Error('请填写过滤值')
  if (field.type === 'BOOLEAN') {
    if (!/^(true|false)$/i.test(v)) throw Error('请选择是或否')
    return v.toUpperCase()
  }
  if (['INT', 'BIGINT', 'DECIMAL'].includes(field.type)) {
    if (!/^-?\d+(\.\d+)?$/.test(v)) throw Error('请填写数值')
    return v
  }
  return "'" + v.replaceAll("'", "''") + "'"
}
export function condition(filter, ds) {
  if (filter.manual) return filter.sql.trim()
  return filter.rules
    .map(({ id, op, value, end, preset }) => {
      if (preset) [value, end] = shortcuts()[preset]
      const f = ds.fields.find((x) => x.id === id && x.filter)
      if (!f) throw Error('请选择可筛选字段')
      const left = id + ' ' + op + ' '
      if (op.includes('NULL')) return left.trim()
      if (op === 'CONTAINS') {
        if (!String(value).trim()) throw Error('请填写过滤值')
        return id + ' LIKE ' + literal('%' + value + '%', f)
      }
      const values = String(value).split(/[,，]/)
      if (isDate(f) && !['IN', 'NOT IN', 'LIKE'].includes(op)) {
        return dateWhere(id, op, values[0], end ?? values[1])
      }
      if (op === 'BETWEEN' && end !== undefined) values[1] = end
      if (op.includes('IN')) return left + '(' + values.map((v) => literal(v, f)).join(', ') + ')'
      if (op === 'BETWEEN') {
        if (values.length !== 2) throw Error('范围需填写两个值，以逗号分隔')
        return left + values.map((v) => literal(v, f)).join(' AND ')
      }
      return left + literal(value, f)
    })
    .join(' ' + filter.join + ' ')
}
export function partitionDays(ds) {
  return [...new Set(sources[ds.source].data.map((row) => row[ds.partitionColumn]).filter(Boolean))].sort().reverse()
}
export function partitionLabel(rule) {
  if (rule.partition === '指定分区') return '指定分区 ' + rule.start
  if (rule.partition === '分区范围') return rule.start + ' 至 ' + rule.end
  return rule.partition
}
export function partition(ds, rule = { partition: '最新分区' }) {
  const col = ds.partitionColumn
  if (!col) return ''
  rule = resolvePartitionRule(rule)
  const { start, end } = rule
  if (rule.partition === '分区范围' && (!start || !end || start > end)) throw Error('请检查分区起止日期')

  switch (rule.partition) {
    case '最新分区':
      return col + ' = (SELECT MAX(' + col + ') FROM ' + ds.source + ')'
    case '指定分区':
      return col + " = '" + start + "'"
    case '分区范围':
      return col + " BETWEEN '" + start + "' AND '" + end + "'"
    default:
      return ''
  }
}
// Add sample date fields to previous local demos without overwriting custom settings.
export function upgradeDates(db) {
  function extend(ds) {
    if (ds) {
      ds.partitionColumn ??= 'dt'
      delete ds.partition
      delete ds.start
      delete ds.end
    }
    if (ds?.source !== 'ads.research_output') return []
    const fields = sources[ds.source].fields.filter((f) => isDate(f) && !ds.fields.some((x) => x.id === f.id))
    ds.fields.push(...copy(fields))
    if (ds.grain === '每分区、教师、发表年度、发布状态') ds.grain = sources[ds.source].grain
    return fields.filter((f) => f.group).map((f) => f.id)
  }
  // Earlier demos stored BETWEEN operands together in a comma-separated string.
  for (const r of db.metrics) {
    for (const m of [...r.versions, r.draft].filter(Boolean)) {
      for (const rule of m.fixed.rules) {
        if (!rule.preset && rule.op === 'BETWEEN' && rule.end === undefined) {
          const [start, end] = String(rule.value).split(/[,，]/)
          rule.value = start.trim()
          rule.end = end?.trim() || ''
        }
      }
    }
  }
  // Keep old sample policies on each metric before dropping dataset defaults.
  for (const record of db.metrics) {
    for (const metric of [...record.versions, record.draft].filter(Boolean)) {
      const ds = metric.snapshot || db.sets.find(d => d.code === metric.dataset)
      if (ds?.partition && !metric.partitionOverride) {
        metric.partitionOverride = { partition: ds.partition, start: ds.start, end: ds.end }
      }
    }
  }
  const added = new Map(db.sets.map((ds) => [ds.code, extend(ds)]))
  for (const r of db.metrics)
    for (const m of [...r.versions, r.draft].filter(Boolean)) {
      const ids = m.snapshot ? extend(m.snapshot) : added.get(m.dataset)
      if (m.mode !== 2) m.allowed = [...new Set([...m.allowed, ...(ids || [])])]
    }
  return db
}

export function trialDataset(m, ds) {
  if (!m.filterFields) return ds
  return {
    ...ds,
    fields: ds.fields.map((f) => ({ ...f, filter: f.filter && m.filterFields.includes(f.id) })),
  }
}

export function query(m, ds, keys = [], extra = emptyFilter(), dates = emptyDates()) {
  const direct = m.mode === 2
  const labels = direct ? [...new Set([...keys, ...m.allowed])] : keys
  const partitionSQL = partition(ds, dates.partitionOverride || m.partitionOverride || undefined)
  const filters = [partitionSQL, condition(m.fixed, ds), condition(extra, trialDataset(m, ds))].filter(
    Boolean
  )
  const periods = {}
  for (const id of keys) {
    const field = ds.fields.find((f) => f.id === id)
    if (!field?.group || !m.allowed.includes(id)) throw Error('请选择允许分组的维度')
    if (!direct && isDate(field)) {
      const unit = units[dates.grains[id] || '日']
      if (!unit) throw Error('请选择日期分组方式')
      periods[id] = unit
    }
  }
  const expr = (id) => (periods[id] ? 'DATE_TRUNC(' + id + ", '" + periods[id] + "')" : id)
  const selected = labels.map((id) => (periods[id] ? expr(id) + ' AS ' + id + '_period' : id))
  const sql = [
    'SELECT ' + [...selected, formula(m) + ' AS metric_value'].join(', '),
    'FROM ' + ds.source,
    filters.length ? 'WHERE ' + filters.map((x) => '(' + x + ')').join('\n  AND ') : '',
    !direct && keys.length ? 'GROUP BY ' + keys.map(expr).join(', ') : '',
    'LIMIT 1000',
  ]
    .filter(Boolean)
    .join('\n')
  return { sql, labels, periods, partitionSQL }
}
export function evaluate(m, ds, keys = [], extra = emptyFilter(), dates = emptyDates(), raw = false) {
  const { sql, labels, periods, partitionSQL } = query(m, ds, keys, extra, dates)
  const data = sources[ds.source].data
  const latest = partitionDays(ds)[0]
  const where = partitionSQL.replace('(SELECT MAX(' + ds.partitionColumn + ') FROM ' + ds.source + ')', "'" + latest + "'")
  const refs = new Set()
  const filters = [m.fixed, extra]
    .map((f, i) => {
      const scope = i ? trialDataset(m, ds) : ds
      const sql = condition(f, scope)
      return sql && compileSQL(sql, false, scope.fields)
    })
    .filter(Boolean)
    .map((c) => {
      c.refs.forEach((id) => refs.add(id))
      return c.get
    })
  if (where) filters.push(compileSQL(where, false, [{ id: ds.partitionColumn, filter: true }]).get)
  const filtered = data.filter((row) => filters.every((f) => f(row)))
  const direct = m.mode === 2
  if (!m.allowed.every((id) => ds.fields.some((f) => f.id === id && f.group)))
    throw Error('包含未开放的分组字段')
  if (direct && !ds.fields.some((f) => f.id === m.field && f.calc)) throw Error('请选择可计算字段')
  const agg = direct ? null : compileSQL(formula(m), true, ds.fields)
  const groups = new Map()
  filtered.forEach((row, i) => {
    const key = direct ? i : JSON.stringify(keys.map((k) => bucket(row[k], periods[k])))
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(row)
  })
  const results = Array.from(groups.values(), (group) => {
    const v = direct ? group[0][m.field] : agg.get(group)
    if (typeof v === 'number' && !Number.isFinite(v)) throw Error('计算结果超出范围')
    return [
      ...labels.map((id) => bucket(group[0][id], periods[id])),
      raw ? v : v == null ? 'NULL' : typeof v === 'number' ? v.toFixed(m.digits) : v,
    ]
  })
  const indexes = labels.map((id, i) => (periods[id] ? i : -1)).filter((i) => i >= 0)
  if (indexes.length)
    results.sort((a, b) => indexes.reduce((cmp, i) => cmp || String(a[i]).localeCompare(String(b[i])), 0))
  return { sql, labels, results, refs: [...refs], calc: direct ? [m.field] : agg.refs }
}
