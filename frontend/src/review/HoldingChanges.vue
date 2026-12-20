<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../shared/http.js'
import { threadStorageKey } from '../assistant/runStream.js'
import ResearchEvidence from '../shared/ResearchEvidence.vue'

const props = defineProps({ id: { type: String, required: true }, user: { type: Object, required: true } })
const comparison = ref(null)
const selected = ref('')
const filter = ref('')
const search = ref('')
const question = ref('')
const evidence = ref(null)
const error = ref('')
const busy = ref('')
const live = new AbortController()
const signal = live.signal
let pending
const changes = computed(() => comparison.value?.changes || [])
const breaches = computed(() => changes.value.filter(c => c.risk === '新增超限').length)
const visible = computed(() => {
  const keyword = search.value.toUpperCase()
  const category = filter.value
  if (!keyword && !category) return changes.value
  return changes.value.filter(c => c.instrument.includes(keyword)
    && (!category || c.risk === category || c.movement === category))
})
const active = computed(() => visible.value.find(c => c.instrument === selected.value) || visible.value[0])
const defaultQuestion = computed(() => '请解释 ' + active.value?.instrument + ' 的权重和超限状态变化，分别按原限额与本期限额复算，核对两期适用制度，列出仍需确认的事项。')
const signed = value => !value.startsWith('-') && /[1-9]/.test(value) ? '+' + value : value

async function load(id) {
  if (busy.value) return
  busy.value = 'load'
  error.value = ''
  evidence.value = null
  try {
    comparison.value = await api('/v1/runs/' + props.id + '/changes' + (id ? '?baselineId=' + id : ''), { signal })
    selected.value = filter.value = search.value = question.value = ''
  } catch (e) {
    if (!signal.aborted) { comparison.value = null; error.value = e.message }
  } finally { busy.value = '' }
}

async function research(preview) {
  if (!active.value || busy.value) return
  busy.value = preview ? 'preview' : 'submit'
  error.value = ''
  const body = {
    focus: { runId: props.id, baselineId: comparison.value.previous.runId, instrument: active.value.instrument },
    question: question.value.trim() || defaultQuestion.value
  }
  try {
    if (preview) {
      evidence.value = await api('/v2/runs/research-preview', { method: 'POST', signal, json: body })
      return
    }
    const signature = JSON.stringify(body)
    if (pending?.signature !== signature) pending = { signature, id: crypto.randomUUID() }
    const ticket = await api('/v2/runs', { method: 'POST', signal, json: { ...body, runId: pending.id } })
    if (signal.aborted) return
    sessionStorage.setItem(threadStorageKey(props.user), ticket.threadId)
    location.hash = 'assistant'
  } catch (e) { if (!signal.aborted) error.value = e.message }
  finally { busy.value = '' }
}
function resetFocus() {
  evidence.value = null
  question.value = ''
  error.value = ''
}
onMounted(() => load())
onUnmounted(() => live.abort())
</script>

<template>
  <section class="changes" aria-label="跨期持仓研究">
    <div class="section-head">
      <h2>跨期持仓研究</h2>
      <button class="link" :disabled="!!busy" @click="load()">刷新基准</button>
    </div>
    <p v-if="busy === 'load'" class="muted" role="status">正在核对两期持仓…</p>
    <p v-else-if="comparison && !comparison.previous" class="muted">尚无可比基准。需要本人更早的同名、同币种报告，含总市值和集中度，且已由复核员签核。</p>
    <fieldset v-if="comparison?.previous" :disabled="!!busy" class="stack">
      <div class="actions">
        <label>已签核基准 · 最近 60 份
          <select :value="comparison.previous.runId" @change="load($event.target.value)">
            <option v-for="o in comparison.options" :key="o.runId" :value="o.runId">{{ o.asOf }} · {{ o.sourceRef }} · {{ o.runId.slice(0, 8) }}</option>
          </select>
        </label>
        <label>筛选变动<select v-model="filter" @change="resetFocus">
          <option value="">全部证券（{{ changes.length }}）</option>
          <option v-for="label in ['新增超限','持续超限','解除超限','新增','退出','市值增加','市值减少','市值不变']" :key="label">{{ label }}</option>
        </select></label>
        <label>证券代码<input v-model.trim="search" placeholder="搜索证券" @input="resetFocus"></label>
      </div>
      <div class="summary">
        <b :class="{ danger: breaches }">新增超限 {{ breaches }} 只</b>
        <span>限额 {{ comparison.previous.limitPct }}% → {{ comparison.current.limitPct }}%</span>
        <span>总市值 {{ comparison.previous.total }} → {{ comparison.current.total }} {{ comparison.current.currency }}</span>
      </div>
      <div v-if="active" class="table-wrap" tabindex="0">
        <table>
          <thead><tr><th>选择证券</th><th>基准权重</th><th>本期权重</th><th>变化 / 百分点</th><th>市值变化</th><th>限额检查</th></tr></thead>
          <tbody v-memo="[visible, active]"><tr v-for="c in visible" :key="c.instrument" :class="{ selected: c === active }">
            <th><button type="button" class="link" :aria-pressed="c === active" @click="selected = c.instrument; resetFocus()">{{ c.instrument }}</button></th>
            <td>{{ c.previousWeight }}%</td><td>{{ c.currentWeight }}%</td><td>{{ signed(c.deltaPoints) }}</td>
            <td>{{ signed(c.deltaValue) }} <small v-if="['新增', '退出'].includes(c.movement)">{{ c.movement }}</small></td>
            <td :class="{ danger: c.exceedsLimit }">{{ c.risk }}</td>
          </tr></tbody>
        </table>
      </div>
      <p v-else class="muted">没有匹配的证券，请调整筛选条件。</p>
      <template v-if="active">
        <div class="subject">
          <strong>{{ active.instrument }} · {{ active.movement }}</strong>
          <span>{{ active.previousValue }} → {{ active.currentValue }} {{ comparison.current.currency }}</span>
          <span>本期沿用基准限额将{{ active.exceedsPreviousLimit ? '超限' : '在限额内' }}，实际{{ active.exceedsLimit ? '超限' : '在限额内' }}。</span>
          <small>权重按原始精度判限。两期市值无法单独证明买卖或盈亏。</small>
        </div>
        <label>研究问题<textarea v-model="question" rows="2" maxlength="3000" :placeholder="defaultQuestion" @input="evidence = null"></textarea></label>
        <div class="actions">
          <button @click="research(true)">{{ busy === 'preview' ? '检索中…' : '查制度原文' }}</button>
          <button class="primary" @click="research(false)">{{ busy === 'submit' ? '正在提交…' : active.exceedsLimit ? '研究助手 · 为什么超限 →' : '带入研究助手 →' }}</button>
        </div>
        <small class="muted">留空使用框内问题。预览只查本地制度。发起研究时重新核对版本，获授权时另查参考行情，判限只用快照。</small>
        <ResearchEvidence v-if="evidence" :data="evidence" preview />
      </template>
    </fieldset>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.changes { margin-block: 1.25rem; padding-bottom: 1rem; border-bottom: 1px solid var(--line); }
fieldset { margin-top: .8rem; min-width: 0; grid-template-columns: minmax(0, 1fr); }
.actions label { min-width: 0; flex: 1 1 8rem; }
.actions label:first-child { flex-grow: 2; }
.table-wrap { max-height: 18rem; margin: 0; font-size: .85rem; }
thead th { position: sticky; top: 0; background: #f2f5f0; }
.selected, .subject { background: var(--pale); color: var(--brand); }
.selected th { box-shadow: inset 3px 0 var(--brand); }
.summary, .subject { display: flex; align-items: center; flex-wrap: wrap; gap: .4rem 1rem; font-size: .9rem; overflow-wrap: anywhere; }
.subject { padding: .85rem; border-radius: 5px; }
.subject small { flex-basis: 100%; color: var(--muted); }
</style>
