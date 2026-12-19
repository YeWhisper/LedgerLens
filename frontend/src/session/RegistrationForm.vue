<script setup>
import { ref } from 'vue'
import { api } from '../shared/http.js'
import NewPassword from './NewPassword.vue'

defineEmits(['back'])
const username = ref('')
const fullName = ref('')
const password = ref('')
const receipt = ref('')
const busy = ref(false)
const error = ref('')

async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await api('/v1/session/register', { method: 'POST',
      json: { username: username.value, fullName: fullName.value, password: password.value } })
    receipt.value = result.id
    password.value = ''
    fullName.value = ''
  } catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}
</script>

<template>
  <h2>{{ receipt ? '注册申请已提交' : '申请注册' }}</h2>
  <template v-if="receipt">
    <div class="notice stack" role="status">
      <p>工号 {{ username }} · 本次提交编号</p>
      <strong class="code">{{ receipt }}</strong>
      <p>请保存编号，并在 7 天内联系运营员核对工号、姓名和编号。审批通过后，用工号和刚才设置的密码登录。</p>
    </div>
    <p class="muted">重复提交不会覆盖已有账号或待审申请。若运营员查不到这个编号，请核对首次提交的编号。</p>
  </template>
  <template v-else>
    <p class="muted">提交后，请联系运营员线下核实身份。审批通过后即可登录。</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <form @submit.prevent="submit">
      <fieldset class="stack" :disabled="busy">
        <label>工号
          <input v-model.trim="username" name="username" autocomplete="username" required minlength="2" maxlength="48"
            autocapitalize="none" spellcheck="false" pattern="[a-zA-Z0-9][a-zA-Z0-9._\-]{1,47}" aria-describedby="employee-hint">
          <small id="employee-hint">2 至 48 位，字母或数字开头，可含点、下划线和短横线。字母不区分大小写。</small>
        </label>
        <label>真实姓名<input v-model.trim="fullName" name="name" autocomplete="name" required maxlength="80"></label>
        <NewPassword v-model="password" />
        <button class="primary">{{ busy ? '正在提交…' : '提交注册申请' }}</button>
      </fieldset>
    </form>
  </template>
  <button class="link" :disabled="busy" @click="$emit('back', username)">返回登录</button>
</template>
