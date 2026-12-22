<script setup>
import { computed, ref, watch } from 'vue'
import { api } from '../shared/http.js'

const props = defineProps({
  draft: { type: Object, required: true },
  detail: Object,
  assets: { type: Array, required: true }
})
const emit = defineEmits(['update'])
const models = ref(new Map())
const asset = computed(() => props.detail?.asset)
const disabled = computed(() => !asset.value?.stable && !!props.detail?.releases.length)
const body = (detail, version) => detail?.versions.find(item => item.version === version)?.body
const active = computed(() => {
  if (disabled.value) return []
  const { stable, candidate, rollout } = asset.value || {}
  const rows = [{ label: stable ? '稳定版 v' + stable : '内置设置', config: stable ? body(props.detail, stable) : {} }]
  if (candidate) rows.push({ label: '灰度 v' + candidate + ' · ' + rollout + '%', config: body(props.detail, candidate) })
  return rows
})

// 智能体和模型独立灰度，只取相关模型的发布版本，避免把最新模型草稿当作生效值。
const references = computed(() => {
  const keys = new Set([...active.value.map(row => row.config), props.draft].map(c => c?.model ?? 'default'))
  return props.assets.filter(a => a.type === 'MODEL' && a.stable && keys.has(a.key))
})
watch([() => props.detail, () => references.value.map(a => a.key + ':' + a.revision).join(',')],
  async (_, __, onCleanup) => {
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    models.value = new Map()
    await Promise.all(references.value.map(async ({ key }) => {
      try {
        const data = await api('/v1/ops/assets/MODEL/' + encodeURIComponent(key), { signal: controller.signal })
        if (!controller.signal.aborted) models.value.set(key, data)
      } catch {
        if (!controller.signal.aborted) models.value.set(key, null)
      }
    }))
  }, { immediate: true })

function describe(agent) {
  if (!agent) return ['未找到生效版本，请重读设置。']
  const key = agent.model ?? 'default'
  const detail = models.value.get(key)
  if (references.value.some(a => a.key === key) && !detail) {
    return [detail === null ? '模型配置读取失败，请重读设置。' : '正在读取模型配置…']
  }
  function summary(label, model) {
    if (!model) return label + ' · 未找到生效版本，请重读设置。'
    const ceiling = Math.min(model.maxTokens ?? 4096, 4096)
    const tokens = Math.min(agent.answerMaxTokens ?? ceiling, ceiling)
    const temperature = agent.answerTemperature ?? model.temperature ?? (model.modelName ? 0.2 : '提供方默认')
    const limit = agent.answerMaxTokens > ceiling ? '（受模型上限限制）' : ''
    const name = model.modelName ? label + '（' + model.modelName + '）' : label
    return name + ' · ' + tokens + ' Token' + limit + ' · 温度 ' + temperature
  }
  if (!detail?.asset.stable) return [summary('部署默认模型', {})]
  const { stable, candidate, rollout } = detail.asset
  const lines = [summary(key + ' v' + stable, body(detail, stable))]
  if (candidate) lines.push(summary(key + ' 灰度 v' + candidate + '（' + rollout + '%）', body(detail, candidate)))
  return lines
}

function change(field, input) {
  if (input.validity.badInput) return
  const next = { ...props.draft }
  if (input.value === '') delete next[field]
  else next[field] = input.valueAsNumber
  emit('update', next)
}
</script>
<template>
  <section class="stack">
    <div>
      <h3>当前生效</h3>
      <p v-if="disabled" class="notice">研究助手已停用，发布后才会恢复。</p>
      <div v-for="row in active" :key="row.label">
        <p v-for="line in describe(row.config)" :key="line">{{ row.label }} · {{ line }}</p>
      </div>
    </div>
    <div>
      <h3>编辑草稿{{ asset ? ' · 基于最新版本 v' + asset.latest : ' · 首次配置' }}</h3>
      <p class="meta">仅用于本租户研究助手的在线回答和续写，不改变共享模型、持仓检查或工作流的生成参数。智能体与模型各自按用户灰度。</p>
    </div>
    <div class="form-grid">
      <label>输出 Token 上限
        <input type="number" min="1" max="4096" step="1" placeholder="沿用模型上限"
          :value="draft.answerMaxTokens" @input="change('answerMaxTokens', $event.target)">
        <small>1–4096 的整数。留空沿用模型上限，缺省 4096。两者同时设置时取较小值。</small>
      </label>
      <label>回答温度
        <input type="number" min="0" max="2" step="any" placeholder="沿用模型温度"
          :value="draft.answerTemperature" @input="change('answerTemperature', $event.target)">
        <small>0–2，越低越稳定。留空沿用模型温度，已发布模型缺省 0.2，部署默认模型由提供方决定。</small>
      </label>
    </div>
    <div class="notice" aria-live="polite">
      <strong>按当前模型估算</strong>
      <p v-for="line in describe(draft)" :key="line">{{ line }}</p>
    </div>
    <p class="meta">保存只生成草稿。请在下方核对操作版本，填写变更原因并确认发布。命中发布范围的用户从下一次生成开始使用新设置，进行中的回答不变。</p>
  </section>
</template>
