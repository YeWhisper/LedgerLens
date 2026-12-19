<script setup>
import { nextTick, ref } from 'vue'
import { api } from '../shared/http.js'
import NewPassword from './NewPassword.vue'

const emit = defineEmits(['changed'])
const dialog = ref(null)
const visible = ref(false)
const current = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')

async function open() {
  visible.value = true
  await nextTick()
  dialog.value?.showModal()
}
function reset() {
  visible.value = false
  current.value = password.value = error.value = ''
}
defineExpose({ open })

async function change() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await api('/v1/session/password', { method: 'POST',
      json: { currentPassword: current.value, newPassword: password.value } })
    emit('changed')
  } catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}
</script>

<template>
  <dialog ref="dialog" class="panel" aria-labelledby="change-title" @close="reset" @cancel="busy && $event.preventDefault()">
    <form v-if="visible" class="stack" @submit.prevent="change">
      <h2 id="change-title">修改密码</h2>
      <p class="muted">保存后所有设备都需要重新登录。</p>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <fieldset :disabled="busy" class="stack">
        <label>当前密码<input v-model="current" type="password" autocomplete="current-password" maxlength="256" required></label>
        <NewPassword v-model="password" />
        <div class="actions">
          <button class="primary">{{ busy ? '正在保存…' : '保存并退出' }}</button>
          <button type="button" @click="dialog.close()">取消</button>
        </div>
      </fieldset>
    </form>
  </dialog>
</template>

<style scoped>
dialog { width: min(26rem, calc(100vw - 2rem)); color: inherit; }
dialog::backdrop { background: rgb(10 36 30 / 45%); }
</style>
