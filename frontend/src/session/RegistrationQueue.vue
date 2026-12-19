<script setup>
import { onMounted, ref } from 'vue'
import { api } from '../shared/http.js'

const items = ref([])
const query = ref('')
const selected = ref(null)
const role = ref('')
const verified = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const roles = { analyst: '研究员', reviewer: '复核员' }

function select(item) {
  selected.value = item
  role.value = ''
  verified.value = false
  error.value = notice.value = ''
}

async function load() {
  if (busy.value) return
  busy.value = true
  select(null)
  items.value = []
  try {
    const filter = query.value ? '?username=' + encodeURIComponent(query.value) : ''
    items.value = await api('/v1/ops/registrations' + filter)
  } catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}

async function decide(decision) {
  const item = selected.value
  if (busy.value || !item) return
  const approve = decision === 'approve'
  if (approve && (!verified.value || !role.value)) return
  const applicant = item.fullName + '（' + item.username + '）'
  const question = approve ? '确认为' + applicant + '开通' + roles[role.value] + '权限？'
    : '确认驳回并删除' + applicant + '的申请？'
  if (!window.confirm(question)) return
  busy.value = true
  error.value = ''
  try {
    const json = approve ? { decision, role: role.value } : { decision }
    await api('/v1/ops/registrations/' + item.id + '/decision', { method: 'POST', json })
    items.value = items.value.filter(row => row.id !== item.id)
    select(null)
    notice.value = item.username + (approve ? ' 已启用，请通知员工登录。' : ' 的申请已驳回，员工可重新申请。')
  } catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}

onMounted(load)
</script>

<template>
  <header class="page-head">
    <div><h1>注册审批</h1><p>申请保留 7 天。请通过企业通讯录联系员工本人核实，避免误开账号。</p></div>
  </header>
  <div class="stack">
    <form class="actions" @submit.prevent="load">
      <label>按工号查询<input v-model.trim="query" type="search" maxlength="48" placeholder="留空显示最早的 50 份申请" :disabled="busy"></label>
      <button :disabled="busy">{{ query ? '查询' : '刷新' }}</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <div class="split">
      <section class="panel list-pane">
        <h2>待审申请</h2>
        <p v-if="busy" role="status">正在处理…</p>
        <p v-else-if="!items.length && !error" class="empty">当前列表为空。</p>
        <button v-for="item in items" :key="item.id" class="list-row" :disabled="busy"
          :aria-pressed="selected?.id === item.id" @click="select(item)">
          {{ item.fullName }} · {{ item.username }}
          <span>{{ new Date(item.submittedAt).toLocaleString('zh-CN') }}</span>
        </button>
      </section>
      <section class="panel">
        <p v-if="!selected" class="empty">选择申请，核对员工信息并分配岗位。</p>
        <fieldset v-else class="stack" :disabled="busy">
          <h2>核对员工信息</h2>
          <dl>
            <dt>工号</dt><dd>{{ selected.username }}</dd>
            <dt>姓名</dt><dd>{{ selected.fullName }}</dd>
            <dt>申请编号</dt><dd class="code">{{ selected.id }}</dd>
          </dl>
          <label>批准岗位
            <select v-model="role">
              <option disabled value="">请选择经授权的岗位</option>
              <option value="analyst">研究员 · 持仓导入与研究</option>
              <option value="reviewer">复核员 · 研究与独立复核</option>
            </select>
          </label>
          <label class="verify"><input v-model="verified" type="checkbox">已向员工本人核对工号、姓名和本次申请编号</label>
          <div class="actions">
            <button class="primary" :disabled="!verified || !role || busy" @click="decide('approve')">批准并启用</button>
            <button class="danger" @click="decide('reject')">驳回申请</button>
          </div>
        </fieldset>
      </section>
    </div>
  </div>
</template>

<style scoped>
.verify { display: flex; align-items: center; gap: .6rem; }
.verify input { width: auto; }
.list-pane { max-height: 65vh; overflow-y: auto; }
.actions { align-items: end; }
</style>
