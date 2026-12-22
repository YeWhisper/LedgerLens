<script setup>
// 高风险工具的审批绑定具体运行和工具参数，与持仓报告的通过/退回分别记录。
import { onUnmounted, ref } from 'vue'
import { api } from '../shared/http.js'
import { toolName } from '../shared/toolNames.js'
const run = ref('')
const loaded = ref('')
const pending = ref([])
const reasons = ref({})
const error = ref('')
const busy = ref(false)
const live = new AbortController()
onUnmounted(() => live.abort())
const path = () => '/v1/runs/' + encodeURIComponent(run.value.trim()) + '/hitl'
async function refresh() {
  pending.value = await api(path(), { signal: live.signal })
  loaded.value = run.value
}
async function act(item, approved) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    if (item) await api(path() + '/' + item.id + '/decision', { method: 'POST', signal: live.signal,
      json: { approved, reason: reasons.value[item.id].trim() } })
    await refresh()
  } catch (e) { if (!live.signal.aborted) error.value = e.message }
  finally { busy.value = false }
}
function clear() { loaded.value = ''; pending.value = []; reasons.value = {}; error.value = '' }
</script>
<template>
  <details class="panel tool-approval"><summary>按运行编号复核工具调用</summary>
    <form class="actions" @submit.prevent="act()"><label>研究助手运行编号<input v-model.trim="run" :disabled="busy" required
      pattern="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}" @input="clear"></label>
      <button :disabled="busy">读取待办</button></form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="loaded && !pending.length" class="empty">该运行暂无待处理的审批。</p>
    <article v-for="item in pending" :key="item.id" class="stack approval">
      <strong>{{ toolName(item.tool) }}</strong>
      <code v-if="toolName(item.tool) !== item.tool">{{ item.tool }}</code>
      <small>截止 {{ new Date(item.expiresAt).toLocaleString('zh-CN') }}</small>
      <pre>{{ JSON.stringify(item.arguments, null, 2) }}</pre>
      <label>处理理由<input v-model.trim="reasons[item.id]" maxlength="300"></label>
      <div class="actions"><button :disabled="busy || !reasons[item.id]" @click="act(item, true)">同意执行</button>
        <button :disabled="busy || !reasons[item.id]" @click="act(item, false)">拒绝执行</button></div>
    </article>
  </details>
</template>
