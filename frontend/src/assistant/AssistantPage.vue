<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { useConversation } from './useConversation.js'
import './assistant.css'
import MessageComposer from './MessageComposer.vue'
import ConversationTurn from './ConversationTurn.vue'

const props = defineProps({ user: { type: Object, required: true } })
const { threads, threadId, turns, phase, error, historyError, openThread, newThread, refreshThreads, send, resume } = useConversation(props.user)
const examples = [
  '单一持仓集中度怎么算？请列出制度依据。',
  '持仓权重刚好等于限额，算超限吗？',
  '谁可以审批我提交的复核报告？'
]
const transcript = ref(null)
const followBottom = ref(true)
const historyOpen = ref(false)
const composer = ref(null)
const threadTitle = computed(() => threads.value.find(item => item.id === threadId.value)?.title || turns.value[0]?.question)
const active = computed(() => turns.value.at(-1))
const subject = computed(() => turns.value.find(row => row.investigation)?.investigation.selection)
const waiting = computed(() => ['PAUSED', 'QUEUED', 'RUNNING'].includes(active.value?.state))
const canResume = computed(() => phase.value === 'idle' && waiting.value)
function scrollToLatest() {
  const el = transcript.value
  if (el) el.scrollTop = el.scrollHeight
  followBottom.value = true
}
function onScroll() {
  const el = transcript.value
  if (el) followBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 48
}
function choose(id) {
  historyOpen.value = false
  if (phase.value === 'submitting' || (id && id === threadId.value && phase.value !== 'load-error')) return
  followBottom.value = true
  composer.value?.clear()
  if (id) void openThread(id)
  else newThread()
}
function submit(draft, accepted) {
  void send(draft, () => {
    followBottom.value = true
    accepted?.()
  })
}
function continueAnswer(row) {
  if (row !== active.value || phase.value !== 'idle' || row.state !== 'DONE') return
  submit({ question: '继续生成', continueFrom: row.runId, agent: 'assistant' })
}
// 阅读旧消息时保留位置。只有原本停在底部才跟随新片段。
watch(() => [turns.value.length, active.value?.answer, active.value?.step, active.value?.state, active.value?.widget], async () => {
  if (followBottom.value) { await nextTick(); if (followBottom.value) scrollToLatest() }
}, { flush: 'post' })
</script>

<template>
  <header class="page-head chat-heading">
    <h1>研究助手</h1>
    <div class="actions">
      <button class="history-toggle" :aria-expanded="historyOpen" aria-controls="thread-history" @click="historyOpen = !historyOpen">会话记录</button>
      <button :disabled="phase === 'submitting'" @click="choose(null)">＋ 新会话</button>
    </div>
  </header>
  <div class="chat-layout">
    <aside id="thread-history" class="thread-history" :class="{ 'history-open': historyOpen }">
      <div class="section-head"><h2>会话记录</h2><button class="link" @click="refreshThreads">刷新</button></div>
      <p v-if="historyError" class="error" role="alert">{{ historyError }}</p>
      <p v-else-if="!threads.length" class="muted">暂无会话记录</p>
      <button v-for="item in threads" :key="item.id" :title="item.title" class="thread-choice" :aria-current="item.id === threadId ? 'true' : undefined"
        :disabled="phase === 'submitting'" @click="choose(item.id)">{{ item.title }}</button>
    </aside>
    <section class="chat-surface" aria-label="研究对话">
      <header class="conversation-title" :title="threadTitle">{{ threadTitle || '新会话' }}</header>
      <div ref="transcript" class="transcript" tabindex="0" aria-label="对话内容" @scroll.passive="onScroll">
        <div v-if="phase === 'loading'" class="conversation-empty" role="status">正在读取对话…</div>
        <div v-else-if="phase === 'load-error'" class="conversation-empty">
          <button @click="choose(threadId)">重新读取会话</button>
        </div>
        <div v-else-if="!turns.length" class="conversation-empty">
          <h2>今天想核对什么？</h2>
          <p class="muted">研究持仓变化，请从<a href="#review">持仓复核</a>选择报告和历史基准，再带入两期估值与制度原文。</p>
          <button v-for="example in examples" :key="example" class="suggestion" @click="composer?.useExample(example)">
            {{ example }}<span aria-hidden="true">↗</span>
          </button>
        </div>
        <ConversationTurn v-for="row in turns" :key="row.runId" :turn="row"
          :can-continue="row === active && phase === 'idle'" @continue="continueAnswer(row)" />
      </div>
      <div class="conversation-footer">
        <button v-if="!followBottom && turns.length" class="link" @click="scrollToLatest">跳到最新消息 ↓</button>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <button v-if="canResume" @click="resume">继续接收回复</button>
        <div v-if="subject" class="actions">
          <small>{{ subject.current.portfolio }} · {{ subject.change.instrument }} · {{ subject.previous.asOf }} → {{ subject.current.asOf }}</small>
          <button class="link" :disabled="phase !== 'idle' || waiting" @click="composer?.useExample('如果仍沿用基准期的限额，本次判定会改变吗？')">按原限额复算</button>
          <button class="link" :disabled="phase !== 'idle' || waiting" @click="composer?.useExample('适用制度对报备时限、审批人和例外情况有哪些要求？逐项列明条款。')">追问报备与审批</button>
        </div>
        <MessageComposer ref="composer" :disabled="phase !== 'idle' || waiting" :focused="!!subject" :phase="phase" @send="submit" />
      </div>
    </section>
  </div>
</template>
