'use strict';
const $ = id => document.getElementById(id);
const names = {
    AGENT: '智能体',
    SKILL: '技能',
    TOOL: '外部工具',
    INTENT: '意图树',
    MODEL: '模型',
    GATEWAY: '网关规则',
    WORKFLOW: '工作流',
    KNOWLEDGE: '知识源'
};
const examples = {
    GATEWAY: {
        warnAt: 30,
        blockAt: 80,
        allowSubjects: [],
        rules: [{id: 'data-export', contains: '资金外发', score: 100}]
    },
    AGENT: {
        systemPrompt: '查询集中度时先检索制度并标注出处。',
        skills: ['policy_search', 'report_checklist'],
        requiredScopes: ['research'],
        model: 'default',
        permission: 'FILTER',
        maxIters: 4
    },
    SKILL: {
        kind: 'YAML',
        description: '组合披露检查清单',
        scope: 'research',
        document: '逐项核实估值日期、限额版本和头寸权重。'
    },
    TOOL: {kind: 'API', connection: 'internal-policy', path: '/lookup', method: 'POST'},
    INTENT: {
        nodes: [{
            id: 'research',
            children: [{id: 'policy', terms: ['限额', '制度'], skills: ['policy_search'], priority: 20}]
        }]
    },
    MODEL: {modelName: 'approved-model', maxTokens: 512, temperature: 0.2},
    WORKFLOW: {
        strategy: 'GRAPH',
        rounds: 1,
        nodes: [{id: 'lookup', agent: 'assistant', task: '查询集中度制度', dependsOn: []}, {
            id: 'check',
            agent: 'assistant',
            task: '复核以上引用',
            dependsOn: ['lookup']
        }]
    },
    KNOWLEDGE: {
        provider: 'LOCAL',
        documents: [{
            id: 'policy-a',
            title: '组合限额',
            text: '单一头寸权重按市值计算，使用组合关联的限额版本。',
            tags: ['集中度']
        }]
    }
};
let token = '', assets = [], selected = null, intent = null, epoch = 0, busy = 0;
const pretty = value => JSON.stringify(value, null, 2);

function option(value, label) {
    return Object.assign(document.createElement('option'), {value, textContent: label});
}

function button(label, click) {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = label;
    b.onclick = click;
    return b;
}

function status(message, err = false) {
    $('status').textContent = message;
    $('status').classList.toggle('error', err);
}

function controls() {
    const connected = !!token;
    $('connect').disabled = busy > 0;
    $('disconnect').hidden = !connected;
    $('new').disabled = !connected || busy > 0;
    for (const item of $('editor').elements) item.disabled = !connected || busy > 0;
    $('kind').disabled = $('key').disabled = !connected || busy > 0 || !!selected;
    for (const id of ['release', 'preview', 'version', 'baseline', 'action', 'percent', 'reason']) $(id).disabled = !selected || busy > 0;
    if (selected?.asset.source === 'HUB') {
        $('release').disabled = true;
        $('editor').querySelector('[type=submit]').disabled = true;
    }
    $('percent').disabled ||= $('action').value !== 'PUBLISH';
}

async function perform(fn) {
    const seq = epoch;
    busy++;
    controls();
    try {
        await fn(seq);
    } catch (e) {
        if (seq === epoch) status(e.message, true);
    } finally {
        busy--;
        controls();
    }
}

async function request(url, body, seq = epoch) {
    let opts = {
        headers: {Authorization: 'Bearer ' + token, Accept: 'application/json'},
        cache: 'no-store',
        credentials: 'omit'
    };
    if (body !== undefined) {
        opts.method = 'POST';
        opts.headers['Content-Type'] = 'application/json';
        opts.body = JSON.stringify(body);
    }
    const res = await fetch('/v1/ops' + url, opts);
    if (seq !== epoch) throw Error('连接已切换');
    if (!res.ok) {
        if (res.status === 401) throw Error('令牌已失效，请重新连接。');
        if (res.status === 403) throw Error('当前账户缺少 ops 权限。');
        if (res.status === 409) throw Error('版本已变更或发布条件未满足；请保留草稿并重新打开资产查看最新状态。');
        const error = await res.json().catch(() => ({}));
        throw Error('请求失败（' + res.status + '） ' + (error.code || error.detail || error.message || '请检查配置和版本'));
    }
    return res.json();
}

function fields() {
    const kind = $('kind').value, key = $('key').value.trim();
    if (!key.match(/^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,95}$/)) throw Error('资源名需要 1～96 个字母、数字、点、横线或下划线。');
    return '/assets/' + encodeURIComponent(kind) + '/' + encodeURIComponent(key);
}

function list() {
    $('catalog').replaceChildren();
    for (const asset of assets.filter(a => !$('filter').value || a.type === $('filter').value)) {
        const b = button(names[asset.type] + ' / ' + asset.key, () => perform(() => openAsset(asset.type, asset.key)));
        b.setAttribute('aria-current', String(selected?.asset.type === asset.type && selected?.asset.key === asset.key));
        $('catalog').append(b);
    }
}

function loadExample() {
    $('body').value = pretty(examples[$('kind').value]);
    refreshTree();
}

function refreshTree() {
    $('intentPanel').hidden = $('kind').value !== 'INTENT';
    if ($('intentPanel').hidden) {
        intent = null;
        return;
    }
    intent = JSON.parse($('body').value);
    if (!Array.isArray(intent.nodes)) throw Error('意图树需要 nodes 数组');
    drawTree();
}

function drawTree() {
    $('tree').replaceChildren();
    const sync = () => {
        $('body').value = pretty(intent);
    };

    function render(nodes, root) {
        nodes.forEach((n, idx) => {
            const container = document.createElement('div'), row = document.createElement('div');
            container.className = 'node';
            row.className = 'fields';
            container.append(row);
            for (const [key, lbl] of [['id', '意图名'], ['terms', '关键词'], ['skills', '技能']]) {
                const label = document.createElement('label'), input = document.createElement('input');
                label.textContent = lbl;
                input.value = Array.isArray(n[key]) ? n[key].join(', ') : n[key] || '';
                input.oninput = () => {
                    n[key] = key === 'id' ? input.value : input.value.split(/[,，]/).map(x => x.trim()).filter(Boolean);
                    sync();
                };
                label.append(input);
                row.append(label);
            }
            row.append(button('＋ 子节点', () => {
                (n.children ||= []).push({id: 'new', terms: [], skills: []});
                sync();
                drawTree();
            }));
            row.append(button('移除', () => {
                nodes.splice(idx, 1);
                sync();
                drawTree();
            }));
            root.append(container);
            if (n.children) render(n.children, container);
        });
    }

    render(intent.nodes, $('tree'));
}

function blank() {
    selected = null;
    $('headline').textContent = '新建配置资产';
    $('revision').textContent = '';
    $('key').value = '';
    $('key').disabled = false;
    $('kind').disabled = false;
    $('history').replaceChildren();
    $('version').replaceChildren();
    $('baseline').replaceChildren();
    $('reason').value = '';
    $('result').textContent = '';
    loadExample();
    list();
    controls();
}

async function refresh(seq = epoch) {
    assets = await request('/assets', undefined, seq);
    list();
}

async function openAsset(type, key) {
    const current = await request('/assets/' + encodeURIComponent(type) + '/' + encodeURIComponent(key));
    selected = current;
    $('kind').value = type;
    $('key').value = key;
    $('headline').textContent = names[type] + ' / ' + key;
    const a = current.asset;
    $('revision').textContent = '修订 ' + a.revision + ' · 生效 ' + (a.stable ? 'v' + a.stable : '未发布') + (a.candidate ? ' · 灰度 v' + a.candidate + ' / ' + a.rollout + '%' : '');
    $('version').replaceChildren(...current.versions.map(v => option(v.version, 'v' + v.version + ' · ' + v.author)));
    $('baseline').replaceChildren(option('', '无对比'), ...current.versions.map(v => option(v.version, 'v' + v.version)));
    if (a.stable && a.stable !== a.latest) $('baseline').value = String(a.stable);
    $('body').value = pretty(current.versions[0].body);
    refreshTree();
    $('history').replaceChildren(...current.releases.map(r => {
        const item = document.createElement('li');
        item.textContent = [r.action, r.version ? 'v' + r.version : '', r.percent + '%', r.actor, r.reason, new Date(r.created).toLocaleString()].join(' · ');
        return item;
    }));
    $('result').textContent = '';
    list();
    controls();
    status(a.source === 'HUB' ? '此资产由远程技能目录发布。' : '已加载该资产的草稿和发布记录。');
}

for (const [key, label] of Object.entries(names)) {
    $('kind').append(option(key, label));
    $('filter').append(option(key, label));
}
$('filter').prepend(option('', '全部类型'));
$('filter').value = '';
$('kind').value = 'GATEWAY';
$('filter').onchange = list;
$('new').onclick = () => {
    blank();
    status('编辑配置后保存为新版本。');
};
$('kind').onchange = loadExample;
$('template').onclick = loadExample;
$('parseTree').onclick = () => {
    try {
        refreshTree();
    } catch (e) {
        status(e.message, true);
    }
};
$('rootNode').onclick = () => {
    intent.nodes.push({id: 'new', terms: [], skills: []});
    $('body').value = pretty(intent);
    drawTree();
};
$('connect').onclick = () => perform(async () => {
    const proposed = $('token').value.trim() || sessionStorage.getItem('ledgerlens.review.access');
    if (!proposed) throw Error('请先输入令牌。');
    epoch++;
    const seq = epoch;
    token = proposed;
    $('token').value = '';
    try {
        await refresh(seq);
        blank();
        status('已连接，共 ' + assets.length + ' 项配置资产。');
    } catch (e) {
        token = '';
        assets = [];
        blank();
        status(e.message, true);
    }
});
$('disconnect').onclick = () => {
    if (sessionStorage.getItem('ledgerlens.review.access')) {
        sessionStorage.removeItem('ledgerlens.review.access');
        location.assign('/review/index.html');
        return;
    }
    epoch++;
    token = '';
    $('token').value = '';
    assets = [];
    blank();
    status('已退出。');
};
$('token').onkeydown = e => {
    if (e.key === 'Enter') $('connect').click();
};
$('action').onchange = controls;
$('editor').onsubmit = e => {
    e.preventDefault();
    perform(async () => {
        const path = fields(), body = JSON.parse($('body').value), kind = $('kind').value, key = $('key').value.trim();
        const a = await request(path + '/versions', {expectedRevision: selected?.asset.revision || 0, body});
        await refresh();
        await openAsset(kind, key);
        status('已保存草稿 v' + a.latest + '。');
    });
};
$('preview').onclick = () => perform(async () => {
    const body = {version: Number($('version').value), input: JSON.parse($('input').value)};
    if ($('baseline').value) body.baseline = Number($('baseline').value);
    $('result').textContent = pretty(await request(fields() + '/preview', body));
    status('预览完成。');
});
$('release').onclick = () => perform(async () => {
    const reason = $('reason').value.trim();
    if (!reason) throw Error('请填写本次变更的业务原因。');
    const action = $('action').value;
    const a = await request(fields() + '/releases', {
        expectedRevision: selected.asset.revision, action,
        version: action === 'DISABLE' ? null : Number($('version').value), percent: Number($('percent').value), reason
    });
    await refresh();
    await openAsset(a.type, a.key);
    $('reason').value = '';
    status('发布记录已写入，当前修订 ' + a.revision + '。');
});
blank();
status('输入令牌以读取当前租户的资产。');
if (sessionStorage.getItem('ledgerlens.review.access')) {
    $('token').hidden = $('connect').hidden = true;
    document.querySelector('label[for="token"]').hidden = true;
    $('connect').click();
}
