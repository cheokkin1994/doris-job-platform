import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parse, MagicString } from 'vue/compiler-sfc'
import { Converter } from 'opencc-js'

const traditional = Converter({ from: 'cn', to: 'tw' })
const convert = text => traditional(text).replaceAll('平臺', '平台').replaceAll('登錄', '登入')
const han = /[\u3400-\u9fff]+/g
const attributes = new Set(['title', 'placeholder', 'aria-label', 'alt'])

// Only ship the UI vocabulary. No conversion library or remote service in the browser.
function vocabulary(dir, words) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const path = join(dir, entry.name)
    if (entry.isDirectory()) vocabulary(path, words)
    else if (/\.(vue|js)$/.test(path)) {
      for (const word of readFileSync(path, 'utf8').match(han) || []) words.add(word)
    }
  }
}

// Localize static template copy. Expressions containing application data are opt-in.
function localizeTemplate(source, id) {
  const root = parse(source, { filename: id }).descriptor.template?.ast
  if (!root) return
  const code = new MagicString(source)
  function replace(node, value) {
    code.overwrite(node.loc.start.offset, node.loc.end.offset, value)
  }
  // Vue parses template expressions in parentheses. Only rewrite display literals,
  // never comparisons, arguments, property keys, bindings or model values.
  function display(exp) {
    if (!exp?.ast || !/[\u3400-\u9fff]/.test(exp.content)) return
    const expr = new MagicString(exp.content)
    function walk(n) {
      if (n.type === 'ConditionalExpression') {
        walk(n.consequent)
        walk(n.alternate)
      } else if (n.type === 'LogicalExpression') walk(n.right)
      else if (n.type === 'BinaryExpression' && n.operator === '+') {
        walk(n.left)
        walk(n.right)
      } else if (n.type === 'StringLiteral' && /[\u3400-\u9fff]/.test(n.value)) {
        expr.appendLeft(n.start - 1, '$zh(')
        expr.prependRight(n.end - 1, ')')
      }
    }
    walk(exp.ast)
    if (expr.hasChanged()) {
      const value = expr.toString()
      replace(exp, exp.loc.source === exp.content ? value : value.replaceAll('&','&amp;').replaceAll('"','&quot;'))
    }
  }
  function visit(node) {
    if (node.type === 5) display(node.content)
    if (node.type === 2 && /[\u3400-\u9fff]/.test(node.content)) {
      replace(node, '{{ $zh(' + JSON.stringify(node.content) + ') }}')
    }
    if (node.type !== 1) return
    if (node.props.some(p => p.name === 'translate' && p.value?.content === 'no')) return
    for (const p of node.props) {
      if (p.name === 'bind' && attributes.has(p.arg?.content)) display(p.exp)
      if (p.type !== 6 || !attributes.has(p.name) || !p.value || !/[\u3400-\u9fff]/.test(p.value.content)) continue
      const literal = JSON.stringify(p.value.content).replaceAll('&', '&amp;').replaceAll('"', '&quot;')
      replace(p, ':' + p.name + '="$zh(' + literal + ')"')
    }
    node.children.forEach(visit)
  }
  root.children.forEach(visit)
  return { code: code.toString(), map: code.generateMap({ hires: true }) }
}

export function uiLanguage() {
  return {
    name: 'must-ui-language',
    enforce: 'pre',
    resolveId(id) {
      if (id === 'virtual:ui-words') return '\0' + id
    },
    load(id) {
      if (id !== '\0virtual:ui-words') return
      const words = new Set()
      vocabulary(fileURLToPath(new URL('./src/', import.meta.url)), words)
      const entries = [...words].map(w => [w, convert(w)]).filter(([a,b]) => a !== b)
      return 'export default ' + JSON.stringify(Object.fromEntries(entries))
    },
    transform(source, id) {
      if (id.endsWith('.vue')) return localizeTemplate(source, id)
    },
  }
}
