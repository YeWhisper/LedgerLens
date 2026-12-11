# 澄衡 LedgerLens · 投研复核工作台

澄衡帮投研团队完成每天收盘后的一件事：**从估值表中找出超过持仓限额的证券，把计算依据和复核意见留在同一份报告里。**

研究员导入估值，系统按该组合的限额逐笔检查。另一位复核员打开报告，可以看到用的是哪天的估值、哪一条制度、哪几笔超限，然后决定通过或退回。以后再查这份报告，看到的是当时使用的快照和当时留下的意见。

## 例一：一份估值表，为什么查出两笔超限？

假设今天要检查「稳健组合」。在「持仓复核 → 新建复核」里选 CNY，填写单一持仓限额 **30%**、估值来源「收盘估值表 A01」、制度条款「单一持仓集中度 §3.2」。点「填入示例」即可得到以下数据，也可以自己导入 UTF-8 CSV。

## 投研工作流： 跟踪信息 → 形成假设 → 数据验证 → 建模估值 → 给出观点 → 投委会/基金经理决策 → 持仓跟踪 → 观点修正


~~~csv
证券代码,市值
AAA,300.04
BBB,300.00
CCC,399.96
~~~

这三笔合计 **1,000.00 元**，单笔允许的最高金额是 **300.00 元**。提交检查后，报告按市值从高到低展示持仓。

| 证券 | 市值（元） | 页面显示的权重 | 检查结论 |
| --- | ---: | ---: | --- |
| CCC | 399.96 | 40.00% | 超限 |
| AAA | 300.04 | 30.00% | 超限 |
| BBB | 300.00 | 30.00% | 限额内 |

AAA 和 BBB 显示的权重相同，但 AAA 超了 4 分钱，BBB 刚好等于限额。Java 用原始十进制金额判定是否严格超限，权重最后才四舍五入。模型负责选择检查工具，金额、权重和超限标记均来自该快照的计算结果。[集中度计算](src/main/java/cn/ledgerlens/research/Domain.java)

这个例子解决的问题是：**限额判定不能被四舍五入后的展示权重误导，复核还要有依据、有职责分离。** 解法是把「判定」和「展示」分开，先用原始十进制金额交叉相乘（`市值 × 100` 大于 `总市值 × 限额百分比` 才算严格超限），权重最后才四舍五入，所以 AAA 超 4 分钱被判超限，BBB 精确踩线被判限额内。报告绑定估值快照、来源和制度条款，复核结论与意见在同一事务写入，提交人不能审批自己的报告。

复核员在「待我复核」中打开草稿，展开「估值与制度依据」核对来源。假设需要补充说明，可以填写「请补充 CCC 超限的原因和处置说明」，再点「退回报告」。研究员刷新后能看到退回状态和复核意见。若复核员确认计算无误，也可填写意见并通过。原有两笔超限仍会显示。提交人不能审批自己的报告。[复核记录与审批](src/main/java/cn/ledgerlens/research/review/RunStore.java)

## 例二：在研究助手里追问制度

进入「研究助手」，在同一会话先问 **“茅台的股票代码是什么？”**，再问 **“它的集中度规则是什么？”**。第一问走证券实体识别，示例词典把茅台映射为 600519。第二问沿用会话中的证券信息，查询配置的制度知识。使用仓库的教学知识时，可以在证据中找到 `DEMO-POLICY-1§2`。一份持仓究竟有没有超限，仍要在「持仓复核」中提交该组合的实际估值。[对话示例与制度出处](docs/意图记忆与技能示例.md)

维护人员使用第三个页面「配置运营」管理意图、工具、知识和工作流。例如要调整助手识别某类问题的规则，可以先保存新版本、预览，再灰度发布或回滚。保存草稿与发布生效是两个操作。[运营操作示例](docs/配置运营示例.md)

这个例子解决的问题是：**助手在多轮对话里要理解指代、纠正错误，并让制度答案可追溯，而不是凭空回答。** 解法是用意图树把「实体识别」和「制度查询」拆成两条路由，用同一 threadId 的会话记忆补上「它 → 茅台」的指代，再经 `policy_search` 检索到 `DEMO-POLICY-1§2`。运营侧解决「规则怎么安全变更」：资产保存草稿与发布分离，支持版本、试跑、灰度和回滚。

## 从哪里进入

前端和服务接入可查阅[接口文档](docs/接口文档.md)，其中包含完整的持仓复核请求、响应以及研究助手断线续读示例。

在 IDEA 选择 **LedgerLens 本地**，运行 Spring Boot。后端从 `application.yaml` 读取 PostgreSQL 的连接配置，`accounts` 配置在启动时执行 Flyway 迁移。数据库须可连接。使用命令行时将 Spring 活动配置设为 `accounts,deepseek`。

打开 `http://127.0.0.1:8080/` 登录内置工作台。使用独立 [Vue 前端](frontend/README.md) 时打开 `http://127.0.0.1:5173/workbench/`。两个页面都向同一个后端提交用户名和密码。

| 账号 | 权限 |
| --- | --- |
| `analyst` 研究员 | 导入估值、提交研究、查看报告 |
| `reviewer` 复核员 | 查看待办，独立通过或退回报告 |
| `operator` 运营员 | 维护工具、模型、知识和工作流配置 |

首次启动时，后端为三个岗位各生成一个随机初始密码。研究员的密码保存在运行后端的用户主目录 `.ledgerlens/accounts/analyst.password`，另外两份文件按账号命名。数据库保存 BCrypt 摘要。请分别把初始密码交给对应使用者，保管同目录中的 `signing.pk8`。重启沿用已有账号和签名密钥。

本地运行配置使用 DeepSeek。原先独立 PostgreSQL 实例里的历史业务数据仍在原数据库中；要沿用这些数据，请将 `DB_URL`、`DB_USER`、`DB_PASSWORD` 指向该库。机构部署可继续使用 OIDC 模式。[部署与身份配置](docs/部署与接口.md)

## 在 IDEA 里找代码

打开 [cn.ledgerlens](src/main/java/cn/ledgerlens) 后，先选业务，再看子包。工作台作为一个 Spring Boot 应用部署。

| 想看什么 | 从哪里开始 |
| --- | --- |
| 谁提交了报告，谁能复核 | [research/review](src/main/java/cn/ledgerlens/research/review) 接收请求、读取报告和处理审批。[research/execution](src/main/java/cn/ledgerlens/research/execution) 领取任务并执行持仓检查。 |
| 助手如何理解追问、选择工具 | [intelligence/intent](src/main/java/cn/ledgerlens/intelligence/intent) 识别意图，[context](src/main/java/cn/ledgerlens/intelligence/context) 提供记忆和知识依据，[skill](src/main/java/cn/ledgerlens/intelligence/skill) 注册工具。需要人工确认的调用进入 [approval](src/main/java/cn/ledgerlens/intelligence/approval)。 |
| 消息如何排队、断线后如何续看 | [gateway/execution](src/main/java/cn/ledgerlens/gateway/execution) 保存任务和带游标的事件。其他智能体访问工作台时使用 [gateway/a2a](src/main/java/cn/ledgerlens/gateway/a2a)。 |
| 多节点怎样执行，配置怎样上线 | [flow/strategy](src/main/java/cn/ledgerlens/flow/strategy) 决定下一批节点。[ops/asset](src/main/java/cn/ledgerlens/ops/asset) 管理配置版本，[ops/distribution](src/main/java/cn/ledgerlens/ops/distribution) 同步技能目录和缓存变更。 |

## 跟着一次提交读代码

项目是**按业务组织的模块化单体**。一个 Spring Boot 应用同时提供网页、HTTP 接口和后台 Worker。PostgreSQL 保存快照、任务、报告和审批事件。学习时先读下面这条路径，再按兴趣进入研究助手和工作流模块。

| 业务动作 | 代码里发生了什么 |
| --- | --- |
| 研究员点「提交检查」 | 页面先导入快照，再携带请求键提交复核任务。相同请求重试时，服务端返回原任务编号。[页面提交](src/main/resources/static/review/import.js) · [ResearchController](src/main/java/cn/ledgerlens/research/review/ResearchController.java) |
| 后台领取任务 | Worker 领取到期任务并提交领取事务，再调用智能体。多个实例可用 `SKIP LOCKED` 跳过其他实例已锁定的行。[Worker](src/main/java/cn/ledgerlens/research/execution/Worker.java) · [WorkQueue](src/main/java/cn/ledgerlens/research/execution/WorkQueue.java) |
| 智能体检查持仓 | `AgentEngine` 向 AgentScope Java 2.0.5 的 `HarnessAgent` 注册本次快照的工具。工作台要求市值汇总和集中度结果齐全，才能生成待复核草稿。[投研入口](src/main/java/cn/ledgerlens/research/execution/AgentEngine.java) · [Harness 配置](src/main/java/cn/ledgerlens/runtime/FinancialHarness.java) |
| 复核员打开报告 | 服务端按租户和访问权限读取持仓与事件。审批时校验复核人与提交人、草稿状态，并在同一事务里写入结论和意见。[报告详情](src/main/java/cn/ledgerlens/research/review/ReviewWorkspace.java) · [审批事务](src/main/java/cn/ledgerlens/research/review/RunStore.java) |

研究助手的入口在 [gateway](src/main/java/cn/ledgerlens/gateway)，对话和技能在 [intelligence](src/main/java/cn/ledgerlens/intelligence)，多节点编排在 [flow](src/main/java/cn/ledgerlens/flow)。流程定义和 Starter 接入样例放在 [examples](examples)，上游 FinXScope 的公开能力及本项目对应实现见[能力对照](docs/十项能力对照.md)。

## 生产环境里怎样处理拥塞和故障

- **并发调用模型。** 持仓检查和研究助手在 AgentScope 的 `onModelCall` 中间件中共用一份并发额度。意图分类和会话摘要通过独立的 Harness 会话使用同一份额度。标准复核包在本地调度工具，无需占用外部模型额度。一个实例默认最多同时执行 8 个模型调用，满额时立即拒绝本次调用。流结束、异常或取消都会释放额度。独立应用通过 `MODEL_MAX_CONCURRENT_CALLS` 设置上限。Starter 宿主使用 `ledger.model.max-concurrent-calls`。部署多个实例时要按供应商的总额度分配，每个实例独立计数。[模型并发中间件](src/main/java/cn/ledgerlens/runtime/ModelCallLimiter.java)
- **实例中断或模型失败。** 投研 Worker 领取任务时得到租约和尝试编号，写回时再次校验。实例中断后任务可由其他实例接管，旧实例无法覆盖新结果。模型调用失败走有上限的重试，最多三次。持续过载时任务可能进入失败状态。工作流网关为在途任务续租，单个任务的数据库续租异常不会中断本轮其他任务的续租。[投研队列](src/main/java/cn/ledgerlens/research/execution/WorkQueue.java) · [网关 Worker](src/main/java/cn/ledgerlens/gateway/execution/PlatformWorker.java)
- **频繁查看进度。** 读取投研时间线时，数据库在同一条查询中校验租户与报告归属，只返回事件列。页面反复读取进度时，可省去为鉴权而读取和反序列化整份报告的开销。[时间线查询](src/main/java/cn/ledgerlens/research/review/RunStore.java)

`ledgerlens.model.calls.active` 和 `ledgerlens.model.calls.rejected` 分别记录在途模型调用数和累计拒绝数。默认并发值是配置起点。实例容量、端到端 P95/P99 延迟及故障恢复时间仍需在目标环境实测。[部署参数与指标](docs/部署与接口.md) · [跨服务与隔离执行](docs/跨服务与隔离执行.md)
