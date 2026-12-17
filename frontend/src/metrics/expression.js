// Parse a restricted expression against mock rows. No SQL or JavaScript execution.
export function compileSQL(source, aggregate, fields) {
  const fail = (msg) => {
    throw Error(msg)
  }
  if (!source.trim()) fail('请填入' + (aggregate ? '聚合表达式' : '过滤条件'))
  if (source.length > 1800) fail('表达式限 1800 字')
  const tokens = [],
    lex = /\s+|'(?:''|[^'])*'|\d+(?:\.\d+)?|[a-z_]\w*|>=|<=|<>|!=|[=<>+*/(),-]/iy
  for (let pos = 0; pos < source.length; ) {
    lex.lastIndex = pos
    let token = lex.exec(source)?.[0]
    if (!token || ['--', '/*', '*/'].includes(source.slice(pos, pos + 2)))
      fail('请检查第 ' + (pos + 1) + ' 字，只接受单一表达式。')
    pos = lex.lastIndex
    if (token.trim()) tokens.push(token)
  }
  if (tokens.length > 250) fail('本地验算最多接受 250 個语法单元。')
  let i = 0,
    inside = false,
    used = false
  const peek = () => tokens[i]?.toUpperCase(),
    take = (x) => (peek() === x ? (i++, true) : false)
  const need = (x) => {
    if (!take(x)) fail('预期 ' + x + '，目前为 ' + (tokens[i] || '结尾'))
  }
  const node = (type, get) => ({ type, get })
  function check(n, t) {
    if (n.type !== t && n.type !== 'null') fail('请检查字段及值的类型，文字须以单引号括起。')
  }
  function compatible(a, b) {
    if (a.type !== 'null') check(b, a.type)
  }
  const refs = new Set(),
    aggs = ['COUNT', 'SUM', 'AVG', 'MIN', 'MAX']
  const precedence = {
    OR: 1,
    AND: 2,
    '=': 3,
    '<>': 3,
    '!=': 3,
    '<': 3,
    '<=': 3,
    '>': 3,
    '>=': 3,
    IN: 3,
    BETWEEN: 3,
    IS: 3,
    NOT: 3,
    LIKE: 3,
    '+': 4,
    '-': 4,
    '*': 5,
    '/': 5,
  }
  function atom() {
    if (take('TRUE')) return node('bool', () => true)
    if (take('FALSE')) return node('bool', () => false)
    if (take('(')) {
      const a = parse()
      need(')')
      return a
    }
    if (take('NOT')) {
      const a = parse(3)
      check(a, 'bool')
      return node('bool', (r) => (a.get(r) == null ? null : !a.get(r)))
    }
    if (take('-')) {
      const a = atom()
      check(a, 'num')
      return node('num', (r) => (a.get(r) == null ? null : -a.get(r)))
    }
    if (take('NULL')) return node('null', () => null)
    if (take('CASE')) {
      const pairs = []
      let type = 'null'
      function branch() {
        const n = parse()
        if (type === 'null') type = n.type
        check(n, type)
        return n
      }
      do {
        need('WHEN')
        const c = parse()
        check(c, 'bool')
        need('THEN')
        pairs.push([c, branch()])
      } while (peek() === 'WHEN')
      const alt = take('ELSE') ? branch() : node('null', () => null)
      need('END')
      return node(type, (r) => (pairs.find(([c]) => c.get(r))?.[1] || alt).get(r))
    }
    const tok = tokens[i++]
    if (!tok) fail('表达式不完整')
    if (tok.startsWith("'")) return node('str', () => tok.slice(1, -1).replaceAll("''", "'"))
    if (/^\d/.test(tok)) return node('num', () => Number(tok))
    const name = tok.toUpperCase(),
      field = tok.toLowerCase()
    if (take('(')) {
      if (aggs.includes(name)) {
        if (!aggregate || inside) fail('过滤条件或聚合内部不能再使用聚合函数。')
        used = true
        inside = true
        const distinct = take('DISTINCT'),
          arg = name === 'COUNT' && !distinct && take('*') ? node('num', () => 1) : parse()
        need(')')
        inside = false
        if (name !== 'COUNT') check(arg, 'num')
        return node('num', (rs) => {
          let vs = rs.map(arg.get).filter((v) => v != null)
          if (distinct) vs = [...new Set(vs)]
          if (name === 'COUNT') return vs.length
          if (!vs.length) return null
          if (name === 'MIN') return Math.min(...vs)
          if (name === 'MAX') return Math.max(...vs)
          return vs.reduce((a, b) => a + b, 0) / (name === 'AVG' ? vs.length : 1)
        })
      }
      if (!['NULLIF', 'COALESCE', 'ROUND'].includes(name)) fail('本地不支持函数 ' + name + '，请使用支持的函数。')
      const a = parse()
      need(',')
      const b = parse()
      need(')')
      if (name === 'ROUND') {
        check(a, 'num')
        check(b, 'num')
        return node('num', (r) => {
          const v = a.get(r),
            d = b.get(r)
          if (v == null || d == null) return null
          if (!Number.isInteger(d) || d < 0 || d > 8) fail('ROUND 精度须为 0 至 8')
          return Number(v.toFixed(d))
        })
      }
      compatible(a, b)
      return node(a.type === 'null' ? b.type : a.type, (r) => {
        const v = a.get(r)
        return name === 'NULLIF' ? (v === b.get(r) ? null : v) : v ?? b.get(r)
      })
    }
    if (aggregate && !inside) fail('聚合公式中的字段须放在聚合函数内。')
    const columns = fields.filter((f) => (aggregate ? f.calc : f.filter)).map((f) => f.id)
    if (!columns.includes(field)) fail('未知或未开放的字段：' + tok)
    refs.add(field)
    const type = fields.find((f) => f.id === field).type
    const scalar = type === 'BOOLEAN' ? 'bool' : ['INT', 'BIGINT', 'DECIMAL'].includes(type) ? 'num' : 'str'
    return node(scalar, (row) => row[field])
  }
  function binary(a, op, level) {
    const neg = op === 'NOT'
    if (neg) {
      op = peek()
      if (!['IN', 'BETWEEN', 'LIKE'].includes(op)) fail('NOT 后须接 IN 或 BETWEEN')
      i++
    }
    if (op === 'IS') {
      const no = take('NOT')
      need('NULL')
      return node('bool', (r) => (a.get(r) == null) !== no)
    }
    if (op === 'IN') {
      need('(')
      const vals = []
      do {
        const n = parse()
        compatible(a, n)
        vals.push(n)
      } while (take(','))
      need(')')
      return node('bool', (r) => {
        const v = a.get(r),
          vs = vals.map((n) => n.get(r))
        return v == null ? null : vs.includes(v) ? !neg : vs.includes(null) ? null : neg
      })
    }
    const b = parse(level + 1)
    if (op === 'LIKE') {
      check(a, 'str')
      check(b, 'str')
      return node('bool', (r) => {
        const x = a.get(r),
          pattern = b.get(r)
        if (x == null || pattern == null) return null
        const regex = Array.from(pattern, (c) =>
          c === '%' ? '.*' : c === '_' ? '.' : '\\u{' + c.codePointAt(0).toString(16) + '}'
        ).join('')
        return new RegExp('^' + regex + '$', 'u').test(x) !== neg
      })
    }
    if (op === 'BETWEEN') {
      need('AND')
      const c = parse(4)
      compatible(a, b)
      compatible(a, c)
      return node('bool', (r) => {
        const x = a.get(r),
          y = b.get(r),
          z = c.get(r)
        return x == null || y == null || z == null ? null : (x >= y && x <= z) !== neg
      })
    }
    if (level < 3) {
      check(a, 'bool')
      check(b, 'bool')
    } else if (level === 3) compatible(a, b)
    else {
      check(a, 'num')
      check(b, 'num')
    }
    return node(level < 4 ? 'bool' : 'num', (r) => {
      const x = a.get(r),
        y = b.get(r)
      if (op === 'AND') return x === false || y === false ? false : x == null || y == null ? null : true
      if (op === 'OR') return x === true || y === true ? true : x == null || y == null ? null : false
      if (x == null || y == null) return null
      switch (op) {
        case '+':
          return x + y
        case '-':
          return x - y
        case '*':
          return x * y
        case '/':
          return y === 0 ? null : x / y
        case '=':
          return x === y
        case '!=':
        case '<>':
          return x !== y
        case '>':
          return x > y
        case '<':
          return x < y
        case '>=':
          return x >= y
        case '<=':
          return x <= y
      }
    })
  }
  function parse(min = 1) {
    let a = atom()
    while (precedence[peek()] >= min) {
      const op = peek()
      i++
      a = binary(a, op, precedence[op])
    }
    return a
  }
  const n = parse()
  if (i !== tokens.length) fail('无法解析：' + tokens[i])
  if (aggregate && !used) fail('至少需要一個聚合函数。')
  if (n.type !== (aggregate ? 'num' : 'bool'))
    fail(aggregate ? '聚合结果必须为数字。' : '过滤条件必须为比较或逻辑表达式。')
  return { get: n.get, refs: [...refs] }
}
