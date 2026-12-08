import { clearToken, saveToken } from '../shared/http.js'

const proofKey = 'ledgerlens.workbench.pkce'
const callback = new URL(import.meta.env.BASE_URL, location.origin).href
const encode = bytes => btoa(String.fromCharCode(...bytes)).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '')

export async function beginLogin(config) {
  const verifier = encode(crypto.getRandomValues(new Uint8Array(48)))
  const state = crypto.randomUUID()
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier))
  sessionStorage.setItem(proofKey, JSON.stringify({ verifier, state, time: Date.now() }))
  const url = new URL(config.authorizationUri)
  for (const [key, value] of Object.entries({ client_id: config.clientId, redirect_uri: callback,
    response_type: 'code', scope: config.scopes, state, code_challenge: encode(new Uint8Array(digest)),
    code_challenge_method: 'S256' })) url.searchParams.set(key, value)
  location.assign(url)
}

// 票据和授权码都是一次性的。先从地址栏移除，再兑换，刷新页面不会重复交换。
export async function acceptCallback(config) {
  const url = new URL(location.href)
  const ticket = new URLSearchParams(url.hash.slice(1)).get('ticket')
  if (!ticket && !url.searchParams.has('code') && !url.searchParams.has('error')) return
  history.replaceState(null, '', callback)
  const proof = JSON.parse(sessionStorage.getItem(proofKey) || 'null')
  sessionStorage.removeItem(proofKey)
  clearToken()
  let response
  if (ticket) {
    response = await fetch('/review/exchange', { method: 'POST', cache: 'no-store',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ ticket }) })
  } else {
    if (!config.clientId || !proof || proof.state !== url.searchParams.get('state') ||
        Date.now() - proof.time > 600000 || url.searchParams.has('error')) throw new Error('机构登录已取消或失效，请重新登录。')
    response = await fetch(config.tokenUri, { method: 'POST', cache: 'no-store', credentials: 'omit',
      referrerPolicy: 'no-referrer', redirect: 'error', body: new URLSearchParams({ grant_type: 'authorization_code',
        code: url.searchParams.get('code'), code_verifier: proof.verifier, client_id: config.clientId, redirect_uri: callback }) })
  }
  if (!response.ok) throw new Error('登录凭据已失效，请重新登录。')
  const grant = await response.json()
  if (typeof grant.access_token !== 'string' || !grant.access_token) throw new Error('身份服务未返回访问令牌。')
  saveToken(grant.access_token)
}
