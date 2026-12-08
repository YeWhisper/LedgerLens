import { api, request } from '../shared/http.js'

// Bearer 认证需要自定义请求头，使用 fetch 读取 SSE。每处理完一整帧才移动游标。
async function consume(path, cursor, signal, onEvent) {
  const response = await request(path + '/events', { headers: { Accept: 'text/event-stream', 'Last-Event-ID': cursor.id }, signal })
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) return
      buffer += decoder.decode(value, { stream: true })
      let boundary
      while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
        const lines = buffer.slice(0, boundary.index).split(/\r?\n/)
        buffer = buffer.slice(boundary.index + boundary[0].length)
        const data = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5).trimStart()).join('\n')
        if (!data) continue
        const event = JSON.parse(data)
        onEvent(event)
        const id = lines.find(line => line.startsWith('id:'))
        if (id) cursor.id = id.slice(3).trim()
        if (event.type === 'RUN_FINISHED' || event.type === 'RUN_ERROR' ||
          (event.type === 'STATE_DELTA' && event.delta?.some(op => op.path === '/state' && op.value === 'PAUSED'))) return
      }
    }
  } finally {
    try { await reader.cancel() } finally { reader.releaseLock() }
  }
}

export async function followRun(id, signal, onEvent) {
  const path = '/v2/runs/' + id
  const cursor = { id: '0' }
  for (let attempt = 0; attempt < 5; attempt++) {
    signal.throwIfAborted()
    try {
      await consume(path, cursor, signal, onEvent)
      // 事件流有时限，正常断流也要查询持久化状态，尤其要区分等待审批和执行完成。
      const state = await api(path, { signal })
      if (['DONE', 'FAILED', 'PAUSED'].includes(state.status)) return state
    } catch (e) {
      if (signal.aborted || !(e instanceof TypeError)) throw e
    }
    await new Promise(resolve => setTimeout(resolve, 300 * (attempt + 1)))
  }
  throw new Error('事件连接已中断，可从会话记录重新连接该任务。')
}
