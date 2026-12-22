// 只翻译结构化工具名，保留回答原文和运营配置的自定义工具标识。
const names = new Map([
  ['entity_summary', '提取金融实体'],
  ['policy_search', '检索限额与复核制度'],
  ['report_checklist', '查看报告披露清单'],
  ['review_guide', '查阅复核指南'],
  ['sensitive_transfer', '生成模拟转账复核回单'],
  ['snapshot_overview', '查看持仓快照概览'],
  ['snapshot_limits', '复算持仓集中度与超限头寸'],
  ['sandbox_limits', '在沙箱中复核持仓集中度'],
  ['widget_exposure', '更新头寸占比图'],
  ['widget_weights', '更新权重占比图'],
  ['run_workflow', '运行子工作流'],
  ['flow_decision', '提交步骤总结与执行决定'],
  ['plan_todo_steps', '制定任务清单'],
  ['append_todo_step', '追加任务步骤'],
  ['list_todo_steps', '查看任务清单'],
  ['current_todo_step', '查看当前步骤'],
  ['finish_todo_step', '完成当前步骤'],
  ['skip_todo_step', '跳过当前步骤'],
  ['fail_todo_step', '标记当前步骤失败']
])

export function toolName(name) {
  return names.get(name) ?? (name || '未命名工具')
}
