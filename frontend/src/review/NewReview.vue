<script setup>
// 导入页负责录入和 CSV 校验，快照与任务的幂等提交由 portfolio.js 处理。
import { onUnmounted, reactive, ref } from 'vue'
import { parsePositions, submitPortfolio, today } from './portfolio.js'
const props = defineProps({ user: { type: Object, required: true } })
const emit = defineEmits(['close', 'submitted'])
const form = reactive({ portfolio: '', asOf: today(), currency: 'CNY', sourceRef: '', policyRef: '', limitPct: '30.00', csv: '' })
const busy = ref(false)
const workflow = ref('HOLDINGS_REVIEW')
const error = ref('')
const controller = new AbortController()
onUnmounted(() => controller.abort())
function example() {
  Object.assign(form, { portfolio: '稳健组合', asOf: today(), currency: 'CNY', sourceRef: '收盘估值表 A01',
    policyRef: '单一持仓集中度 §3.2', limitPct: '30.00', csv: '证券代码,市值\nAAA,300.04\nBBB,300.00\nCCC,399.96' })
  error.value = ''
}
async function fileChanged(event) {
  const input = event.target
  const file = input.files[0]
  if (!file) return
  try {
    if (file.size > 65536) throw new Error('CSV 文件不能超过 64 KB。')
    const text = await file.text()
    parsePositions(text)
    form.csv = text
    error.value = ''
  } catch (e) { error.value = e.message }
  finally { input.value = '' }
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const { csv, ...snapshot } = form
    // 百分比的范围在前端即时反馈，持仓金额和最终限额判断仍使用后端十进制计算。
    if (!snapshot.limitPct.trim() || Number(snapshot.limitPct) < 0.01 || Number(snapshot.limitPct) > 100) {
      throw new Error('单一持仓限额须在 0.01% 到 100% 之间。')
    }
    const id = await submitPortfolio(props.user, { ...snapshot, positions: parsePositions(csv) }, controller.signal, workflow.value)
    emit('submitted', id)
  } catch (e) { if (!controller.signal.aborted) error.value = e.message }
  finally { busy.value = false }
}
</script>
<template>
  <section class="panel">
    <div class="section-head"><h2>新建持仓复核</h2><button :disabled="busy" @click="emit('close')">返回报告</button></div>
    <form @submit.prevent="submit"><fieldset :disabled="busy" class="stack">
      <div class="form-grid">
        <label>组合名称<input v-model.trim="form.portfolio" required maxlength="80"></label>
        <label>估值日期<input v-model="form.asOf" type="date" :max="today()" required></label>
        <label>币种<input v-model.trim="form.currency" pattern="[A-Z]{3}" maxlength="3" required></label>
        <label>单一持仓限额（%）<input v-model="form.limitPct" inputmode="decimal" pattern="(100([.]0{1,2})?|([0-9]{1,2})([.][0-9]{1,2})?)" required></label>
        <label>估值来源<input v-model.trim="form.sourceRef" maxlength="120" required></label>
        <label>制度依据<input v-model.trim="form.policyRef" maxlength="80" placeholder="与已发布的制度编号一致" required></label>
      </div>
      <label>检查方式<select v-model="workflow">
        <option value="HOLDINGS_REVIEW">智能持仓检查 · 由模型选择工具</option>
        <option value="REVIEW_PACKET">标准复核包 · 固定核算总市值和集中度</option>
      </select></label>
      <small class="muted">跨期研究需两期报告都包含总市值和集中度。请保持组合名称、币种一致，并先签核基准期报告。</small>
      <label>持仓明细<textarea v-model="form.csv" rows="7" required placeholder="证券代码,市值"></textarea></label>
      <div class="actions"><label class="file">导入 CSV<input type="file" accept=".csv,text/csv" @change="fileChanged"></label><button type="button" @click="example">填入示例</button></div>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div><button class="primary">{{ busy ? '正在提交…' : '提交检查' }}</button></div>
    </fieldset></form>
  </section>
</template>
