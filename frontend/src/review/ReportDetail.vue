<script setup>
// 后端返回带版本的估值依据和审计记录。只轮询正在执行的报告，切换报告即停止。
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../shared/http.js'
import { statuses } from './portfolio.js'
import HoldingChanges from './HoldingChanges.vue'
const props = defineProps({ id: { type: String, required: true }, user: { type: Object, required: true } })
const emit = defineEmits(['changed'])
const path = '/v1/runs/' + props.id
const data = ref(null)
const error = ref('')
const reason = ref('')
const saving = ref(false)
const reading = ref(false)
const live = new AbortController()
let timer
const canReview = computed(() => data.value?.status === 'DRAFT' && data.value.owner !== props.user.user && props.user.scopes.includes('review'))
const eventNames = { ...statuses, SUBMITTED: '提交检查', CLAIMED: '开始检查', TOOL_EXECUTED: '执行工具',
  RETRY_SCHEDULED: '等待重试', LEASE_EXPIRED: '重新领取任务' }

async function reload() {
  if (reading.value || live.signal.aborted) return
  clearTimeout(timer)
  reading.value = true
  error.value = ''
  try {
    data.value = await api(path + '/workspace', { signal: live.signal })
    emit('changed', data.value)
    if (['QUEUED', 'RUNNING'].includes(data.value.status)) timer = setTimeout(reload, 1800)
  } catch (e) { if (!live.signal.aborted) error.value = e.message }
  finally { reading.value = false }
}
async function decide(decision) {
  if (!canReview.value || saving.value || reading.value || !reason.value.trim()) return
  saving.value = true
  try {
    const reviewed = await api(path + '/review', { method: 'POST', signal: live.signal, json: { decision, reason: reason.value.trim() } })
    if (live.signal.aborted) return
    // 审批已提交。即使后续刷新时间线失败，也不能让页面再次提交相同决定。
    data.value.status = reviewed.status
    emit('changed', reviewed)
    reason.value = ''
    await reload()
  } catch (e) { if (!live.signal.aborted) error.value = e.message }
  finally { saving.value = false }
}
onMounted(reload)
onUnmounted(() => { live.abort(); clearTimeout(timer) })
</script>
<template>
  <section class="panel detail">
    <div class="section-head"><h2>{{ data?.portfolio || '报告详情' }}</h2><button class="link" :disabled="reading || saving" @click="reload">刷新详情</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="!data && reading" class="empty">正在读取报告…</p>
    <template v-if="data">
      <p class="meta">{{ data.asOf }} · {{ data.owner }} <b class="badge">{{ statuses[data.status] || data.status }}</b></p>
      <div class="metrics"><div><small>组合总市值 · {{ data.currency }}</small><strong>{{ data.total ?? '待计算' }}</strong></div>
        <div><small>单一持仓限额</small><strong>{{ data.limitPct }}%</strong></div></div>
      <p v-if="data.message">{{ data.message }}</p>
      <HoldingChanges v-if="data.checked && data.total && data.owner === user.user && user.scopes.includes('research')
        && ['DRAFT', 'APPROVED'].includes(data.status)" :id="id" :user="user" />
      <div class="table-wrap"><table><caption>持仓明细</caption><thead><tr><th>证券</th><th>市值</th><th>权重</th><th>限额检查</th></tr></thead>
        <tbody v-memo="[data.holdings]"><tr v-for="p in data.holdings" :key="p.instrument"><th>{{ p.instrument }}</th><td>{{ p.marketValue }}</td>
          <td>{{ p.weightPct == null ? '—' : p.weightPct + '%' }}</td><td :class="{ danger: p.exceedsLimit }">{{ p.exceedsLimit == null ? '待检查' : p.exceedsLimit ? '超限' : '限额内' }}</td></tr></tbody></table></div>
      <details><summary>估值与制度依据</summary><dl><dt>估值来源</dt><dd>{{ data.sourceRef }}</dd><dt>制度条款</dt><dd>{{ data.policyRef }}</dd>
        <dt>导入人</dt><dd>{{ data.importedBy }}</dd><dt>快照编号</dt><dd>{{ data.snapshotId }}</dd><dt>检查要求</dt><dd>{{ data.question }}</dd></dl></details>
      <details><summary>执行记录（{{ data.events.length }}）</summary><ol v-memo="[data.events]" class="timeline"><li v-for="item in data.events" :key="item.seq">
        <strong>{{ eventNames[item.kind] || item.kind }}</strong> · {{ item.actor }}<small>{{ new Date(item.at).toLocaleString('zh-CN') }}</small>{{ item.detail }}</li></ol></details>
      <form v-if="canReview" class="stack approval" @submit.prevent="decide('APPROVE')">
        <label>复核意见<textarea v-model.trim="reason" maxlength="300" required rows="2"></textarea></label>
        <div class="actions"><button class="primary" :disabled="!reason || saving || reading">通过报告</button>
          <button type="button" :disabled="!reason || saving || reading" @click="decide('REJECT')">退回报告</button></div>
      </form>
    </template>
  </section>
</template>
