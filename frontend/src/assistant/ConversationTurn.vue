<script>
import MarkdownIt from 'markdown-it'

const markdown = new MarkdownIt({ html: false, breaks: true })
</script>

<script setup>
import { computed, ref } from 'vue'
import ResearchEvidence from '../shared/ResearchEvidence.vue'
const props = defineProps({ turn: { type: Object, required: true }, canContinue: Boolean })
defineEmits(['continue'])
const limited = computed(() => props.turn.state === 'DONE' &&
  ['OUTPUT_LIMIT_REACHED', 'TEXT_LIMIT_REACHED'].includes(props.turn.answerEnd))
const answerHtml = computed(() => markdown.render(props.turn.answer))
const progress = computed(() => {
  const row = props.turn
  if (row.state === 'FAILED') return '执行失败'
  if (row.state === 'DONE') return row.answer || limited.value ? '' : '已结束，本轮没有正文。'
  if (row.connection === 'interrupted') return '接收已中断'
  if (row.connection === 'reconnecting') return '正在重新连接…'
  if (row.state === 'PAUSED') return '等待独立审批'
  if (row.step) return row.step
  if (row.state === 'QUEUED') return '已提交，正在排队…'
  return row.answer ? '正在回复…' : '正在生成回复…'
})
const copyStatus = ref('')
async function copyAnswer() {
  try {
    await navigator.clipboard.writeText(props.turn.answer)
    copyStatus.value = '已复制'
  } catch {
    copyStatus.value = '复制失败，请选择正文复制'
  }
}
const todoStatus = { TODO: '待处理', IN_PROGRESS: '进行中', DONE: '已完成', FAILED: '失败', SKIPPED: '已跳过' }
const maximum = computed(() => Math.max(1, ...(props.turn.widget?.rows || []).map(item => Math.abs(item.value))))
</script>
<template>
  <article class="chat-turn">
    <p class="user-message">{{ turn.question }}</p>
    <div class="answer">
      <div class="answer-byline"><strong>澄衡</strong><span v-if="progress" role="status">{{ progress }}</span>
        <button v-if="turn.answer && turn.state === 'DONE'" type="button" class="link" @click="copyAnswer" @blur="copyStatus = ''">{{ copyStatus || '复制回答' }}</button>
      </div>
      <div v-if="turn.answer && turn.investigation?.analysis" class="answer-text" style="white-space: pre-wrap">{{ turn.answer }}</div>
      <div v-else-if="turn.answer" class="answer-text" :class="{ streaming: turn.connection === 'live' && !turn.step && turn.state === 'RUNNING' }"
        v-html="answerHtml"></div>
      <p v-if="limited" class="notice" role="status">
        {{ turn.answerEnd === 'TEXT_LIMIT_REACHED' ? '回答达到单轮保存长度上限。' : '回答达到模型输出上限。' }}
        {{ turn.investigation ? '仅展示已核验的内容。' : '回答可能尚未写完。' }}
        <button v-if="canContinue" type="button" class="link" @click="$emit('continue')">继续生成</button>
      </p>
      <ResearchEvidence v-if="turn.investigation" :data="turn.investigation" :answer="turn.state === 'DONE' ? turn.answer : ''" />
      <p v-if="turn.connection === 'paused'" class="notice">请将运行编号交给复核员，审批后页面会自动继续。<br>运行编号　<code>{{ turn.runId }}</code></p>
      <figure v-if="turn.widget?.rows?.length" class="answer-chart">
        <figcaption>{{ turn.widget.caption }}</figcaption>
        <div v-for="(item, i) in turn.widget.rows" :key="i" class="bar-row"><span>{{ item.label }}</span>
          <meter min="0" :max="maximum" :value="Math.abs(item.value)"></meter><b>{{ item.value }}</b></div>
      </figure>
      <details v-if="turn.logs.length || turn.todos.length" class="turn-details">
        <summary>执行记录</summary><ol><li v-for="(line, i) in turn.logs" :key="i">{{ line }}</li></ol>
        <ul v-if="turn.todos.length"><li v-for="todo in turn.todos" :key="todo.ordinal">{{ todo.title }} · {{ todoStatus[todo.status] || todo.status }}</li></ul>
      </details>
    </div>
  </article>
</template>
