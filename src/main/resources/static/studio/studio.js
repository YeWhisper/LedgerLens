'use strict';
const el = id => document.getElementById(id);
let thread = null, busy = false, activeRun = null;
const streamedText = new Map();
const cards = new Map(), messages = new Map();

function node(tag, text) {
    const n = document.createElement(tag);
    if (text != null) n.textContent = text;
    return n;
}

function auth() {
    const t = el('token').value.trim() || sessionStorage.getItem('ledgerlens.review.access');
    if (!t) throw Error('请先填写研究员访问令牌');
    return {Authorization: 'Bearer ' + t};
}

async function api(path, options = {}) {
    const r = await fetch(path, {...options, headers: {...auth(), ...options.headers}});
    if (!r.ok) {
        if (r.status === 401 && !el('token').value.trim() && sessionStorage.getItem('ledgerlens.review.access')) {
            sessionStorage.removeItem('ledgerlens.review.access');
            location.assign('/review/index.html');
        }
        const b = await r.json().catch(() => ({}));
        throw Error(r.status + ' ' + (b.code || b.detail || r.statusText));
    }
    return r;
}

function message(role, text, id) {
    let p = messages.get(id);
    if (!p) {
        const wrap = node('article');
        wrap.className = 'msg ' + role;
        wrap.append(node('strong', role === 'user' ? '研究员' : '澄衡'));
        p = node('span');
        wrap.append(p);
        el('chat').append(wrap);
        messages.set(id, p);
    }
    p.textContent = text;
    el('chat').scrollTop = el('chat').scrollHeight;
}

function reset() {
    thread = null;
    activeRun = null;
    streamedText.clear();
    el('todoPanel').hidden = true;
    messages.clear();
    cards.clear();
    for (const id of ['events', 'chat', 'widgets', 'status']) el(id).replaceChildren();
}

function log(text) {
    const li = node('li', text);
    el('events').append(li);
    el('events').scrollTop = el('events').scrollHeight;
}

const controls = [{id: 'exposure', kind: 'bar', label: '头寸占比'}, {
    id: 'choice',
    kind: 'select',
    label: '查询维度',
    choices: ['概览', '集中度']
}, {id: 'review', kind: 'confirm', label: '确认复核事项'}];

function widget(v) {
    let f = cards.get(v.id);
    if (!f) {
        f = node('figure');
        el('widgets').append(f);
        cards.set(v.id, f);
    }
    f.replaceChildren(node('figcaption', v.caption || v.label));
    const rows = v.rows || [];
    if (v.kind === 'confirm' || v.kind === 'select') {
        for (const s of (v.kind === 'select' ? v.choices : ['确认', '取消'])) {
            const b = node('button', s);
            b.onclick = () => {
                el('question').value = (v.caption || v.label) + '：' + s;
                el('question').focus();
            };
            f.append(b);
        }
        return;
    }
    if (v.kind === 'metric') {
        f.append(node('b', rows[0]?.value ?? '等待数据'));
        return;
    }
    if (v.kind === 'table') {
        const t = node('table');
        for (const x of rows) {
            let r = node('tr');
            r.append(node('td', x.label), node('td', x.value));
            t.append(r);
        }
        f.append(t);
        return;
    }
    if (!rows.length) {
        f.append(node('small', '等待数据'));
        return;
    }
    const c = node('canvas');
    c.width = 290;
    c.height = 150;
    f.append(c);
    const g = c.getContext('2d'), palette = ['#216950', '#80a486', '#d9ab65', '#5d8492'];
    const max = Math.max(1, ...rows.map(r => Math.abs(r.value)));
    const sum = rows.reduce((t, x) => t + Math.abs(x.value), 0) || 1;
    let angle = -Math.PI / 2;
    rows.forEach((x, i) => {
        g.fillStyle = palette[i % palette.length];
        g.strokeStyle = '#216950';
        const val = Math.abs(x.value), px = 13 + i * 262 / Math.max(1, rows.length - 1), py = 125 - val / max * 105;
        if (v.kind === 'pie') {
            const end = angle + 2 * Math.PI * val / sum;
            g.beginPath();
            g.moveTo(140, 72);
            g.arc(140, 72, 65, angle, end);
            g.fill();
            angle = end;
        } else if (v.kind === 'line') {
            if (i === 0) {
                g.beginPath();
                g.moveTo(px, py);
            } else {
                g.lineTo(px, py);
                g.stroke();
            }
        } else {
            g.fillRect(5 + i * 278 / rows.length, py, Math.max(2, 250 / rows.length), 125 - py);
        }
    });
    f.append(node('small', rows.map(x => x.label + ' ' + x.value).join(' · ')));
}

async function refreshTodos(runId) {
    const flow = await (await api('/v1/flows/' + runId)).json();
    if (runId !== activeRun) return;
    const list = el('todos');
    list.replaceChildren();
    const labels = {TODO: '待处理', IN_PROGRESS: '进行中', DONE: '已完成', FAILED: '失败', SKIPPED: '已跳过'};
    for (const row of flow.todoList) {
        const item = node('li', row.title + ' · ' + (labels[row.status] || row.status));
        const children = flow.subSteps.filter(step => step.todo_ordinal === row.ordinal);
        for (const step of children) item.append(node('small', '　' + step.agent + ' · ' + (labels[step.status] || step.status)));
        list.append(item);
    }
    el('todoPanel').hidden = !list.childElementCount;
}

function event(e) {
    switch (e.type) {
        case 'STATE_SNAPSHOT':
            for (const c of e.snapshot.controls || []) widget(c);
            break;
        case 'RUN_STARTED':
            thread = e.threadId;
            activeRun = e.runId;
            streamedText.clear();
            el('todoPanel').hidden = true;
            log('任务已受理');
            break;
        case 'STEP_STARTED':
            log('开始 ' + e.stepName);
            break;
        case 'STEP_FINISHED':
            log('结束 ' + e.stepName);
            break;
        case 'TOOL_CALL_START':
            log('调用 ' + e.toolCallName);
            break;
        case 'MESSAGES_SNAPSHOT': {
            const replies = (e.messages || []).filter(m => m.role === 'assistant' && typeof m.content === 'string');
            if (replies.length) {
                streamedText.clear();
                for (const m of replies) streamedText.set(m.id, m.content);
                message('assistant', [...streamedText.values()].join('\n\n'), activeRun + '-final');
            }
            break;
        }
        case 'TEXT_MESSAGE_START':
            if (e.messageId === activeRun + '-final') streamedText.clear();
            break;
        case 'TEXT_MESSAGE_CONTENT':
            streamedText.set(e.messageId, (streamedText.get(e.messageId) || '') + e.delta);
            message('assistant', [...streamedText.values()].join('\n\n'), activeRun + '-final');
            break;
        case 'CUSTOM':
            if (e.name === 'widget') widget(e.value);
            if (e.name === 'intent') log('意图 ' + e.value.intent);
            if (e.name === 'gateway_warning') log('网关提示，请复核输入');
            if (e.name === 'approval_requested') log('等待独立复核，审批编号 ' + e.value.approvalId);
            if (e.name === 'child_workflow' && e.value.phase === 'STEP_STARTED') log('子流程开始 ' + e.value.node);
            if (e.name === 'flow' && (e.value.phase === 'TODO_CHANGED' || (!el('todoPanel').hidden && e.value.phase === 'CHECKPOINT_FINISHED')))
                refreshTodos(activeRun).catch(error => log(error.message));
            break;
        case 'RUN_FINISHED':
            log('任务完成');
            break;
        case 'RUN_ERROR':
            throw Error(e.code + ' ' + e.message);
    }
}

async function listen(id) {
    let last = 0;
    for (let attempt = 0; attempt < 4; attempt++) {
        try {
            const response = await api('/v2/runs/' + id + '/events', {headers: {'Last-Event-ID': String(last)}});
            const reader = response.body.getReader(), decoder = new TextDecoder();
            let buffer = '';
            try {
                for (; ;) {
                    const {done, value} = await reader.read();
                    if (done) break;
                    buffer += decoder.decode(value, {stream: true}).replace(/\r/g, '');
                    let end;
                    while ((end = buffer.indexOf('\n\n')) >= 0) {
                        const frame = buffer.slice(0, end).split('\n');
                        buffer = buffer.slice(end + 2);
                        const data = frame.filter(line => line.startsWith('data:')).map(line => line.slice(5).trimStart()).join('\n');
                        if (!data) continue;
                        const e = JSON.parse(data);
                        event(e);
                        const cursor = frame.find(line => line.startsWith('id:'));
                        if (cursor) last = Number(cursor.slice(3));
                        if (e.type === 'RUN_FINISHED') return;
                    }
                }
            } finally {
                reader.releaseLock();
            }
            const state = await (await api('/v2/runs/' + id)).json();
            if (state.status === 'DONE') {
                message('assistant', state.text, id + '-final');
                return;
            }
            if (state.status === 'FAILED') throw Error('任务失败');
        } catch (error) {
            if (!(error instanceof TypeError) && error.name !== 'NetworkError') throw error;
        }
        log('正在从事件 ' + last + ' 重连');
        await new Promise(resolve => setTimeout(resolve, 250 * (attempt + 1)));
    }
    throw Error('连接中断，可以从会话历史查看结果');
}

el('fresh').onclick = () => {
    if (!busy) reset();
};
el('load').onclick = async () => {
    try {
        const list = await (await api('/v2/threads')).json();
        el('threads').replaceChildren();
        for (const s of list) {
            const b = node('button', s.title);
            b.onclick = async () => {
                if (busy) return;
                try {
                    const rows = await (await api('/v2/threads/' + s.id)).json();
                    reset();
                    thread = s.id;
                    for (const r of rows.reverse()) {
                        message('user', r.question, r.runId + '-u');
                        if (r.answer) message('assistant', r.answer, r.runId + '-final');
                    }
                } catch (e) {
                    el('status').textContent = e.message;
                }
            };
            el('threads').append(b);
        }
    } catch (e) {
        el('status').textContent = e.message;
    }
};
el('form').onsubmit = async ev => {
    ev.preventDefault();
    if (busy) return;
    busy = true;
    el('send').disabled = true;
    el('status').textContent = '执行中…';
    try {
        let docs = [];
        const f = el('file').files[0];
        if (f) {
            const form = new FormData();
            form.append('file', f);
            docs.push((await (await api('/v2/documents', {method: 'POST', body: form})).json()).id);
        }
        const runId = crypto.randomUUID(), question = el('question').value;
        const ticket = await (await api('/v2/runs', {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({
                runId,
                threadId: thread,
                question,
                workflow: el('workflow').value.trim() || null,
                documents: docs,
                controls
            })
        })).json();
        message('user', question, runId + '-u');
        el('events').replaceChildren();
        thread = ticket.threadId;
        await listen(ticket.runId);
        el('status').textContent = '已保存会话';
        el('file').value = '';
    } catch (e) {
        el('status').textContent = e.message;
    } finally {
        busy = false;
        el('send').disabled = false;
    }
};
if (sessionStorage.getItem('ledgerlens.review.access')) {
    el('token').closest('label').hidden = true;
    api('/v1/session').then(response => response.json()).then(user => {
        el('ops-link').hidden = !user.scopes.includes('ops');
        el('load').click();
    }).catch(error => { el('status').textContent = error.message; });
}
