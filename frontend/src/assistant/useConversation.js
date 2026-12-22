import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { api, request } from '../shared/http.js'
import { toolName } from '../shared/toolNames.js'
import { followRun, threadStorageKey } from './runStream.js'

function toolLog(name) {
  return '调用工具 · ' + toolName(name)
}

function turn(data) {
  return { ...data, answer: data.answer || '', cursor: '0', connection: '', step: '',
    logs: (data.toolCallNames || []).map(toolLog), messages: new Map(), widget: null, todos: [], todoRevision: 0 }
}

export function useConversation(user) {
  const storageKey = threadStorageKey(user)
  const threads = ref([])
  const threadId = ref(null)
  const turns = ref([])
  const phase = ref('idle')
  const error = ref('')
  const historyError = ref('')
  const lifecycle = new AbortController()
  let selection = new AbortController()
  let threadQuery = 0
  let pending
  async function refreshThreads() {
    const query = ++threadQuery
    try {
      const list = await api('/v2/threads', { signal: lifecycle.signal })
      if (query === threadQuery) { threads.value = list; historyError.value = '' }
    } catch (e) {
      if (!lifecycle.signal.aborted && query === threadQuery) historyError.value = e.message
    }
  }
  function select(id) {
    selection.abort()
    selection = new AbortController()
    threadId.value = id
    if (!id) sessionStorage.removeItem(storageKey)
    turns.value = []
    error.value = ''
    phase.value = 'idle'
    pending = null
  }
  async function todos(row, signal) {
    const revision = ++row.todoRevision
    try {
      const flow = await api('/v1/flows/' + row.runId, { signal })
      if (!signal.aborted && revision === row.todoRevision) row.todos = flow.todoList || []
    } catch (e) {
      if (!signal.aborted && revision === row.todoRevision) row.logs.push(e.message)
    }
  }
  function apply(row, event, signal) {
    const { type, name, value } = event
    row.connection = 'live'
    if (type === 'TEXT_MESSAGE_CONTENT') {
      row.step = ''
      row.state = 'RUNNING'
    } else if (type === 'STEP_STARTED' || type === 'TOOL_CALL_START') {
      row.step = type === 'STEP_STARTED' ? '执行步骤 · ' + event.stepName : toolLog(event.toolCallName)
      row.logs.push(row.step)
    } else if (type === 'RUN_ERROR') {
      row.logs.push(event.message || '执行失败')
    } else if (type === 'CUSTOM') {
      if (name === 'execution_attempt' || name === 'resumed') {
        row.state = 'RUNNING'
        row.widget = null
        row.todoRevision++
        row.todos = []
        row.step = '正在处理'
      } else if (name === 'retry') {
        row.step = '等待后台重试'
      } else if (name === 'widget') row.widget = value
      // 入队事件先绑定两期证据，后续归因只补到当前轮，重连回放时也不会新增一轮对话。
      else if (name === 'holding_research') row.investigation = value
      else if (name === 'holding_analysis' && row.investigation) row.investigation.analysis = value
      else if (name === 'research_step') {
        row.step = value
        row.logs.push(value)
      }
      else if (name === 'intent') {
        row.answerEnd = value.answerEnd
        row.logs.push('识别意图 · ' + value.intent)
      }
      else if (name === 'gateway_warning') row.logs.push('网关提示，请复核输入')
      else if (name === 'approval_requested') row.logs.push('已提交审批 · ' + value.approvalId)
      else if (name === 'flow' && (value.phase === 'TODO_CHANGED' ||
        (row.todos.length && value.phase === 'CHECKPOINT_FINISHED'))) void todos(row, signal)
    }
  }
  async function listen(row, signal) {
    phase.value = 'receiving'
    row.connection = 'connecting'
    error.value = ''
    try {
      const state = await followRun(row, signal, request, event => apply(row, event, signal), status => {
        row.connection = status
        if (status === 'paused') row.state = 'PAUSED'
        else if (status === 'connecting') row.state = 'RUNNING'
      })
      if (signal.aborted) return
      row.state = state.status
      if (state.status === 'DONE') {
        row.answer = state.text ?? row.answer
        // 正常收尾沿用事件中的标记，断线后以运行状态接口的完整结果为准。
        if ('answerEnd' in state) row.answerEnd = state.answerEnd
      }
      row.messages.clear()
      row.step = ''
      row.connection = ''
    } catch (e) {
      if (!signal.aborted) { error.value = e.message; row.connection = 'interrupted' }
    } finally {
      if (!signal.aborted) phase.value = 'idle'
    }
  }
  async function openThread(id) {
    if (phase.value === 'submitting') return
    select(id)
    const signal = selection.signal
    phase.value = 'loading'
    try {
      const rows = await api('/v2/threads/' + id, { signal })
      if (signal.aborted) return
      sessionStorage.setItem(storageKey, id)
      turns.value = rows.reverse().map(turn)
      const last = turns.value.at(-1)
      if (last && ['QUEUED', 'RUNNING', 'PAUSED'].includes(last.state)) await listen(last, signal)
    } catch (e) {
      if (!signal.aborted) {
        phase.value = 'load-error'
        error.value = e.message
        if (e.status === 403 || e.status === 404) sessionStorage.removeItem(storageKey)
      }
    } finally {
      if (!signal.aborted && phase.value === 'loading') phase.value = 'idle'
    }
  }
  async function send(draft, accepted) {
    if (phase.value !== 'idle' || !draft.question.trim() ||
        ['QUEUED', 'RUNNING', 'PAUSED'].includes(turns.value.at(-1)?.state)) return
    const signal = selection.signal
    phase.value = 'submitting'
    error.value = ''
    const focused = turns.value.some(row => row.investigation)
    const { file, ...fields } = focused && !draft.continueFrom ? { question: draft.question, agent: 'assistant' } : draft
    try {
      const signature = JSON.stringify([threadId.value, fields])
      if (pending?.signature !== signature || pending.file !== file) {
        pending = { id: crypto.randomUUID(), signature, file, documents: [] }
      }
      if (file && !pending.documents.length) {
        const body = new FormData()
        body.append('file', file)
        pending.documents.push((await api('/v2/documents', { method: 'POST', body, signal })).id)
      }
      const ticket = await api('/v2/runs', { method: 'POST', signal, json: {
        ...fields, threadId: threadId.value, runId: pending.id, documents: pending.documents,
        controls: focused || fields.continueFrom ? [] : [{ id: 'exposure', kind: 'bar', label: '头寸占比', choices: [] }]
      } })
      if (signal.aborted) return
      pending = null
      threadId.value = ticket.threadId
      sessionStorage.setItem(storageKey, ticket.threadId)
      const row = reactive(turn({ runId: ticket.runId, question: fields.question, state: 'QUEUED' }))
      turns.value.push(row)
      accepted()
      void refreshThreads()
      await listen(row, signal)
    } catch (e) {
      if (!signal.aborted) error.value = e.message
    } finally {
      if (!signal.aborted) phase.value = 'idle'
    }
  }
  function resume() {
    const row = turns.value.at(-1)
    if (phase.value === 'idle' && row && ['RUNNING', 'PAUSED', 'QUEUED'].includes(row.state)) {
      void listen(row, selection.signal)
    }
  }
  onMounted(() => {
    void refreshThreads()
    const last = sessionStorage.getItem(storageKey)
    if (last && /^[0-9a-f-]{36}$/i.test(last)) void openThread(last)
  })
  onUnmounted(() => { selection.abort(); lifecycle.abort() })
  return { threads, threadId, turns, phase, error, historyError, refreshThreads, openThread, send, resume,
    newThread() { if (phase.value !== 'submitting') select(null) } }
}
