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
const config = ref({})
const token = ref('')
const username = ref('')
const password = ref('')
const loading = ref(true)
const error = ref('')
const route = ref('')
const allowed = computed(() => pages.filter(page => page.scopes.some(scope => user.value?.scopes.includes(scope))))
const active = computed(() => allowed.value.find(page => page.id === route.value) || allowed.value[0])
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

onMounted(async () => {
  window.addEventListener('hashchange', syncRoute)
  window.addEventListener('ledger-session-expired', expired)
  try {
    const response = await fetch('/review/config', { cache: 'no-store' })
    if (response.ok) config.value = await response.json()
    await acceptCallback(config.value)
    syncRoute()
    if (readToken()) user.value = await api('/v1/session')
  } catch (failure) { error.value = failure.message }
  finally { loading.value = false }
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
        <p>从一份估值表开始，核对持仓、制度依据和复核意见。</p>
        <div class="sample">
          <div class="sample-title"><strong>单一持仓限额</strong><span>示例 · 30%</span></div>
          <div class="sample-row"><span>证券</span><span>市值 / 元</span><span>检查结论</span></div>
          <div class="sample-row"><b>AAA</b><span>300.04</span><b class="gold">超限</b></div>
          <div class="sample-row"><b>BBB</b><span>300.00</span><span>限额内</span></div>
          <small>组合总市值 1,000.00 元，两笔持仓相差 4 分钱。</small>
        </div>
      </div>
    </aside>
    <main class="login">
      <h2>登录工作台</h2>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <button v-if="config.clientId" class="primary" :disabled="loading" @click="sso">使用机构账号登录</button>
      <form class="stack" @submit.prevent="connect">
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
    <main class="workspace">
      <div class="topline"><span>澄衡工作台 / {{ active?.name }}</span><span>{{ config.defaultModel }}</span></div>
      <component v-if="active" :is="active.view" :key="active.id" :user="user" />
      <p v-else>当前账号尚无工作台权限。</p>
    </main>
  </div>
</template>
