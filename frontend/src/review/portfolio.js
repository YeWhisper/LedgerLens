import { api } from '../shared/http.js'

export const statuses = {
  QUEUED: '排队中', RUNNING: '检查中', DRAFT: '待复核', APPROVED: '已通过',
  REJECTED: '已退回', FAILED: '检查失败', NEEDS_INPUT: '需补充信息'
}
export function today() {
  const now = new Date()
  return new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, 10)
}
export function parsePositions(csv) {
  const lines = csv.replace(/^\uFEFF/, '').trim().split(/\r?\n/)
  if (/^(证券代码|instrument)\s*,\s*(市值|marketValue)$/i.test(lines[0])) lines.shift()
  if (!lines.length || lines.length > 200) throw new Error('每次请提交 1 至 200 笔持仓。')
  const seen = new Set()
  return lines.map((line, i) => {
    const fields = line.split(',').map(value => value.trim())
    const [instrument, marketValue] = fields
    if (fields.length !== 2 || !/^[A-Z0-9._-]{1,32}$/.test(instrument)) throw new Error('第 ' + (i + 1) + ' 笔证券代码或分隔符有误。')
    if (!/^\d{1,16}(\.\d{1,2})?$/.test(marketValue) || !/[1-9]/.test(marketValue)) throw new Error('第 ' + (i + 1) + ' 笔市值须为正数，最多两位小数。')
    if (seen.has(instrument)) throw new Error('证券代码重复：' + instrument)
    seen.add(instrument)
    // 原样传十进制字符串，由 Java BigDecimal 计算；展示权重不会参与超限判断。
    return { instrument, marketValue }
  })
}

const pendingPrefix = user => 'ledgerlens.workbench.pending.' + JSON.stringify([user.tenant, user.user])

export function clearPendingPortfolios(user) {
  const prefix = pendingPrefix(user)
  for (let i = sessionStorage.length - 1; i >= 0; i--) {
    const key = sessionStorage.key(i)
    if (key === prefix || key?.startsWith(prefix + '.')) sessionStorage.removeItem(key)
  }
}

export async function submitPortfolio(user, snapshot, signal, workflow = 'HOLDINGS_REVIEW') {
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(snapshot)))
  signal?.throwIfAborted()
  const signature = Array.from(new Uint8Array(hash)).join('.') + (workflow === 'HOLDINGS_REVIEW' ? '' : '.' + workflow)
  const prefix = pendingPrefix(user)
  // 旧版本每人只有一条记录，先按其原签名迁移，即使本次提交的是另一份报告。
  const legacy = sessionStorage.getItem(prefix)
  if (legacy) {
    const previousKey = prefix + '.' + JSON.parse(legacy).signature
    if (!sessionStorage.getItem(previousKey)) sessionStorage.setItem(previousKey, legacy)
    sessionStorage.removeItem(prefix)
  }
  // 每份未确认请求独立保留两个编号，不缓存持仓明细。
  const key = prefix + '.' + signature
  let record = sessionStorage.getItem(key)
  if (!record) {
    record = JSON.stringify({ snapshotId: crypto.randomUUID(), requestKey: crypto.randomUUID() })
    sessionStorage.setItem(key, record)
  }
  const pending = JSON.parse(record)
  await api('/v1/snapshots/' + pending.snapshotId, { method: 'PUT', json: snapshot, signal })
  const run = await api('/v1/runs', { method: 'POST', signal, headers: { 'Idempotency-Key': pending.requestKey },
    json: { snapshotId: pending.snapshotId, workflow, question: '请汇总组合市值并检查持仓集中度' } })
  // 迟到的响应不能清掉同一签名下的新一轮提交。
  if (sessionStorage.getItem(key) === record) sessionStorage.removeItem(key)
  return run.id
}
