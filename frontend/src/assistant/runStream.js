// 仅在本标签页记住当前会话编号，按账号和租户隔离，不持久化问题、答案和附件。
export function threadStorageKey(user) {
  return 'ledgerlens.thread.' + JSON.stringify([user.tenant, user.user])
}

function retryable(error) {
  return error instanceof TypeError || [429, 502, 503, 504].includes(error.status)
}

function backoff(ms, signal) {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort)
      resolve()
    }, ms)
    function abort() {
      clearTimeout(timer)
      reject(signal.reason)
    }
    signal.addEventListener('abort', abort, { once: true })
  })
}

// 游标是 PostgreSQL 的 bigint。用原始字符串发回服务端，避免转成 JS Number 后丢失精度。
async function receive(path, row, signal, request, onEvent) {
  const response = await request(path + '/events', {
    headers: { Accept: 'text/event-stream', 'Last-Event-ID': row.cursor }, signal
  })
  if (!response.headers.get('content-type')?.toLowerCase().startsWith('text/event-stream') || !response.body) {
    throw new Error('服务器未返回事件流，请检查 /v2/ 的代理配置。')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) return 'closed'
      buffer += decoder.decode(value, { stream: true })
      let boundary
      while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
        const lines = buffer.slice(0, boundary.index).split(/\r?\n/)
        buffer = buffer.slice(boundary.index + boundary[0].length)
        const data = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5)).join('\n')
        if (!data) continue
        const id = lines.find(line => line.startsWith('id:'))?.slice(3).trim()
        if (!id || !/^\d+$/.test(id)) throw new Error('事件缺少有效游标，请重新打开会话。')
        if (BigInt(id) <= BigInt(row.cursor)) continue
        const event = JSON.parse(data)
        signal.throwIfAborted()
        onEvent(event)
        row.cursor = id
        if (event.type === 'RUN_FINISHED') return 'DONE'
        if (event.type === 'RUN_ERROR') return 'FAILED'
        if (event.type === 'STATE_DELTA' && event.delta?.some(op =>
          op.path === '/state' && op.value === 'PAUSED')) return 'PAUSED'
      }
    }
  } finally {
    try { await reader.cancel() } finally { reader.releaseLock() }
  }
}

// 一轮可能有多条模型消息。网关收尾时另发一条完整答案，在正文到达时替换预览。
function updateAnswer(row, event) {
  const { type, messageId, name } = event
  if (type === 'TEXT_MESSAGE_CONTENT') {
    if (messageId === row.runId + '-final' && !row.messages.has(messageId)) row.messages.clear()
    row.messages.set(messageId, (row.messages.get(messageId) || '') + event.delta)
  } else if (type === 'TEXT_MESSAGE_END' && messageId === row.runId + '-final') {
    if (row.messages.has(messageId)) return
    row.messages.clear()
  } else if (type === 'MESSAGES_SNAPSHOT') {
    const replies = (event.messages || []).filter(m => m.role === 'assistant' && typeof m.content === 'string')
    if (!replies.length) return
    row.messages.clear()
    for (const reply of replies) row.messages.set(reply.id, reply.content)
  } else if (type === 'CUSTOM' && (name === 'execution_attempt' || name === 'resumed')) {
    row.messages.clear()
  } else return
  row.answer = [...row.messages.values()].join('\n\n')
}

// 断线后通过已确认的事件游标续读，避免再次提交任务。
export async function followRun(row, signal, request, onEvent, onConnection) {
  const path = '/v2/runs/' + encodeURIComponent(row.runId)
  let failures = 0
  while (true) {
    signal.throwIfAborted()
    try {
      if (!row.paused) {
        const result = await receive(path, row, signal, request, event => {
          updateAnswer(row, event)
          onEvent(event)
          failures = 0
        })
        if (result === 'DONE' || result === 'FAILED') return { status: result }
        row.paused = result === 'PAUSED'
      }
      // 可能读到历史暂停帧，先确认当前状态。等待复核期间释放 SSE 连接和服务端名额。
      const state = await (await request(path, { signal })).json()
      signal.throwIfAborted()
      if (state.status === 'PAUSED') {
        row.paused = true
        failures = 0
        onConnection('paused')
        do { await backoff(10000, signal) } while (document.hidden)
        continue
      }
      if (row.paused) {
        row.paused = false
        onConnection('connecting')
        continue
      }
      if (state.status === 'DONE' || state.status === 'FAILED') return state
    } catch (error) {
      if (signal.aborted || !retryable(error)) throw error
    }
    if (++failures >= 5) throw new Error('连接已中断。可从已收到的位置继续接收。')
    onConnection('reconnecting')
    await backoff(Math.min(4000, 300 * 2 ** failures), signal)
  }
}
