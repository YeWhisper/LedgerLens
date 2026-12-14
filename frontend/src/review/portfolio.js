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

export async function submitPortfolio(user, snapshot, signal, workflow = 'HOLDINGS_REVIEW') {
  const key = 'ledgerlens.workbench.pending.' + JSON.stringify([user.tenant, user.user])
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(snapshot)))
  const signature = Array.from(new Uint8Array(hash)).join('.') + (workflow === 'HOLDINGS_REVIEW' ? '' : '.' + workflow)
  let pending = JSON.parse(sessionStorage.getItem(key) || 'null')
  // 创建快照与提交检查是两个请求。网络中断后重用两个编号，只保存指纹，不缓存持仓明细。
  if (pending?.signature !== signature) {
    pending = { signature, snapshotId: crypto.randomUUID(), requestKey: crypto.randomUUID() }
    sessionStorage.setItem(key, JSON.stringify(pending))
  }
  await api('/v1/snapshots/' + pending.snapshotId, { method: 'PUT', json: snapshot, signal })
  const run = await api('/v1/runs', { method: 'POST', signal, headers: { 'Idempotency-Key': pending.requestKey },
    json: { snapshotId: pending.snapshotId, workflow, question: '请汇总组合市值并检查持仓集中度' } })
  sessionStorage.removeItem(key)
  return run.id
}
