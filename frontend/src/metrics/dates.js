// Treat dates as calendar days. UTC arithmetic avoids shifting dates across browser time zones.
export const isDate = (field) => ['DATE', 'DATETIME'].includes(field?.type)
export const units = { 日: 'day', 周: 'week', 月: 'month', 季: 'quarter', 年: 'year' }
export const emptyDates = () => ({ grains: {} })
const iso = (date) => date.toISOString().slice(0, 10)
export function offset(day, days) {
  const d = new Date(day + 'T00:00:00Z')
  d.setUTCDate(d.getUTCDate() + days)
  return iso(d)
}
export const partitionModes = {
  LATEST: '最新分区', TODAY: '今天', YESTERDAY: '昨天', LAST_7: '近7天',
  LAST_30: '近30天', LAST_MONTH: '最近一个月', DAY: '指定分区', RANGE: '分区范围', ALL: '无限制',
}

export function resolvePartitionRule(rule, now = new Date()) {
  const today = now.toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
  const range = start => ({ partition: '分区范围', start, end: today })
  switch (rule.partition) {
    case '今天': return { partition: '指定分区', start: today }
    case '昨天': return { partition: '指定分区', start: offset(today, -1) }
    case '近7天': return range(offset(today, -6))
    case '近30天': return range(offset(today, -29))
    case '最近一个月': {
      const last = offset(today.slice(0, 7) + '-01', -1)
      const previous = last.slice(0, 8) + today.slice(8)
      return range(offset(previous > last ? last : previous, 1))
    }
    default: return rule
  }
}

export function shortcuts(now = new Date()) {
  const today = now.toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
  const year = Number(today.slice(0, 4))
  const month = today.slice(0, 7) + '-01'
  const previous = offset(month, -1)
  return {
    本月: [month, today],
    上月: [previous.slice(0, 7) + '-01', previous],
    今年: [year + '-01-01', today],
    去年: [year - 1 + '-01-01', year - 1 + '-12-31'],
    近30天: [offset(today, -29), today],
  }
}
// Compare calendar days with an exclusive upper bound, including fractional seconds.
export function dateWhere(field, op, start, end) {
  const valid = (day) =>
    /^\d{4}-\d{2}-\d{2}$/.test(day) && Number.isFinite(Date.parse(day)) && offset(day, 0) === day
  if (!valid(start) || (op === 'BETWEEN' && !valid(end))) throw Error('请填写完整的日期条件')
  if (op === 'BETWEEN' && start > end) throw Error('开始日期不能晚于结束日期')
  const last = op === 'BETWEEN' ? end : start
  if (last === '9999-12-31') throw Error('日期须早于 9999-12-31')
  const from = "'" + start + "'"
  const until = "'" + offset(last, 1) + "'"
  switch (op) {
    case 'BETWEEN':
    case '=':
      return '(' + field + ' >= ' + from + ' AND ' + field + ' < ' + until + ')'
    case '<>':
      return '(' + field + ' < ' + from + ' OR ' + field + ' >= ' + until + ')'
    case '<':
      return field + ' < ' + from
    case '<=':
      return field + ' < ' + until
    case '>':
      return field + ' >= ' + until
    case '>=':
      return field + ' >= ' + from
    default:
      throw Error('请选择日期运算符')
  }
}
export function bucket(value, unit) {
  if (!unit || value == null) return value
  const day = value.slice(0, 10)
  if (unit === 'week') return offset(day, -((new Date(day).getUTCDay() + 6) % 7))
  if (unit === 'month') return day.slice(0, 7) + '-01'
  if (unit === 'quarter')
    return day.slice(0, 5) + String(1 + 3 * Math.floor((Number(day.slice(5, 7)) - 1) / 3)).padStart(2, '0') + '-01'
  if (unit === 'year') return day.slice(0, 4) + '-01-01'
  return day
}

// Build request-only overrides, retaining each source's own partition column.
export function trialPartitions(leaves, strategy, shared, overrides) {
  const result = {}
  if (strategy === 'inherit') return result
  for (const leaf of leaves) {
    const column = leaf.config.partition?.column
    if (!column) continue
    const choice = strategy === 'shared' ? shared : overrides[leaf.id]
    if (!choice?.mode) continue
    const { mode } = choice
    const start = ['DAY', 'RANGE'].includes(mode) ? choice.start : null
    const end = mode === 'RANGE' ? choice.end : null
    if (mode === 'DAY' && !start) throw Error(leaf.code + ' 请选择分区日期')
    if (mode === 'RANGE' && (!start || !end || end < start)) throw Error(leaf.code + ' 请核对分区范围')
    result[leaf.id] = { column, mode, start, end }
  }
  return result
}
