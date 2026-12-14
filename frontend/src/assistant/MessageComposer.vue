<script setup>
import { nextTick, ref } from 'vue'
const props = defineProps({ disabled: Boolean, focused: Boolean, phase: { type: String, required: true } })
const emit = defineEmits(['send'])
const question = ref('')
const snapshot = ref('')
const workflow = ref('')
const attachment = ref(null)
const input = ref(null)
const editor = ref(null)
const expanded = ref(false)
const fileError = ref('')
function clear() {
  question.value = snapshot.value = workflow.value = fileError.value = ''
  attachment.value = null
  expanded.value = false
  if (input.value) input.value.value = ''
}
function useExample(text) {
  if (props.disabled) return
  question.value = text
  nextTick(() => editor.value?.focus())
}
function chooseFile(event) {
  const file = event.target.files[0]
  fileError.value = ''
  attachment.value = file || null
  if (file && (!file.size || file.size > 12 * 1024 * 1024)) {
    fileError.value = '参考文档必须有内容且不超过 12 MB。'
    attachment.value = null
    event.target.value = ''
  }
}
function shortcut(event) {
  if ((event.ctrlKey || event.metaKey) && event.key === 'Enter' && !event.isComposing) {
    event.preventDefault()
    event.currentTarget.requestSubmit()
  }
}
function submit() {
  if (props.disabled || fileError.value || !question.value.trim()) return
  // 展开后再触发浏览器的校验提示，避免隐藏的快照或流程字段校验失败却看不到原因。
  if (!editor.value.form.checkValidity()) {
    expanded.value = true
    nextTick(() => editor.value?.form.reportValidity())
    return
  }
  emit('send', { question: question.value.trim(), workflow: workflow.value.trim() || null,
    snapshotId: snapshot.value.trim() || null, file: attachment.value }, () => {
    // 服务端已受理才清空问题和附件。快照与流程可在同一会话后续问题中继续使用。
    question.value = ''
    attachment.value = null
    if (input.value) input.value.value = ''
  })
}
defineExpose({ clear, useExample })
</script>
<template>
  <form class="composer" @submit.prevent="submit" @keydown="shortcut" novalidate>
    <label class="sr-only" for="research-question">研究问题</label>
    <textarea id="research-question" ref="editor" v-model="question" :disabled="phase === 'submitting'" rows="2" maxlength="3000"
      :placeholder="focused ? '继续追问这只证券和两期制度…' : '输入研究问题…'" required></textarea>
    <div class="composer-bar">
      <span v-if="focused" class="muted">已绑定两期报告</span>
      <button v-else type="button" class="link" :disabled="phase === 'loading'" :aria-expanded="expanded" @click="expanded = !expanded">关联材料{{ snapshot || workflow ? ' · 已关联' : '' }}{{ attachment ? ' · ' + attachment.name : '' }}</button>
      <small class="send-hint">Ctrl / ⌘ + Enter 发送</small>
      <button class="primary" :disabled="disabled || !!fileError || !question.trim()">{{ phase === 'submitting' ? '正在提交…' : '发送' }}</button>
    </div>
    <fieldset v-show="expanded && !focused" class="composer-options" :disabled="focused || phase === 'submitting'">
      <label>参考文档（最多 12 MB）<input ref="input" type="file" @change="chooseFile"></label>
      <label>快照编号<input v-model.trim="snapshot" placeholder="复核报告中的快照 ID" pattern="[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"></label>
      <label>工作流标识<input v-model.trim="workflow" maxlength="80" placeholder="默认助手" pattern="[A-Za-z][A-Za-z0-9._\-]{0,79}"></label>
    </fieldset>
    <p v-if="fileError" class="error" role="alert">{{ fileError }} <button type="button" class="link" @click="fileError = ''">不附文档</button></p>
  </form>
</template>
