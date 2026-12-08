<script setup>
// 对话持久化在后端。离开页面只断开订阅，再次打开会话可继续读取在途任务。
import { onMounted, onUnmounted, ref } from 'vue'
import { api } from '../shared/http.js'
import { followRun } from './events.js'
const threads = ref([])
const thread = ref(null)
const turns = ref([])
const question = ref('')
const workflow = ref('')
const snapshot = ref('')
const file = ref(null)
const fileInput = ref(null)
const busy = ref(false)
const error = ref('')
const historyError = ref('')
const log = ref([])
const widget = ref(null)
const todos = ref([])
const live = new AbortController()
const signal = live.signal
let pending = null
let todoQuery = 0
onUnmounted(() => live.abort())

async function refreshThreads() {
  try { threads.value = await api('/v2/threads', { signal }); historyError.value = '' }
  catch (e) { if (!signal.aborted) historyError.value = e.message }
}
onMounted(refreshThreads)
function reset() {
  thread.value = null
  turns.value = []
  log.value = []
  widget.value = null
  todos.value = []
  todoQuery++
  pending = null
  question.value = workflow.value = snapshot.value = error.value = ''
  file.value = null
  if (fileInput.value) fileInput.value.value = ''
}
async function loadTodos(id) {
  const seq = ++todoQuery
  try {
    const flow = await api('/v1/flows/' + id, { signal })
    if (seq === todoQuery) todos.value = flow.todoList || []
  } catch (e) { if (!signal.aborted && seq === todoQuery) log.value.push(e.message) }
}
async function listen(row) {
  const parts = new Map()
  const state = await followRun(row.runId, signal, event => {
    if (event.type === 'TEXT_MESSAGE_START' && event.messageId === row.runId + '-final') parts.clear()
    if (event.type === 'TEXT_MESSAGE_CONTENT') {
      parts.set(event.messageId, (parts.get(event.messageId) || '') + event.delta)
      row.answer = [...parts.values()].join('\n\n')
    } else if (event.type === 'MESSAGES_SNAPSHOT') {
      const answers = (event.messages || []).filter(item => item.role === 'assistant')
      if (answers.length) {
        parts.clear()
        for (const item of answers) parts.set(item.id, item.content)
        row.answer = [...parts.values()].join('\n\n')
      }
    } else if (event.type === 'STEP_STARTED') log.value.push('开始步骤 · ' + event.stepName)
    else if (event.type === 'TOOL_CALL_START') log.value.push('调用工具 · ' + event.toolCallName)
    else if (event.type === 'CUSTOM') {
      if (event.name === 'widget') widget.value = event.value
      if (event.name === 'intent') log.value.push('识别意图 · ' + event.value.intent)
      if (event.name === 'approval_requested') log.value.push('已提交独立审批 · ' + event.value.approvalId)
      if (event.name === 'flow' && event.value.phase === 'TODO_CHANGED') loadTodos(row.runId)
    }
  })
  row.state = state.status
  if (state.text) row.answer = state.text
  if (state.status === 'FAILED') error.value = '本次任务执行失败，可查看执行记录。'
}

async function openThread(id) {
  if (busy.value) return
  busy.value = true
  reset()
  try {
    const rows = await api('/v2/threads/' + id, { signal })
    thread.value = id
    turns.value = rows.reverse()
    const last = turns.value.at(-1)
    if (last && ['QUEUED', 'RUNNING'].includes(last.state)) await listen(last)
  } catch (e) { if (!signal.aborted) error.value = e.message }
  finally { busy.value = false }
}

async function send() {
  if (busy.value || !question.value.trim()) return
  busy.value = true
  error.value = ''
  try {
    const text = question.value.trim()
    const signature = JSON.stringify([thread.value, text, workflow.value.trim(), snapshot.value.trim()])
    // 提交成功但响应丢失时，保留相同的 runId 和文档编号，避免重试生成第二轮对话。
    if (pending?.signature !== signature || pending.file !== file.value) {
      pending = { signature, file: file.value, id: crypto.randomUUID(), documents: [] }
    }
    if (file.value && !pending.documents.length) {
      const body = new FormData()
      body.append('file', file.value)
      pending.documents.push((await api('/v2/documents', { method: 'POST', body, signal })).id)
    }
    const ticket = await api('/v2/runs', { method: 'POST', signal, json: {
      runId: pending.id, threadId: thread.value, question: text, workflow: workflow.value.trim() || null,
      snapshotId: snapshot.value.trim() || null, documents: pending.documents,
      controls: [{ id: 'exposure', kind: 'bar', label: '头寸占比', choices: [] }]
    } })
    pending = null
    thread.value = ticket.threadId
    turns.value.push({ runId: ticket.runId, question: text, answer: '', state: 'RUNNING' })
    question.value = ''
    file.value = null
    fileInput.value.value = ''
    log.value = []; widget.value = null; todos.value = []; todoQuery++
    await refreshThreads()
    await listen(turns.value.at(-1))
  } catch (e) { if (!signal.aborted) error.value = e.message }
  finally { busy.value = false }
}
</script>
<template>
  <header class="page-head"><div><h1>研究助手</h1><p>查询制度、引用材料，在同一会话里继续追问。</p></div>
    <button :disabled="busy" @click="reset">＋ 新会话</button></header>
  <div class="split"><aside class="panel list-pane">
    <div class="section-head"><h2>会话记录</h2><button class="link" :disabled="busy" @click="refreshThreads">刷新</button></div>
    <p v-if="historyError" class="error">{{ historyError }}</p><p v-else-if="!threads.length" class="empty">暂无历史会话。</p>
    <button v-for="item in threads" :key="item.id" class="list-row" :aria-pressed="item.id === thread" :disabled="busy" @click="openThread(item.id)">{{ item.title }}</button>
  </aside>
  <section class="panel stack"><h2>研究对话</h2>
    <div v-if="!turns.length" class="prompt"><p>可以从一条制度问题开始</p><button @click="question = '单一持仓集中度按什么口径计算？请列出制度依据。'">单一持仓集中度按什么口径计算？</button></div>
    <article v-for="row in turns" :key="row.runId" class="turn"><small>研究员</small><p>{{ row.question }}</p><small>澄衡</small>
      <p class="reply">{{ row.answer || (busy ? '正在处理…' : '尚无答复') }}</p>
      <p v-if="row.state === 'PAUSED'" class="notice">任务已暂停，可将运行编号交给复核员：{{ row.runId }}</p>
      <button v-if="row === turns.at(-1) && !busy && ['PAUSED','RUNNING','QUEUED'].includes(row.state)" @click="openThread(thread)">刷新任务进度</button>
    </article>
    <figure v-if="widget?.rows?.length"><figcaption>{{ widget.caption }}</figcaption>
      <div v-for="(row, i) in widget.rows" :key="i" class="bar-row"><span>{{ row.label }}</span>
        <meter min="0" :max="Math.max(1, ...widget.rows.map(item => Math.abs(item.value)))" :value="Math.abs(row.value)"></meter><b>{{ row.value }}</b></div></figure>
    <details v-if="log.length || todos.length"><summary>本轮执行记录</summary>
      <ol><li v-for="(line, i) in log" :key="i">{{ line }}</li></ol>
      <ul><li v-for="todo in todos" :key="todo.ordinal">{{ todo.title }} · {{ todo.status }}</li></ul></details>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <form @submit.prevent="send"><fieldset class="stack" :disabled="busy">
      <label>研究问题<textarea v-model="question" required maxlength="3000" rows="3" placeholder="输入研究问题或追加说明"></textarea></label>
      <details><summary>关联材料与工作流</summary><div class="stack">
        <label>参考文档<input ref="fileInput" type="file" @change="file = $event.target.files[0] || null"></label>
        <label>持仓快照编号<input v-model="snapshot" placeholder="可从复核报告的估值依据中复制"></label>
        <label>工作流标识<input v-model="workflow" maxlength="80" placeholder="留空使用默认助手"></label>
      </div></details>
      <div><button class="primary" :disabled="!question.trim() || turns.at(-1)?.state === 'PAUSED'">{{ busy ? '处理中…' : '发送问题' }}</button></div>
    </fieldset></form>
  </section></div>
</template>
