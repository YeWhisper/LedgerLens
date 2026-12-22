<script setup>
// 草稿版本和线上版本各自独立。写操作携带读取时的 revision，由后端判定并发冲突。
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../shared/http.js'
import { names, examples } from './catalog.js'
import IntentNodes from './IntentNodes.vue'
import PolicyEditor from './PolicyEditor.vue'
import AssistantSettings from './AssistantSettings.vue'
const assets = ref([])
const filter = ref('')
const detail = ref(null)
const kind = ref('GATEWAY')
const key = ref('')
const draft = ref('')
const version = ref(null)
const baseline = ref(null)
const sample = ref('{}')
const preview = ref(null)
const action = ref('PUBLISH')
const percent = ref(100)
const reason = ref('')
const notice = ref('')
const error = ref('')
const busy = ref(false)
const live = new AbortController()
const signal = live.signal
onUnmounted(() => live.abort())
const visible = computed(() => assets.value.filter(asset => !filter.value || asset.type === filter.value))
const managed = computed(() => detail.value?.asset.source === 'HUB')
const creatingAssistant = ref(false)
const assistant = computed(() => creatingAssistant.value || (detail.value?.asset.type === 'AGENT' && key.value === 'assistant'))
const assistantDraft = computed(() => {
  if (!assistant.value) return null
  try { return readObject(draft.value) } catch { return null }
})
const unsaved = computed(() => assistant.value && detail.value &&
  draft.value !== pretty(detail.value.versions.find(v => v.version === detail.value.asset.latest).body))
const policy = computed(() => {
  if (kind.value !== 'KNOWLEDGE') return null
  try {
    const value = JSON.parse(draft.value)
    return value?.provider === 'LOCAL' && typeof value.policyRef === 'string' && Array.isArray(value.documents)
      && value.documents.every(doc => doc && typeof doc === 'object' && (doc.tags == null || Array.isArray(doc.tags)))
      ? value : null
  } catch { return null }
})
// JSON 编辑器与树编辑器共用同一份草稿。手工输入尚未成形时暂时隐藏树。
const intentTree = computed(() => {
  if (kind.value !== 'INTENT') return null
  try {
    const value = JSON.parse(draft.value)
    return Array.isArray(value?.nodes) && validNodes(value.nodes) ? value : null
  } catch { return null }
})
function validNodes(nodes) {
  return nodes.every(node => node && typeof node === 'object' &&
    (node.terms == null || Array.isArray(node.terms)) && (node.skills == null || Array.isArray(node.skills)) &&
    (node.children == null || (Array.isArray(node.children) && validNodes(node.children))))
}
const pretty = value => JSON.stringify(value, null, 2)
const base = '/v1/ops/assets'
const path = () => base + '/' + encodeURIComponent(kind.value) + '/' + encodeURIComponent(key.value.trim())
function blank() {
  creatingAssistant.value = false
  detail.value = null; key.value = ''; kind.value = 'GATEWAY'
  draft.value = pretty(examples.GATEWAY); version.value = baseline.value = null
  preview.value = null; sample.value = '{}'; reason.value = ''; notice.value = error.value = ''
  action.value = 'PUBLISH'; percent.value = 100
}
function newPolicy() {
  blank()
  kind.value = 'KNOWLEDGE'
  draft.value = pretty({ provider: 'LOCAL', requiredScopes: ['research'], policyRef: '', effectiveFrom: '',
    documents: [{ source: '', title: '', text: '', tags: [] }] })
}
async function editAssistant() {
  await refresh()
  const existing = assets.value.find(asset => asset.type === 'AGENT' && asset.key === 'assistant')
  if (existing) return open(existing)
  // 内置助手不限制技能清单，首次保存不能套用示例资产的工具和权限。
  blank()
  creatingAssistant.value = true
  kind.value = 'AGENT'
  key.value = 'assistant'
  draft.value = pretty({ systemPrompt: '依据授权技能与检索出处回答。需区分制度事实、概览与操作步骤。' })
}
async function perform(task) {
  if (busy.value) return
  busy.value = true; notice.value = error.value = ''
  try { await task() } catch (e) { if (!signal.aborted) error.value = e.message }
  finally { busy.value = false }
}
async function refresh() { assets.value = await api(base, { signal }) }
function select(data) {
  creatingAssistant.value = false
  detail.value = data
  kind.value = data.asset.type; key.value = data.asset.key
  version.value = data.asset.latest
  baseline.value = data.asset.stable !== data.asset.latest ? data.asset.stable : null
  draft.value = pretty(data.versions.find(item => item.version === version.value).body)
  preview.value = null; sample.value = '{}'; reason.value = ''
  action.value = 'PUBLISH'; percent.value = 100
}
async function open(asset) {
  const data = await api(base + '/' + encodeURIComponent(asset.type) + '/' + encodeURIComponent(asset.key), { signal })
  select(data)
  return data.asset
}
function readObject(raw) {
  let value
  try { value = JSON.parse(raw) } catch { throw new Error('JSON 格式有误，请检查引号、逗号和括号。') }
  if (value === null || Array.isArray(value) || typeof value !== 'object') throw new Error('请输入 JSON 对象。')
  return value
}
async function save() {
  const saved = await api(path() + '/versions', { method: 'POST', signal,
    json: { expectedRevision: detail.value?.asset.revision || 0, body: readObject(draft.value) } })
  const current = await open(saved)
  if (assistant.value && current.revision !== saved.revision) {
    throw new Error('草稿 v' + saved.latest + ' 已保存，其他运营员随后变更了配置。请核对版本后再发布。')
  }
  notice.value = '已保存草稿 v' + saved.latest
  await refresh()
}
async function trial() {
  preview.value = null
  preview.value = await api(path() + '/preview', { method: 'POST', signal,
    json: { version: version.value, baseline: baseline.value, input: readObject(sample.value) } })
}
async function deploy() {
  const revised = await api(path() + '/releases', { method: 'POST', signal, json: {
    expectedRevision: detail.value.asset.revision, action: action.value, version: action.value === 'DISABLE' ? null : version.value,
    percent: action.value === 'PUBLISH' ? percent.value : 100, reason: reason.value.trim()
  } })
  await open(revised)
  notice.value = '发布记录已写入，当前修订 ' + revised.revision
  await refresh()
}
blank()
onMounted(() => perform(refresh))
</script>
<template>
  <header class="page-head"><div><h1>配置运营</h1><p>保存配置草稿，预演已保存的版本，再按比例发布。</p></div>
    <div class="actions"><button :disabled="busy" @click="perform(editAssistant)">研究助手 · Agent 常用设置</button>
      <button :disabled="busy" @click="newPolicy">＋ 新建持仓制度</button>
      <button class="primary" :disabled="busy" @click="blank">＋ 新建资产</button></div></header>
  <div class="split"><aside class="panel list-pane">
    <div class="section-head"><h2>配置资产</h2><button class="link" :disabled="busy" @click="perform(refresh)">刷新列表</button></div>
    <label>类型<select v-model="filter"><option value="">全部类型</option><option v-for="(label, type) in names" :key="type" :value="type">{{ label }}</option></select></label>
    <p v-if="!visible.length" class="empty">{{ busy ? '正在读取…' : '暂无匹配资产。' }}</p>
    <button v-for="asset in visible" :key="asset.type + '/' + asset.key" class="list-row" :disabled="busy"
      :aria-pressed="detail?.asset.type === asset.type && detail?.asset.key === asset.key" @click="perform(() => open(asset))">
      <strong>{{ asset.key }}</strong><span>{{ names[asset.type] }} · {{ asset.stable ? '生效 v' + asset.stable : '未发布' }}</span></button></aside>
  <section class="panel stack">
    <div class="section-head"><h2>{{ assistant ? '研究助手 · Agent 常用设置' : detail ? key : '新建配置资产' }}</h2>
      <button v-if="assistant" class="link" :disabled="busy" @click="perform(editAssistant)">重读设置</button>
      <button v-else-if="detail" class="link" :disabled="busy" @click="perform(() => open(detail.asset))">重读版本</button></div>
    <p v-if="detail" class="meta">修订 {{ detail.asset.revision }} · 生效 {{ detail.asset.stable ?? '—' }} ·
      {{ detail.asset.candidate ? '灰度 v' + detail.asset.candidate + ' / ' + detail.asset.rollout + '%' : '无灰度版本' }}</p>
    <p v-if="managed" class="notice">该资产由远程技能目录维护。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p><p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <form @submit.prevent="perform(save)"><fieldset class="stack" :disabled="busy || managed">
      <div v-if="!assistant" class="form-grid"><label>资产类型<select v-model="kind" :disabled="!!detail" @change="draft = pretty(examples[kind])">
        <option v-for="(label, type) in names" :key="type" :value="type">{{ label }}</option></select></label>
        <label>资产标识<input v-model.trim="key" :disabled="!!detail" pattern="[a-zA-Z0-9][a-zA-Z0-9_.\-]{0,95}" required></label></div>
      <PolicyEditor v-if="policy" :policy="policy" @update="value => draft = pretty(value)" />
      <AssistantSettings v-if="assistantDraft" :draft="assistantDraft" :detail="detail" :assets="assets"
        @update="value => draft = pretty(value)" />
      <p v-else-if="assistant" class="error">请先修正 JSON 草稿，常用设置将自动恢复。</p>
      <details v-if="policy || assistant"><summary>配置草稿 · JSON</summary>
        <textarea v-model="draft" aria-label="配置草稿" class="code" rows="11" maxlength="56000" required spellcheck="false"></textarea>
      </details>
      <label v-else>配置草稿 · JSON<textarea v-model="draft" class="code" rows="11" maxlength="56000" required spellcheck="false"></textarea></label>
      <details v-if="intentTree"><summary>按意图节点编辑</summary>
        <IntentNodes :nodes="intentTree.nodes" @update="nodes => draft = pretty({ ...intentTree, nodes })" /></details>
      <div><button class="primary">{{ assistant ? '保存设置为草稿' : '保存新版本' }}</button></div>
    </fieldset></form>
    <template v-if="detail">
      <h3>版本预演与发布</h3>
      <p v-if="assistant" class="meta">预演按当前运营员的模型灰度分组检查所选版本，不调用模型。若智能体有权限要求，请在预演输入中填写模拟的 scopes。</p>
      <fieldset :disabled="busy" class="stack">
        <div class="form-grid"><label>操作版本<select v-model="version" @change="preview = null"><option v-for="v in detail.versions" :key="v.version" :value="v.version">v{{ v.version }} · {{ v.author }}</option></select></label>
          <label>比较基线<select v-model="baseline" @change="preview = null"><option :value="null">不比较</option><option v-for="v in detail.versions" :key="v.version" :value="v.version">v{{ v.version }}</option></select></label></div>
        <details><summary>查看所选版本内容</summary><pre>{{ pretty(detail.versions.find(v => v.version === version)?.body) }}</pre></details>
        <label>预演输入<textarea v-model="sample" class="code" rows="2" @input="preview = null"></textarea></label>
        <div><button @click="perform(trial)">执行预演</button></div>
        <pre v-if="preview">{{ pretty(preview) }}</pre>
      </fieldset>
      <p v-if="unsaved" role="status" class="notice">当前修改尚未保存。请先保存草稿或重读设置，再操作已保存版本。</p>
      <p v-else-if="assistant" class="meta">发布或回滚将应用所选版本的全部智能体配置。停用会关闭本租户研究助手。</p>
      <form v-if="!managed" @submit.prevent="perform(deploy)"><fieldset class="stack" :disabled="busy || !!unsaved">
        <div class="form-grid"><label>变更动作<select v-model="action"><option value="PUBLISH">发布</option><option value="ROLLBACK">回滚</option><option value="DISABLE">停用</option></select></label>
          <label v-if="action === 'PUBLISH'">发布比例（%）<input v-model.number="percent" type="number" min="1" max="100" required></label></div>
        <label>变更原因<input v-model.trim="reason" maxlength="300" required></label><div><button :disabled="!reason">确认{{ { PUBLISH: '发布', ROLLBACK: '回滚', DISABLE: '停用' }[action] }}</button></div>
      </fieldset></form>
      <details><summary>发布历史（{{ detail.releases.length }}）</summary><ol class="timeline">
        <li v-for="release in detail.releases" :key="release.revision">{{ release.action }} · {{ release.actor }} · {{ release.reason }}<small>{{ new Date(release.created).toLocaleString('zh-CN') }}</small></li></ol></details>
    </template>
  </section></div>
</template>
