<script setup>
import { computed } from 'vue'
const props = defineProps({ data: { type: Object, required: true }, preview: Boolean, answer: String })
const selection = computed(() => props.data.selection)
const change = computed(() => selection.value.change)
const periods = computed(() => [
  { name: '基准期', period: selection.value.previous, policy: props.data.previous, value: change.value.previousValue, weight: change.value.previousWeight },
  { name: '本期', period: selection.value.current, policy: props.data.current, value: change.value.currentValue, weight: change.value.currentWeight }
])
// 只核对条号和期间是否出现在本轮检索结果中。具体解释仍需对照原文。
const unmatched = computed(() => {
  const sources = new Set(periods.value.flatMap(({ name, policy }) => policy.clauses.map(c => name + '·' + c.source)))
  const references = [...(props.answer || '').matchAll(/\[((?:基准期|本期)·[^\]\n]{1,120})\]/gu)]
  return references.some(match => !sources.has(match[1]))
})
</script>
<template>
  <section class="proof" aria-label="本轮研究依据">
    <strong>{{ selection.current.portfolio }} · {{ change.instrument }} · {{ change.risk }}</strong>
    <p>{{ change.previousWeight }}% → {{ change.currentWeight }}%　变动 {{ change.deltaPoints }} 个百分点</p>
    <p v-if="unmatched" class="warning" role="alert">回答中有条号与本轮检索结果不符，请以对应期间的原文为准。</p>
    <details v-for="{ name, period, policy, value, weight } in periods" :key="period.runId" :open="preview">
      <summary>{{ name }} {{ period.asOf }} · {{ period.policyRef }} · {{ policy.clauses.length ? policy.clauses.length + ' 条原文' : policy.status }}</summary>
      <p>市值 {{ value }} / 组合 {{ period.total }} {{ period.currency }} · 权重 {{ weight }}% · 限额 {{ period.limitPct }}%</p>
      <p class="muted">估值来源 {{ period.sourceRef }} · 取证时{{ period.status === 'APPROVED' ? '已签核' : '待复核' }}<br>
        <a v-if="!preview" :href="'#review/' + period.runId">打开{{ name }}报告</a><span v-else>报告</span> {{ period.runId }}<br>快照 {{ period.snapshotId }}</p>
      <p v-if="policy.asset">知识源 {{ policy.asset }} · v{{ policy.version }} · {{ policy.effectiveFrom }} 至 {{ policy.effectiveUntil || '长期有效' }}</p>
      <p v-if="!policy.clauses.length" class="warning">{{ policy.status }}，仅可核对估值数据。请确认制度编号、访问权限以及估值日对应的有效版本。</p>
      <blockquote v-for="clause in policy.clauses" :key="clause.source">
        <b>{{ clause.source }} · {{ clause.title }}</b>
        <span v-if="answer?.includes('[' + name + '·' + clause.source + ']')" class="badge">回答引用</span>
        <p>{{ clause.text }}</p>
      </blockquote>
    </details>
  </section>
</template>
<style scoped>
.proof { min-width: 0; margin-block: .65rem; border: 1px solid var(--line); border-radius: 7px; padding: .8rem 1rem .2rem; font-size: .88rem; overflow-wrap: anywhere; background: var(--paper); }
.proof p { margin: .35rem 0 .7rem; }
.proof a { color: var(--brand); font-weight: 600; }
.proof blockquote { margin: .75rem 0; border-left: 3px solid var(--brand); padding: .55rem .85rem; background: var(--pale); }
.proof blockquote p { white-space: pre-wrap; margin-bottom: 0; }
.warning { color: #924a18; }
</style>
