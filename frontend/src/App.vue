<script setup>
// 根组件只管理身份和导航。各业务页在退出或切换账号时卸载，一并清理轮询和事件流。
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'
import { api, clearToken, readToken, saveToken } from './shared/http.js'
import { acceptCallback, beginLogin, loginWithPassword } from './session/login.js'

const pages = [
  { id: 'review', name: '持仓复核', scopes: ['research', 'review'], view: defineAsyncComponent(() => import('./review/ReviewPage.vue')) },
  { id: 'assistant', name: '研究助手', scopes: ['research'], view: defineAsyncComponent(() => import('./assistant/AssistantPage.vue')) },
  { id: 'operations', name: '配置运营', scopes: ['ops'], view: defineAsyncComponent(() => import('./operations/OperationsPage.vue')) }
]
const user = ref(null)
const config = ref(null)
const token = ref('')
const username = ref('')
const password = ref('')
const loading = ref(true)
const error = ref('')
const route = ref('')
const allowed = computed(() => pages.filter(page => page.scopes.some(scope => user.value?.scopes.includes(scope))))
const linkedReport = computed(() => /^review\/([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/i.exec(route.value)?.[1])
const active = computed(() => allowed.value.find(page => page.id === (linkedReport.value ? 'review' : route.value)) || allowed.value[0])
function syncRoute() { route.value = location.hash.slice(1) }
function logout() { clearToken(); user.value = null; token.value = ''; error.value = '' }
function expired() { logout(); error.value = '登录已过期，请重新登录。' }

async function connect() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    if (config.value.passwordLogin) await loginWithPassword(username.value.trim(), password.value)
    else saveToken(token.value.trim())
    user.value = await api('/v1/session')
  }
  catch (failure) { clearToken(); error.value = failure.message }
  finally { password.value = ''; token.value = ''; loading.value = false }
}

async function sso() {
  try { await beginLogin(config.value) }
  catch (failure) { error.value = failure.message }
}

async function initialize() {
  loading.value = true
  error.value = ''
  try {
    const response = await fetch('/review/config', { cache: 'no-store' })
    if (!response.ok || !response.headers.get('content-type')?.includes('json')) {
      throw new Error('无法读取后端登录配置，请检查后端连接后重试。')
    }
    config.value = await response.json()
    await acceptCallback(config.value)
    syncRoute()
    if (readToken()) user.value = await api('/v1/session')
  } catch (failure) { error.value = failure.message }
  finally { loading.value = false }
}
onMounted(() => {
  window.addEventListener('hashchange', syncRoute)
  window.addEventListener('ledger-session-expired', expired)
  void initialize()
})
onUnmounted(() => {
  window.removeEventListener('hashchange', syncRoute)
  window.removeEventListener('ledger-session-expired', expired)
})
</script>

<template>
  <div v-if="!user" class="entrance">
    <aside class="cover">
      <div class="brand"><b class="mark">衡</b> 澄衡 <small>LedgerLens</small></div>
      <div class="cover-body">
        <h1>投研复核工作台</h1>
        <p>核对持仓限额，查阅制度依据，跟踪每一份报告的复核进度。</p>
        <svg class="cover-figure" viewBox="0 0 520 156" aria-hidden="true" fill="none">
          <path stroke="currentColor" opacity=".26" d="M0 24H520M0 64H520M0 104H520M0 144H520"/>
          <path stroke="currentColor" stroke-width="2" d="M0 136L52 109 83 116 144 70 191 82 231 49 285 69 330 57 369 72 428 31 464 38 520 8"/>
          <path stroke="#e3be7a" stroke-width="2" d="M0 142L52 132 83 136 144 115 191 118 231 102 285 107 330 92 369 95 428 77 464 80 520 54"/>
        </svg>
      </div>
    </aside>
    <main class="login">
      <h2>登录工作台</h2>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <p v-if="!config && loading" role="status">正在连接工作台…</p>
      <button v-if="!config && !loading" @click="initialize">重新连接</button>
      <button v-if="config?.clientId" class="primary" :disabled="loading" @click="sso">使用机构账号登录</button>
      <form v-if="config" class="stack" @submit.prevent="connect">
        <template v-if="config.passwordLogin">
          <label>账号<input v-model="username" name="username" autocomplete="username" maxlength="120" required></label>
          <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required></label>
        </template>
        <label v-else>访问令牌<input v-model="token" type="password" autocomplete="off" required placeholder="粘贴访问令牌"></label>
        <button :disabled="loading" :class="config.clientId ? '' : 'primary'">{{ loading ? '正在连接…' : '进入工作台' }}</button>
      </form>
    </main>
  </div>
  <div v-else class="shell">
    <aside class="rail">
      <div class="brand"><b class="mark">衡</b> 澄衡 <small>LedgerLens</small></div>
      <nav aria-label="工作台导航">
        <a v-for="page in allowed" :key="page.id" :href="'#' + page.id" :aria-current="active?.id === page.id ? 'page' : undefined">{{ page.name }}</a>
      </nav>
      <div class="account"><strong>{{ user.user }}</strong><span>{{ user.tenant }}</span><button @click="logout">退出登录</button></div>
    </aside>
    <main class="workspace" :class="{ 'assistant-workspace': active?.id === 'assistant' }">
      <div class="topline"><span>澄衡工作台</span><span v-if="config.defaultModel">默认模型　{{ config.defaultModel }}</span></div>
      <component v-if="active" :is="active.view" :key="linkedReport || active.id" :user="user"
        v-bind="linkedReport && active.id === 'review' ? { initialRun: linkedReport } : {}" />
      <p v-else>当前账号尚无工作台权限。</p>
    </main>
  </div>
</template>
