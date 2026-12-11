import {api, loginWithPassword, logout, signIn, startSso} from "./auth.js";
import {bindImport} from "./import.js";

const get = id => document.getElementById(id);
const statusNames = {QUEUED: "排队中", RUNNING: "检查中", DRAFT: "待复核", APPROVED: "已通过",
  REJECTED: "已退回", FAILED: "检查失败", NEEDS_INPUT: "需补充信息"};
const eventNames = {...statusNames, SUBMITTED: "提交检查", CLAIMED: "开始检查", TOOL_EXECUTED: "执行工具",
  RETRY_SCHEDULED: "等待重试", LEASE_EXPIRED: "重新领取任务"};
const toolNames = {portfolio_overview: "汇总组合市值", concentration_check: "检查持仓集中度", clarify: "请求补充说明"};
let user, config, inbox = false, selected = null, next = null, rows = [];
let listVersion = 0, detailVersion = 0, timer;
const incoming = new URL(location.href);
if (incoming.hash || incoming.search) history.replaceState(null, "", location.pathname);

function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (className) node.className = className;
  return node;
}
function badge(status) { return el("span", statusNames[status] || status, "badge " + status); }
function empty(title, hint) {
  const box = el("div", null, "empty");
  box.append(el("strong", title), el("p", hint));
  return box;
}
function notice(message = "") {
  get("notice").textContent = message;
  get("notice").hidden = !message;
}
function money(value) {
  if (value == null) return "—";
  const [integer, fraction = ""] = String(value).split(".");
  return integer.replace(/\B(?=(\d{3})+(?!\d))/g, ",") + "." + fraction.padEnd(2, "0");
}
function dateTime(value) {
  return new Intl.DateTimeFormat("zh-CN", {dateStyle: "short", timeStyle: "medium", hour12: false}).format(new Date(value));
}
function metric(label, value, warning = false) {
  const box = el("div", null, "metric");
  box.append(el("span", label), el("strong", value, warning ? "alert" : ""));
  return box;
}
function disclosure(title, content, open) {
  const block = el("details");
  block.open = open;
  block.append(el("summary", title), content);
  return block;
}

function renderList() {
  const list = get("records");
  list.replaceChildren();
  for (const row of rows) {
    const item = el("button", null, "entry"), line = el("div", null, "entry-line");
    item.setAttribute("aria-current", String(row.id === selected));
    line.append(el("strong", row.portfolio), badge(row.status));
    item.append(line, el("small", row.asOf + "  ·  " + row.owner));
    item.onclick = () => { if (selected !== row.id) show(row.id); };
    list.append(item);
  }
  if (!rows.length) list.append(empty(inbox ? "待办已清空" : "暂无复核记录", inbox ? "新提交的草稿会出现在这里。" : "提交第一份组合估值后，可在此查看进度。"));
  get("more").hidden = !next;
  get("inbox-filter").setAttribute("aria-pressed", String(inbox));
  get("all-filter").setAttribute("aria-pressed", String(!inbox));
}

async function loadList({append = false, focus = null} = {}) {
  const version = ++listVersion;
  const url = new URL("/v1/runs", location.origin);
  url.searchParams.set("inbox", String(inbox));
  if (append && next) url.searchParams.set("before", next);
  try {
    const page = await api(url.pathname + url.search);
    if (version !== listVersion) return;
    rows = append ? rows.concat(page.items) : page.items;
    next = page.next;
    notice();
    const desired = focus || (rows.some(item => item.id === selected) ? selected : rows[0]?.id);
    renderList();
    if (!append || !selected) {
      if (desired) await show(desired);
      else {
        clearTimeout(timer);
        detailVersion++;
        selected = null;
        get("report").replaceChildren(empty("选择一份报告", "持仓明细、估值来源和复核意见将在这里显示。"));
      }
    }
  } catch (failure) { if (version === listVersion) notice(failure.message); }
}

function renderDetail(data) {
  const report = get("report");
  const existingReason = report.dataset.runId === data.id ? get("review-reason")?.value : "";
  report.dataset.runId = data.id;
  const opened = new Set(Array.from(report.querySelectorAll("details[open] summary"), item => item.textContent));
  const head = el("div", null, "report-head"), title = el("div");
  title.append(el("h2", data.portfolio), el("p", "估值日 " + data.asOf + "  ·  " + data.currency + "  ·  " + data.owner));
  head.append(title, badge(data.status));
  const metrics = el("div", null, "metrics");
  const breaches = data.holdings.filter(row => row.exceedsLimit).length;
  metrics.append(metric("组合市值 / " + data.currency, money(data.total)), metric("单一持仓限额", data.limitPct + "%"),
    metric("超限持仓", data.checked ? breaches + " 笔" : "—", data.checked && breaches > 0));
  report.replaceChildren(
    head, metrics, holdingsTable(data),
    disclosure("估值与制度依据", evidenceList(data), opened.has("估值与制度依据")),
    disclosure("执行与复核记录", eventList(data.events), opened.has("执行与复核记录"))
  );
  if (data.message || data.status === "FAILED") report.append(el("p", data.message || "本次检查未能完成，可在执行记录中查看重试情况。", "review-note"));
  if (data.status === "DRAFT" && data.owner !== user.user && user.scopes.includes("review")) {
    report.append(approvalForm(data.id, existingReason));
  }
}

function holdingsTable(data) {
  const section = el("section", null, "section");
  const wrapper = el("div", null, "scroll");
  const table = el("table");
  const labels = table.createTHead().insertRow();
  for (const label of ["证券代码", "市值 / " + data.currency, "权重", "检查结果"]) {
    const th = el("th", label);
    th.scope = "col";
    labels.append(th);
  }
  const body = table.createTBody();
  for (const value of data.holdings) {
    const row = body.insertRow();
    row.insertCell().textContent = value.instrument;
    row.insertCell().textContent = money(value.marketValue);
    row.insertCell().textContent = value.weightPct == null ? "—" : money(value.weightPct) + "%";
    const verdict = row.insertCell();
    if (value.exceedsLimit == null) verdict.append(el("span", "待检查", "badge"));
    else if (value.exceedsLimit) verdict.append(el("span", "超限", "badge breach"));
    else verdict.append(el("span", "限额内", "badge ok"));
  }
  wrapper.append(table);
  section.append(el("h3", "持仓明细"), wrapper);
  return section;
}

function evidenceList(data) {
  const source = el("dl", null, "meta");
  for (const [label, value] of [["估值来源", data.sourceRef], ["制度条款", data.policyRef], ["导入人", data.importedBy],
    ["快照编号", data.snapshotId], ["检查要求", data.question]]) source.append(el("dt", label), el("dd", value));
  return source;
}

function eventList(events) {
  const trail = el("ol", null, "trail");
  for (const event of events) {
    const item = el("li");
    item.append(el("strong", eventNames[event.kind] || event.kind), el("small", dateTime(event.at) + "  ·  " + event.actor));
    if (event.detail) item.append(el("code", toolNames[event.detail] ? toolNames[event.detail] + " · " + event.detail : event.detail));
    trail.append(item);
  }
  return trail;
}

function approvalForm(runId, existingReason) {
  const form = el("form", null, "section");
  const label = el("label", "复核意见", "review-label");
  const reason = el("textarea");
  reason.id = "review-reason";
  label.htmlFor = reason.id;
  reason.required = true;
  reason.maxLength = 300;
  reason.rows = 2;
  reason.value = existingReason || "";
  const actions = el("div", null, "review-actions");
  const approve = el("button", "通过复核", "primary");
  const reject = el("button", "退回报告", "reject");
  approve.value = "APPROVE";
  reject.value = "REJECT";
  actions.append(approve, reject);
  form.append(label, reason, actions);
  form.onsubmit = async event => {
    event.preventDefault();
    if (!reason.value.trim()) { reason.focus(); return; }
    const decision = event.submitter?.value;
    if (!decision || approve.disabled) return;
    approve.disabled = reject.disabled = true;
    try {
      await api("/v1/runs/" + runId + "/review", {method: "POST", body: JSON.stringify({decision, reason: reason.value.trim()})});
      inbox = false;
      await loadList({focus: runId});
    } catch (failure) {
      notice(failure.message);
      approve.disabled = reject.disabled = false;
    }
  };
  return form;
}

async function show(id) {
  clearTimeout(timer);
  const version = ++detailVersion;
  if (selected !== id) get("report").replaceChildren(empty("正在读取报告", "正在获取持仓明细和复核记录。"));
  selected = id;
  renderList();
  try {
    const data = await api("/v1/runs/" + id + "/workspace");
    if (version !== detailVersion) return;
    const entry = rows.find(row => row.id === id);
    if (entry) entry.status = data.status;
    renderList();
    renderDetail(data);
    if (["QUEUED", "RUNNING"].includes(data.status)) timer = setTimeout(() => show(id), 1200);
  } catch (failure) { if (version === detailVersion) notice(failure.message); }
}

function welcome(message = "") {
  clearTimeout(timer);
  detailVersion++;
  listVersion++;
  get("new-dialog").close();
  get("workspace").hidden = get("logout").hidden = get("nav").hidden = true;
  get("identity").textContent = "";
  get("login").hidden = false;
  get("login-error").textContent = message;
  const options = get("login-options");
  options.replaceChildren();
  if (config?.clientId) {
    const button = el("button", "使用机构账号登录", "primary");
    button.onclick = () => startSso(config).catch(error => { get("login-error").textContent = error.message; });
    options.append(button);
  }
  get("password-login").hidden = !config?.passwordLogin;
  if (config && !config.clientId && !config.passwordLogin) options.append(el("p", "机构登录尚未配置。请管理员设置工作台的 OIDC 客户端。"));
}

get("password-login").onsubmit = async event => {
  event.preventDefault();
  const form = event.currentTarget;
  const submit = form.querySelector("button");
  if (submit.disabled) return;
  submit.disabled = true;
  try {
    await loginWithPassword(form.elements.username.value.trim(), form.elements.password.value);
    location.replace(location.pathname);
  } catch (error) {
    get("login-error").textContent = error.message;
  } finally {
    form.elements.password.value = "";
    submit.disabled = false;
  }
};

window.addEventListener("review-session-expired", () => welcome("登录已过期，请重新登录。"));
get("logout").onclick = () => { logout(); welcome(); };
get("refresh").onclick = () => loadList();
get("more").onclick = () => loadList({append: true});
get("inbox-filter").onclick = () => { inbox = true; loadList(); };
get("all-filter").onclick = () => { inbox = false; loadList(); };

async function start() {
  const response = await fetch("./config", {cache: "no-store"});
  if (!response.ok) throw new Error("工作台配置读取失败，请刷新重试。");
  config = await response.json();
  const token = await signIn(config, incoming);
  if (!token) { welcome(); return; }
  user = await api("/v1/session");
  const review = user.scopes.includes("review");
  const create = user.scopes.includes("ingest") && user.scopes.includes("research");
  get("login").hidden = true;
  get("workspace").hidden = get("logout").hidden = false;
  get("nav").hidden = false;
  get("studio").hidden = !user.scopes.includes("research");
  get("operations").hidden = !user.scopes.includes("ops");
  get("identity").textContent = user.user + "  ·  " + user.tenant;
  get("create").hidden = !create;
  get("filters").hidden = !review;
  get("subtitle").textContent = review ? "核对报告依据，记录本次复核意见。" : "查看组合估值、集中度检查结果及复核进度。";
  if (config.defaultModel) {
    const name = config.defaultModel === "offline-rules-v1" ? "本地规则模型" : config.defaultModel;
    get("subtitle").append("  ·  当前复核模型 " + name);
  }
  inbox = review;
  if (create) bindImport(user, async id => { inbox = false; await loadList({focus: id}); });
  await loadList();
}
start().catch(failure => welcome(failure.message));
