let session
/** 读取登录会话、模式与 CSRF 凭证；认证失败保留 HTTP 状态供页面处理。 */
export async function loadSession() {
  const response = await fetch('/api/session', { credentials: 'same-origin', redirect: 'manual' })
  // 通过前端代理访问时，登录重定向可能指向后端端口。由当前页面发起同源登录。
  if (response.type === 'opaqueredirect') throw Object.assign(new Error('请登录后继续。'), { status: 401 })
  if (!response.ok) throw Object.assign(new Error(response.status === 401 ? '请登录后继续。' : '无法连接后端服务。'), { status: response.status })
  session = await response.json()
  return session
}
/** 统一发送同源 JSON 请求；写操作附带 CSRF 凭证，失败转换为可展示的错误。 */
export async function api(path, { method = 'GET', body, signal } = {}) {
  if (!session) await loadSession()
  const headers = { Accept: 'application/json' }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (!['GET', 'HEAD'].includes(method)) headers[session.csrfHeader] = session.csrfToken
  const response = await fetch('/api' + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), credentials: 'same-origin', signal })
  const result = await response.json().catch(() => ({}))
  if (!response.ok) throw new Error(result.message || (response.status === 403 ? '请求凭证已失效，请刷新页面重试。' : `请求失败 (${response.status})`))
  return result
}
/** 生成一次操作的请求去重键；同一业务请求重发时应复用该键。 */
export function requestKey() {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()

  const bytes = crypto.getRandomValues(new Uint8Array(16))
  // 区域网 HTTP 仍可获取随机字节，按 UUID v4 设置版本和变体位。
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}
