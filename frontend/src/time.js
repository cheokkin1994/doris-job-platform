// Platform timestamps carry Z/offset; Doris returns local time in the +08:00 session.
/** 解析绝对时间；无偏移文本按 UTC+8 解释，避免依赖浏览器所在时区。 */
export function timestamp(value) {
  if (!value) return NaN
  let text = String(value).trim().replace(' ', 'T')
  if (/^\d{4}-\d{2}-\d{2}$/.test(text)) text += 'T00:00:00'
  if (!/(?:Z|[+-]\d{2}:?\d{2})$/i.test(text)) text += '+08:00'
  return Date.parse(text)
}
const formatter = new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
/** 按上海时区格式化显示时间，保留无法解析值以便排查。 */
export function platformTime(value) {
  const ms = timestamp(value)
  if (!Number.isFinite(ms)) return value ? String(value) : '—'
  const p = Object.fromEntries(formatter.formatToParts(ms).map(p => [p.type, p.value]))
  return `${p.year}-${p.month}-${p.day} ${p.hour}:${p.minute}:${p.second}`
}
/** 按分钟区间筛选记录，结束时间包含该分钟的全部秒数。 */
export function matchesRange(value, start, end) {
  if (!start && !end) return true
  const ms = timestamp(value), lower = timestamp(start), upper = timestamp(end) + 59999
  return Number.isFinite(ms) && (!start || ms >= lower) && (!end || ms <= upper)
}
/** 按真实时间倒序排列，同一时间使用记录 ID 稳定排序。 */
export function newestFirst(rows) {
  return [...rows].sort((a, b) => (timestamp(b.createdAt) || 0) - (timestamp(a.createdAt) || 0) || String(b.id).localeCompare(String(a.id), undefined, { numeric: true }))
}
