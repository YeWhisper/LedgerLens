// 各资产的起始配置沿用后端内置运营台的示例。点击保存后才写入当前租户。
export const names = {
    AGENT: '智能体',
    SKILL: '技能',
    TOOL: '外部工具',
    INTENT: '意图树',
    MODEL: '模型',
    GATEWAY: '网关规则',
    WORKFLOW: '工作流',
    KNOWLEDGE: '知识源'
};
export const examples = {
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
    MODEL: {modelName: 'deepseek-flash', maxTokens: 512, temperature: 0.2},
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
