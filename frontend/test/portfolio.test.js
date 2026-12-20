import assert from 'node:assert/strict'
import test from 'node:test'
import { clearPendingPortfolios, submitPortfolio } from '../src/review/portfolio.js'

const alice = { tenant: 'bank-a', user: 'alice' }
const snapshot = { portfolio: 'A', positions: [{ instrument: 'AAA', marketValue: '300.04' }] }

function setup(t, lostResponses) {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage')
  const entries = new Map()
  Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, value: {
    get length() { return entries.size },
    key: i => [...entries.keys()][i] ?? null,
    getItem: key => entries.get(key) ?? null,
    setItem: (key, value) => entries.set(key, value),
    removeItem: key => entries.delete(key)
  } })
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'sessionStorage', previous)
    else delete globalThis.sessionStorage
  })
  const requests = []
  let snapshotPath
  t.mock.method(globalThis, 'fetch', async (path, { method, headers, body }) => {
    if (method === 'PUT') {
      snapshotPath = path
      return Response.json({})
    }
    assert.equal(path, '/v1/runs')
    const { snapshotId } = JSON.parse(body)
    assert.equal(snapshotPath, '/v1/snapshots/' + snapshotId)
    const requestKey = headers.get('Idempotency-Key')
    assert.ok(requestKey)
    requests.push({ snapshotId, requestKey })
    if (requests.length <= lostResponses) throw new Error('响应丢失')
    return Response.json({ id: 'run-' + requestKey })
  })
  return requests
}

test('A 响应丢失、B 成功后，重试 A 复用原快照和幂等键，成功后释放', async t => {
  const requests = setup(t, 1)
  await assert.rejects(submitPortfolio(alice, snapshot), /响应丢失/)
  await submitPortfolio(alice, { ...snapshot, portfolio: 'B' })
  assert.equal(sessionStorage.length, 1)
  await submitPortfolio(alice, snapshot)
  assert.notEqual(requests[0].snapshotId, requests[1].snapshotId)
  assert.notEqual(requests[0].requestKey, requests[1].requestKey)
  assert.deepEqual(requests[2], requests[0])
  assert.equal(sessionStorage.length, 0)
})

test('先提交另一份报告也能找回旧版未确认的编号', async t => {
  const requests = setup(t, 0)
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(snapshot)))
  const signature = Array.from(new Uint8Array(hash)).join('.')
  const original = { snapshotId: crypto.randomUUID(), requestKey: crypto.randomUUID() }
  sessionStorage.setItem('ledgerlens.workbench.pending.["bank-a","alice"]', JSON.stringify({ signature, ...original }))
  await submitPortfolio(alice, { ...snapshot, portfolio: 'B' })
  await submitPortfolio(alice, snapshot)
  assert.deepEqual(requests[1], original)
  assert.equal(sessionStorage.length, 0)
})

test('相同持仓按租户、用户和工作流隔离，登出仅清理当前用户', async t => {
  const requests = setup(t, 4)
  const bob = { ...alice, user: 'bob' }
  const other = { ...alice, tenant: 'bank-b' }
  for (const user of [alice, bob, other]) {
    await assert.rejects(submitPortfolio(user, snapshot), /响应丢失/)
  }
  await assert.rejects(submitPortfolio(alice, snapshot, undefined, 'REVIEW_PACKET'), /响应丢失/)
  assert.equal(new Set(requests.map(r => r.requestKey)).size, 4)
  clearPendingPortfolios(alice)
  assert.equal(sessionStorage.length, 2)
  await submitPortfolio(bob, snapshot)
  await submitPortfolio(other, snapshot)
  assert.deepEqual(requests.slice(4), requests.slice(1, 3))
  assert.equal(sessionStorage.length, 0)
})
