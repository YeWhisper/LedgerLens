<script setup>
// 编辑一个层级的意图节点。逐层返回新数组，同时保留草稿中未显示的优先级等扩展字段。
const props = defineProps({ nodes: { type: Array, required: true } })
const emit = defineEmits(['update'])
function change(index, patch) {
  emit('update', props.nodes.map((node, i) => i === index ? { ...node, ...patch } : node))
}
function add() { emit('update', [...props.nodes, { id: '', terms: [], skills: [] }]) }
function words(text) { return text.split(/[,，]/).map(value => value.trim()).filter(Boolean) }
</script>
<template>
  <div class="intent-branch">
    <div v-for="(node, i) in nodes" :key="i" class="intent-node">
      <div class="form-grid"><label>意图名<input :value="node.id" @change="change(i, { id: $event.target.value.trim() })"></label>
        <label>关键词（逗号分隔）<input :value="(node.terms || []).join(', ')" @change="change(i, { terms: words($event.target.value) })"></label>
        <label>技能（逗号分隔）<input :value="(node.skills || []).join(', ')" @change="change(i, { skills: words($event.target.value) })"></label></div>
      <div class="actions"><button type="button" @click="change(i, { children: [...(node.children || []), { id: '', terms: [], skills: [] }] })">添加子意图</button>
        <button type="button" @click="emit('update', nodes.filter((_, index) => index !== i))">移除此节点</button></div>
      <IntentNodes v-if="node.children?.length" :nodes="node.children" @update="children => change(i, { children })" />
    </div>
    <button type="button" @click="add">添加同级意图</button>
  </div>
</template>
