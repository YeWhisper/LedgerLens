<script setup>
import { ref, watch } from 'vue'

const password = defineModel({ required: true, type: String })
const confirmation = ref('')
const repeat = ref(null)
watch([password, confirmation], () => {
  repeat.value?.setCustomValidity(confirmation.value === password.value ? '' : '两次输入的密码不一致。')
})
</script>

<template>
  <label>新密码
    <input v-model="password" type="password" name="new-password" autocomplete="new-password"
      required minlength="15" maxlength="256" aria-describedby="password-hint">
    <small id="password-hint">15 至 128 个字符，建议使用一段独有的长口令。</small>
  </label>
  <label>确认新密码
    <input ref="repeat" v-model="confirmation" type="password" name="confirmation"
      autocomplete="new-password" required maxlength="256">
  </label>
</template>
