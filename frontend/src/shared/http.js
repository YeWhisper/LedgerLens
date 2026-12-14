// 登录状态只保存在当前标签页。退出或 401 后由根组件一起卸载业务页面。
const accessKey = 'ledgerlens.review.access'
export const readToken = () => sessionStorage.getItem(accessKey)
export const saveToken = token => sessionStorage.setItem(accessKey, token)
export const clearToken = () => sessionStorage.removeItem(accessKey)

const errors = {
  REPORT_NOT_COMPARABLE: '需要待复核或已通过的完整报告，且包含总市值与集中度。请刷新报告。',
  INCOMPATIBLE_BASELINE: '请选择更早、同组合、同币种且已通过的基准报告。',
  UNKNOWN_INSTRUMENT: '在两期持仓中均未找到所选证券。',
  POLICY_EDITION_CHANGED: '制度版本或访问范围已变化。请回到持仓复核，重新查证并发起新会话。历史依据仍按原版本保存。',
  RESEARCH_CONTEXT_LOCKED: '本会话只使用指定两期报告的证据。如需切换材料，请新建会话。',
  INVALID_POLICY_PERIOD: '请核对制度的生效与截止日期。',
  DUPLICATE_POLICY_CLAUSE: '同一制度中的条款编号不能重复。',
  POLICY_CLAUSE_TOO_LONG: '条款编号和标题各限 120 字，原文每条限 1800 字。',
  REPORT_NOT_IN_REVIEW: '这份报告已经处理，请刷新。',
  INDEPENDENT_REVIEWER_REQUIRED: '请由另一位复核员处理。',
  TENANT_QUEUE_FULL: '检查队列已满，请稍后重试。',
  CANARY_REQUIRES_DIFFERENT_BASELINE: '灰度发布需要另一个已生效的基线版本。',
  VERSION_NEVER_FULLY_RELEASED: '只能回滚到曾经全量发布过的版本。'
}

export async function request(path, { method = 'GET', json, body, headers, signal } = {}) {
  const token = readToken()
  const outgoing = new Headers(headers)
  if (token) outgoing.set('Authorization', 'Bearer ' + token)
  if (json !== undefined) {
    outgoing.set('Content-Type', 'application/json')
    body = JSON.stringify(json)
  }
  const response = await fetch(path, { method, headers: outgoing, body, signal, cache: 'no-store', redirect: 'error' })
  if (response.ok) return response
  const problem = await response.json().catch(() => ({}))
  // 旧请求可能在新账号登录后才返回 401，不应清除新账号的凭据。
  if (response.status === 401 && token && token === readToken()) {
    clearToken()
    window.dispatchEvent(new Event('ledger-session-expired'))
  }
  const reason = problem.code || problem.detail || problem.message
  const fallback = { 401: '登录已失效，请重新登录。', 403: '当前账号无权执行此操作。',
    404: '记录不存在或不可见。', 409: '数据已变更，请刷新后重试。', 413: '文件超过服务允许的大小。' }
  const error = new Error(errors[reason] || fallback[response.status] || reason || ('请求失败，HTTP ' + response.status))
  error.status = response.status
  throw error
}

export async function api(path, options) {
  const response = await request(path, options)
  return response.status === 204 ? null : response.json()
}
