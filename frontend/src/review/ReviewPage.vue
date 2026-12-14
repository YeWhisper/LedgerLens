<script setup>
// 列表按后端游标翻页。切换收件箱会取消旧查询，避免慢响应把另一组报告填回来。
import { computed, onUnmounted, ref, watch } from 'vue'
import { api } from '../shared/http.js'
import NewReview from './NewReview.vue'
import ReportDetail from './ReportDetail.vue'
import ToolApproval from './ToolApproval.vue'
import { statuses } from './portfolio.js'
const props = defineProps({ user: { type: Object, required: true }, initialRun: String })
const reviewer = props.user.scopes.includes('review')
const canCreate = computed(() => ['ingest', 'research'].every(scope => props.user.scopes.includes(scope)))
const inbox = ref(reviewer && !props.initialRun)
const creating = ref(false)
const rows = ref([])
const next = ref(null)
const selected = ref(null)
const error = ref('')
const loading = ref(false)
let query
async function load(append = false, preferred = selected.value) {
  const selectionAtStart = selected.value
  query?.abort()
  const current = new AbortController()
  query = current
  loading.value = true
  error.value = ''
  const params = new URLSearchParams({ inbox: String(inbox.value), limit: '25' })
  if (append && next.value) params.set('before', next.value)
  try {
    const page = await api('/v1/runs?' + params, { signal: current.signal })
    if (current.signal.aborted) return
    rows.value = append ? [...rows.value, ...page.items] : page.items
    next.value = page.next
    if (!append && selected.value === selectionAtStart) {
      const keepSelection = preferred && (!inbox.value || rows.value.some(row => row.id === preferred))
      selected.value = keepSelection ? preferred : rows.value[0]?.id || null
    }
  } catch (e) { if (!current.signal.aborted) error.value = e.message }
  finally { if (!current.signal.aborted) loading.value = false }
}
let justCreated = props.initialRun || null
watch(inbox, () => {
  rows.value = []
  next.value = null
  selected.value = justCreated
  justCreated = null
  load()
}, { immediate: true })
onUnmounted(() => query?.abort())
function submitted(id) {
  creating.value = false
  if (inbox.value) { justCreated = id; inbox.value = false }
  else { selected.value = id; load(false, id) }
}
function changed(detail) {
  const row = rows.value.find(item => item.id === detail.id)
  if (row) row.status = detail.status
  if (inbox.value && detail.status !== 'DRAFT') {
    rows.value = rows.value.filter(item => item.id !== detail.id)
    if (selected.value === detail.id) selected.value = rows.value[0]?.id || null
  }
}
</script>
<template>
  <header class="page-head"><div><h1>持仓复核</h1><p>查看估值依据，跟踪检查与人工复核进度。</p></div>
    <button v-if="canCreate && !creating" class="primary" @click="creating = true">＋ 新建复核</button></header>
  <NewReview v-if="creating" :user="user" @close="creating = false" @submitted="submitted" />
  <div v-else class="split">
    <section class="panel list-pane">
      <div class="section-head"><h2>报告列表</h2><button class="link" :disabled="loading" @click="load()">刷新</button></div>
      <div v-if="reviewer" class="tabs"><button :aria-pressed="inbox" @click="inbox = true">待我复核</button><button :aria-pressed="!inbox" @click="inbox = false">全部报告</button></div>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-if="!rows.length" class="empty">{{ loading ? '正在读取报告…' : (inbox ? '暂无待你复核的报告。' : '还没有可查看的报告。') }}</p>
      <button v-for="row in rows" :key="row.id" class="list-row" :aria-pressed="selected === row.id" @click="selected = row.id">
        <strong>{{ row.portfolio }}</strong><span>{{ row.asOf }} · {{ statuses[row.status] || row.status }}</span>
      </button>
      <button v-if="next" :disabled="loading" @click="load(true)">加载更多</button>
    </section>
    <ReportDetail v-if="selected" :key="selected" :id="selected" :user="user" @changed="changed" />
    <section v-else class="panel empty">选中一份报告可查看持仓和执行记录。</section>
  </div>
  <ToolApproval v-if="reviewer && !creating" />
</template>
