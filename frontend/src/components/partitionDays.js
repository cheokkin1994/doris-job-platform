const day = 86400000
const iso = ms => new Date(ms).toISOString().slice(0, 10)

export function dailyRows(rows) {
  if (!rows.length) return null
  const days = []
  for (const row of rows) {
    if (!row.PartitionKey || row.PartitionKey.includes(',')) return null
    const bounds = [...String(row.Range).matchAll(/keys:\s*\[(\d{4}-\d{2}-\d{2})(?:[ T]00:00:00(?:\.0+)?)?\]/gi)]
    if (bounds.length !== 2) return null
    const [start, end] = bounds.map(m => Date.parse(m[1]))
    if (end - start !== day || iso(start) !== bounds[0][1]) return null
    days.push({ ...row, date: iso(start) })
  }
  return days.sort((a,b) => a.date.localeCompare(b.date))
}

// Bound work by the partition count, even for a very large date interval.
export function gaps(rows, from, to) {
  const missing = []
  let cursor = Date.parse(from)
  const end = Date.parse(to)
  function append(last) {
    const count = (last - cursor) / day + 1
    missing.push(count === 1 ? iso(cursor) : iso(cursor) + ' 至 ' + iso(last) + '（' + count + ' 天）')
  }
  for (const row of rows) {
    const date = Date.parse(row.date)
    if (date < cursor) continue
    if (date > end) break
    if (date > cursor) append(date - day)
    cursor = date + day
  }
  if (cursor <= end) append(end)
  return missing
}
