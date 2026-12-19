export const quote = (name) => '`' + name.trim() + '`'

export function columnDefinition(f, aggregate = '') {
  return [
    quote(f.name),
    f.type.trim().toUpperCase(),
    aggregate,
    f.nullable ? 'NULL' : 'NOT NULL',
    f.defaultValue !== '' || f.emptyDefault ? "DEFAULT '" + f.defaultValue + "'" : '',
    f.comment ? "COMMENT '" + f.comment + "'" : '',
  ]
    .filter(Boolean)
    .join(' ')
}

export function editableColumn(field) {
  const value = {
    name: field.name,
    type: field.type
      .toUpperCase()
      .replace(/^(BIGINT|INT|SMALLINT|TINYINT)\(\d+\)$/, '$1')
      .replace('DECIMALV3', 'DECIMAL'),
    nullable: field.nullable !== 'NO',
    defaultValue: field.defaultValue,
    emptyDefault: field.emptyDefault,
    comment: field.comment,
    agg: /^(SUM|MAX|MIN|REPLACE|REPLACE_IF_NOT_NULL)$/i.test(field.extra) ? field.extra.toUpperCase() : '',
  }
  return { ...value, original: value }
}

export function fieldChanges(fields) {
  const changes = []
  let previous
  for (const f of fields) {
    const before = f.original ? columnDefinition(f.original, f.original.agg) : ''
    const after = f.deleted ? '' : columnDefinition(f, f.agg)
    if (before !== after) {
      const kind = !before ? '新增' : !after ? '删除' : '修改'
      let clause = f.deleted
        ? 'DROP COLUMN ' + quote(f.name)
        : (before ? 'MODIFY' : 'ADD') + ' COLUMN ' + after
      if (!before && f.inserted && previous) clause += ' AFTER ' + quote(previous.name)
      changes.push({ field: f, kind, before, after, clause })
    }
    if (!f.deleted) previous = f
  }
  return changes
}
