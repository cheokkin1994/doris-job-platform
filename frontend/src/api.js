let session
/** 读取登录会话、模式与 CSRF 凭证；认证失败保留 HTTP 状态供页面处理。 */
export async function loadSession() {
  const response = await fetch('/api/session', { credentials: 'same-origin' })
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
export const requestKey = () => crypto.randomUUID()
