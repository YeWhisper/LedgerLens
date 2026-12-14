<script setup>
const props = defineProps({ policy: { type: Object, required: true } })
const emit = defineEmits(['update'])
function update(field, value) {
  const next = { ...props.policy, [field]: value }
  if (field === 'effectiveUntil' && !value) delete next.effectiveUntil
  emit('update', next)
}
function edit(index, field, value) {
  const docs = props.policy.documents.slice()
  docs[index] = { ...docs[index], [field]: value }
  update('documents', docs)
}
function tags(value) {
  return [...new Set(value.split(/[,，]/).map(tag => tag.trim()).filter(Boolean))]
}
</script>
<template>
  <div class="stack">
    <label>制度编号<input :value="policy.policyRef" required maxlength="80" placeholder="与估值报告中的制度依据完全一致"
      @input="update('policyRef', $event.target.value)" @change="update('policyRef', $event.target.value.trim())"></label>
    <div class="form-grid">
      <label>生效日期<input type="date" :value="policy.effectiveFrom" required @input="update('effectiveFrom', $event.target.value)"></label>
      <label>截止日期（含当天，可留空）<input type="date" :value="policy.effectiveUntil" :min="policy.effectiveFrom" @input="update('effectiveUntil', $event.target.value)"></label>
    </div>
    <small class="muted">发布后按制度编号和估值日期匹配。需要保留不同有效期时，请使用不同资产标识，避免生效区间重叠。</small>
    <section v-for="(doc, i) in policy.documents" :key="i" class="clause">
      <div class="section-head"><b>条款 {{ i + 1 }}</b>
        <button type="button" class="link" :disabled="policy.documents.length === 1" @click="update('documents', policy.documents.filter((_, n) => i !== n))">移除条款</button></div>
      <div class="form-grid">
        <label>条款编号<input :value="doc.source" required maxlength="120" @input="edit(i, 'source', $event.target.value)"></label>
        <label>标题<input :value="doc.title" required maxlength="120" @input="edit(i, 'title', $event.target.value)"></label>
      </div>
      <label>原文<textarea rows="4" :value="doc.text" required maxlength="1800" @input="edit(i, 'text', $event.target.value)"></textarea></label>
      <label>检索关键词（逗号分隔）<input :value="doc.tags?.join('，')" @change="edit(i, 'tags', tags($event.target.value))"></label>
    </section>
    <div><button type="button" @click="update('documents', [...policy.documents, { source: '', title: '', text: '', tags: [] }])">＋ 添加条款</button></div>
  </div>
</template>
<style scoped>
.clause { display: grid; gap: .6rem; min-width: 0; padding: .9rem; border: 1px solid var(--line); border-radius: 7px; }
</style>
