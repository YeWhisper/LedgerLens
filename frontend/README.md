# 澄衡投研工作台前端

这是 LedgerLens 的 Vue 3 前端。研究员导入估值表、检查持仓和查询制度，复核员核对报告及敏感工具调用，运营人员编辑和发布助手配置。权限与业务数据来自同一套 Spring Boot 服务。

## 本机使用

准备 Node.js 22.12 或更高的受支持版本。在 PowerShell 中执行以下命令，Vite 默认把 API 请求转给本机 8217 端口。

~~~powershell
cd D:\java\code\LedgerLens\frontend
npm ci
npm run dev
~~~

打开 `http://127.0.0.1:5173/workbench/`。机构用户可使用 OIDC 登录，也可输入后端签发的访问令牌。本机演示可以在另一个 PowerShell 7 窗口执行以下命令，启动器会用一次性票据打开已登录的 Vue 页面。需要后端的本机部署依赖。

~~~powershell
cd D:\java\code\LedgerLens
.\scripts\start-product.ps1 -Role analyst -Vue
~~~

将 `analyst` 替换成 `reviewer` 可进入复核员工作台，`operator` 可进入配置运营。不同身份可分别使用独立标签页。例如后端改用 8218 端口时，在启动 Vite 前设置 `$env:LEDGER_BACKEND_ORIGIN='http://127.0.0.1:8218'`，启动器相应传入 `-Port 8218`。

## 跟着一份估值表读代码

1. 用研究员身份打开「持仓复核 → 新建复核 → 填入示例」。三笔市值合计 1,000.00 元，单一持仓限额为 30%。CSV 保留原始十进制文本，两步提交分别固定快照编号和请求键。网络中断后可按原内容重试。[录入表单](src/review/NewReview.vue) · [持仓校验与提交](src/review/portfolio.js)
2. 提交后打开报告。AAA 的市值是 300.04 元，BBB 是 300.00 元。虽然展示权重都四舍五入到 30.00%，后端判定只有前者超限。换复核员打开「待我复核」，查看估值来源、制度条款和时间线，填写理由后通过或退回。[报告详情](src/review/ReportDetail.vue)
3. 在「研究助手」问“单一持仓集中度按什么口径计算？请列出制度依据”。可附文档、关联已有快照，或使用已发布的工作流。助手按 SSE 事件更新答复。工具调用进入人工审批时，复核员在持仓复核页用运行编号查看参数并作决定。[会话页面](src/assistant/AssistantPage.vue) · [事件续传](src/assistant/events.js)
4. 运营人员在「配置运营」选择「意图树」，修改匹配词后保存新版本。用样例问题比较新旧版本的预演输出，再填比例和原因发布。另一个人抢先修改同一资产时，页面会提示重新读取版本。[资产编辑与发布](src/operations/OperationsPage.vue)

## 目录

| 目录 | 职责 |
| --- | --- |
| `src/session`、`src/shared` | 机构登录、一次性票据、请求鉴权和错误处理 |
| `src/review` | CSV 导入、报告列表、持仓明细、报告和工具审批 |
| `src/assistant` | 会话历史、文档上传、增量答复和任务进度 |
| `src/operations` | 资产草稿、意图树、版本预演、灰度、回滚和发布历史 |

## 构建与部署

`npm ci` 按锁文件还原依赖，`npm run build` 由 Vite 输出 `dist/`。将产物挂载到浏览器访问的同源路径 `/workbench/`。导航使用 URL 片段。将 `/v1/`、`/v2/`、`/review/config` 与 `/review/exchange` 转发到 Spring Boot，事件流路径 `/v2/runs/{id}/events` 需关闭反向代理响应缓冲并允许长连接。

机构 OIDC 客户端需要登记完整回调地址 `https://工作台域名/workbench/`。访问令牌按标签页保存，模型密钥由 Java 服务读取。开发服务器的代理配置见 [vite.config.js](vite.config.js)。
