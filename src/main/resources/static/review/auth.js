const sessionKey = "ledgerlens.review.access";
const proofKey = "ledgerlens.review.pkce";
const callback = new URL("./index.html", import.meta.url).href;

function base64url(bytes) {
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

export async function startSso(config) {
  const verifier = base64url(crypto.getRandomValues(new Uint8Array(48)));
  const state = crypto.randomUUID();
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  sessionStorage.setItem(proofKey, JSON.stringify({verifier, state, time: Date.now()}));
  const target = new URL(config.authorizationUri);
  const parameters = {
    client_id: config.clientId, redirect_uri: callback, response_type: "code", scope: config.scopes,
    state, code_challenge: base64url(new Uint8Array(digest)), code_challenge_method: "S256"
  };
  Object.entries(parameters).forEach(([key, value]) => target.searchParams.set(key, value));
  location.assign(target.href);
}

export function logout() {
  sessionStorage.removeItem(sessionKey);
  sessionStorage.removeItem(proofKey);
}

export async function signIn(config, incoming) {
  const query = incoming.searchParams;
  if (!query.has("code") && !query.has("error")) return sessionStorage.getItem(sessionKey);
  const proof = JSON.parse(sessionStorage.getItem(proofKey) || "null");
  logout();
  if (!config.clientId || !proof || query.get("state") !== proof.state || Date.now() - proof.time > 600_000) {
    throw new Error("登录请求已失效，请重新使用机构账号登录。");
  }
  if (query.has("error")) throw new Error("机构登录已取消或未获授权。");
  const response = await fetch(config.tokenUri, {
    method: "POST", credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer",
    body: new URLSearchParams({grant_type: "authorization_code", client_id: config.clientId,
      code: query.get("code"), redirect_uri: callback, code_verifier: proof.verifier})
  });
  if (!response.ok) throw new Error("登录已过期，请重新登录。");
  const grant = await response.json();
  if (typeof grant.access_token !== "string" || !grant.access_token) throw new Error("身份服务未返回访问令牌。");
  sessionStorage.setItem(sessionKey, grant.access_token);
  return grant.access_token;
}

export async function loginWithPassword(username, password) {
  const result = await fetch("/v1/session/login", {method: "POST", cache: "no-store", redirect: "error",
    headers: {"Content-Type": "application/json"}, body: JSON.stringify({username, password})});
  if (result.status === 401) throw new Error("账号或密码错误，或者账号暂时不可用。");
  if (result.status === 429) throw new Error("登录请求较多，请稍后再试。");
  if (!result.ok) throw new Error("暂时无法登录工作台。");
  const grant = await result.json();
  sessionStorage.setItem(sessionKey, grant.access_token);
}

const errorMessages = {
  REPORT_NOT_IN_REVIEW: "这份报告已经处理，请刷新记录。",
  DUPLICATE_INSTRUMENT: "持仓中出现了重复的证券代码。",
  TENANT_QUEUE_FULL: "当前等待检查的报告较多，请稍后重试。",
  INDEPENDENT_REVIEWER_REQUIRED: "请由另一位有复核权限的同事处理。",
  INVALID_PAGE_SIZE: "页大小无效。"
};

export async function api(path, options = {}) {
  const response = await fetch(path, {
    ...options, cache: "no-store", headers: {Authorization: "Bearer " + sessionStorage.getItem(sessionKey),
      ...(options.body ? {"Content-Type": "application/json"} : {}), ...options.headers}
  });
  if (response.ok) return response.json();
  if (response.status === 401) {
    logout();
    window.dispatchEvent(new Event("review-session-expired"));
    throw new Error("登录已过期，请重新登录。");
  }
  const problem = await response.json().catch(() => ({}));
  throw new Error(errorMessages[problem.code] || ({
    403: "当前账号没有此操作的权限。", 404: "记录不存在或当前账号无权查看。",
    409: "记录状态已经变化，请刷新。", 400: "提交的数据未通过校验，请检查输入。"
  })[response.status] || "服务暂时不可用，请重试。");
}
