import {api} from "./auth.js";

function positions(text) {
  const lines = text.replace(/^\uFEFF/, "").trim().split(/\r?\n/);
  if (/^(证券代码|instrument)\s*,\s*(市值|marketValue)$/i.test(lines[0]?.trim())) lines.shift();
  if (!lines.length || lines.length > 200) throw new Error("请填写 1 至 200 笔持仓。");
  const seen = new Set();
  return lines.map((line, index) => {
    const row = line.split(",").map(value => value.trim());
    const [instrument, marketValue] = row;
    if (row.length !== 2 || !/^[A-Z0-9._-]{1,32}$/.test(instrument)) {
      throw new Error("第 " + (index + 1) + " 笔的证券代码或分隔符有误。");
    }
    if (!/^\d{1,16}(\.\d{1,2})?$/.test(marketValue) || !/[1-9]/.test(marketValue)) {
      throw new Error("第 " + (index + 1) + " 笔市值须为正数，最多两位小数。");
    }
    if (seen.has(instrument)) throw new Error("证券代码 " + instrument + " 重复。");
    seen.add(instrument);
    return {instrument, marketValue};
  });
}

export function bindImport(user, submitted) {
  const get = id => document.getElementById(id);
  const form = get("import-form"), dialog = get("new-dialog"), error = get("form-error");
  const field = name => form.elements.namedItem(name);
  const localDate = new Date();
  const today = new Date(localDate.getTime() - localDate.getTimezoneOffset() * 60000).toISOString().slice(0, 10);
  field("asOf").max = today;
  field("asOf").value = today;
  const key = "ledgerlens.review.pending." + JSON.stringify([user.tenant, user.user]);
  get("create").onclick = () => { error.textContent = ""; dialog.showModal(); };
  get("close-dialog").onclick = () => dialog.close();
  get("sample").onclick = () => {
    const values = {portfolio: "稳健组合", asOf: today, currency: "CNY", limitPct: "30",
      sourceRef: "收盘估值表 A01", policyRef: "单一持仓集中度 §3.2", csv: "证券代码,市值\nAAA,300.04\nBBB,300.00\nCCC,399.96"};
    for (const [name, value] of Object.entries(values)) field(name).value = value;
    error.textContent = "";
  };
  get("pick-file").onclick = () => get("csv-file").click();
  get("csv-file").onchange = async event => {
    const file = event.target.files[0];
    if (!file) return;
    try {
      if (file.size > 64 * 1024) throw new Error("CSV 文件超过 64 KB，请检查是否多于 200 笔。");
      const content = await file.text();
      positions(content);
      field("csv").value = content;
      error.textContent = "";
    } catch (failure) { error.textContent = failure.message; }
    event.target.value = "";
  };
  form.onsubmit = async event => {
    event.preventDefault();
    const button = get("submit-run");
    if (button.disabled) return;
    button.disabled = true;
    error.textContent = "";
    try {
      const data = Object.fromEntries(new FormData(form));
      for (const name of ["portfolio", "sourceRef", "policyRef"]) {
        data[name] = data[name].trim();
        if (!data[name]) throw new Error("请填写组合名称、估值来源和制度条款。");
      }
      data.positions = positions(data.csv);
      delete data.csv;
      const body = JSON.stringify(data);
      const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(body));
      const signature = Array.from(new Uint8Array(digest)).join(".");
      let pending = JSON.parse(sessionStorage.getItem(key) || "null");
      // 网络断在服务端受理之后时，重试仍使用同一快照编号和请求键。
      if (pending?.signature !== signature) {
        pending = {signature, snapshotId: crypto.randomUUID(), requestKey: crypto.randomUUID()};
        sessionStorage.setItem(key, JSON.stringify(pending));
      }
      await api("/v1/snapshots/" + pending.snapshotId, {method: "PUT", body});
      const run = await api("/v1/runs", {method: "POST", headers: {"Idempotency-Key": pending.requestKey},
        body: JSON.stringify({snapshotId: pending.snapshotId, workflow: "HOLDINGS_REVIEW", question: "请汇总组合市值并检查持仓集中度"})});
      sessionStorage.removeItem(key);
      dialog.close();
      form.reset();
      field("asOf").value = today;
      await submitted(run.id);
    } catch (failure) { error.textContent = failure.message; }
    finally { button.disabled = false; }
  };
}
