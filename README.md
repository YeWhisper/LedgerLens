# 澄衡 LedgerLens · 智能投研与持仓复核平台

LedgerLens 帮助研究员从两期估值表中找出持仓变化，查询当时生效的制度，再把估值快照、计算依据和复核意见留在同一份报告里。

> **一只股票的市值没变，为什么今天超限了？**
>
> 假设 AAA 的市值一直是 29 万元，组合总市值却从 100 万元降到了 90 万元。AAA 的权重就从 **29.00%** 升到了 **32.22%**，越过了 30% 的持仓限额。

1. **定位变动**　在「跨期持仓研究」里选取已签核的上期报告，筛选「新增超限」，对照 AAA 的市值、权重和两期限额。
2. **核对制度**　选中 AAA，点击「查制度原文」，也可以「带入研究助手」继续追问「两期适用的条款有变化吗？」
3. **独立复核**　复核员核对报告中的估值来源和制度依据，填写意见后通过或退回。提交人不能审批自己的报告。

**技术栈**　Java 17 · Spring Boot · AgentScope Java · MyBatis-Plus · PostgreSQL · Vue 3

[本地启动](#从哪里进入) · [接口文档](docs/接口文档.md) · [项目深度分析](docs/项目深度分析.md) · [源码目录](#在-idea-里找代码) · [持仓复核调用链](#跟着一次提交读代码) · [数据库查询示例](#postgresql-里的表怎么查)

<details>
<summary>持仓复核在投研流程中的位置</summary>

跟踪信息 → 形成假设 → 数据验证 → 建模估值 → 给出观点 → 投委会或基金经理决策 → **持仓跟踪** → 观点修正

</details>

## 例一：一份估值表，为什么查出两笔超限？

假设今天要检查「稳健组合」。在「持仓复核 → 新建复核」里选 CNY，填写单一持仓限额 **30%**、估值来源「收盘估值表 A01」、制度条款「单一持仓集中度 §3.2」。点「填入示例」即可得到以下数据，也可以自己导入 UTF-8 CSV。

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

维护人员在「配置运营」中管理意图、工具、知识和工作流。例如要调整助手识别某类问题的规则，可以先保存新版本、预览，再灰度发布或回滚。保存草稿与发布生效是两个操作。[运营操作示例](docs/配置运营示例.md)

如果助手需要调用受保护的工具，运行会暂停并记录这笔申请的编号。另一名复核员核对参数后通过或拒绝，流程按决定继续。申请过期后，清理任务会解除对应等待，工具不会获准执行。手动恢复无法绕过审批，清理旧申请也不会唤醒正在等待新申请的流程。[工作流与工具审批](docs/接口文档.md#flows)

这个例子解决的问题是：**助手在多轮对话里要理解指代、纠正错误，并让制度答案可追溯，而不是凭空回答。** 解法是用意图树把「实体识别」和「制度查询」拆成两条路由，用同一 threadId 的会话记忆补上「它 → 茅台」的指代，再经 `policy_search` 检索到 `DEMO-POLICY-1§2`。运营侧解决「规则怎么安全变更」：资产保存草稿与发布分离，支持版本、试跑、灰度和回滚。

## 从哪里进入

前端和服务接入可查阅[接口文档](docs/接口文档.md)，其中包含完整的持仓复核请求、响应以及研究助手断线续读示例。

在 IDEA 选择 **LedgerLens 本地**，运行 Spring Boot。后端从 `application.yaml` 读取 PostgreSQL 的连接配置，`accounts` 配置在启动时执行 Flyway 迁移。数据库须可连接。使用命令行时将 Spring 活动配置设为 `accounts,deepseek`。

**从旧版升级。** 停止旧实例，执行迁移和授权至 [V17](src/main/resources/db/migration/V17__workbench_provisioning.sql)，再启动新版服务。V17 记录预置账号是否已初始化。若旧库已清空全部账号相关记录，请先核对[升级步骤](docs/部署与接口.md#升级到-v17)，避免重新开户。从 V16 以前的版本升级还要核对[在途审批](docs/部署与接口.md#升级到-v16)。

按 [Vue 前端说明](frontend/README.md) 在 `frontend` 目录启动 Vite，然后打开 [澄衡工作台](http://127.0.0.1:5173/workbench/) 登录。持仓复核、研究助手和配置运营都在这里。Spring Boot 在 `8080` 端口提供 API。

| 账号 | 权限 |
| --- | --- |
| `analyst` 研究员 | 导入估值、提交研究、查看报告 |
| `reviewer` 复核员 | 查看待办，独立复核报告和受保护工具申请 |
| `operator` 运营员 | 审核注册申请，维护工具、模型、知识和工作流配置 |

新库首次初始化时，后端为三个预置账号各生成一个随机初始密码。研究员的密码保存在运行后端的用户主目录 `.ledgerlens/accounts/analyst.password`，另外两份文件按账号命名。新密码使用 PBKDF2 摘要，历史 BCrypt 摘要仍可验密。请分别把初始密码交给对应使用者，保管同目录中的 `signing.pk8`。初始化完成后，重启不会补建已删除的预置账号，也不会重新启用已停用的账号。

员工也可在登录页点「申请注册」，提交工号、姓名和密码，保留首次申请编号。运营员在「注册审批」中查看申请，通过企业通讯录联系本人，核对工号、姓名和申请编号后分配研究员或复核员岗位。申请有效期为 7 天，审批通过后才能登录。运营员无需获取申请人的密码。

本地运行配置使用 DeepSeek。原先独立 PostgreSQL 实例里的历史业务数据仍在原数据库中；要沿用这些数据，请将 `DB_URL`、`DB_USER`、`DB_PASSWORD` 指向该库。机构部署可继续使用 OIDC 模式。[部署与身份配置](docs/部署与接口.md)

## 在 IDEA 里找代码

项目采用**按业务组织的模块化单体**。从 [LedgerLens.java](src/main/java/cn/ledgerlens/LedgerLens.java) 启动 Spring Boot 后端，提供业务接口并执行后台任务，页面由 Vue 3 渲染。IDEA 里看到的 `cn.ledgerlens` 是 Java 包名，对应磁盘上的 [src/main/java/cn/ledgerlens](src/main/java/cn/ledgerlens)。下面的 Java 目录都从这里算起。

第一次读可以先选一个问题。想看**一份报告怎么算出来**，从 `research/review` 进入。想看**聊天为什么能边生成边显示**，从 `gateway` 进入。想看**密码在哪里校验**，从 `security/login` 进入。

### 后端业务目录

| 目录 | 负责什么 | 建议先看 |
| --- | --- | --- |
| [security](src/main/java/cn/ledgerlens/security) | 识别当前用户和租户，校验会话归属与外部地址。`login/` 处理账号、密码和令牌签发，`http/` 验签、限制请求并记录失败。 | `WorkbenchAccounts`、`AccountLoginController`、`SecurityConfig` |
| [research](src/main/java/cn/ledgerlens/research) | 定义持仓、快照和报告。`review/` 接收提交、查询报告和处理复核意见，`execution/` 负责排队、领取任务和执行检查。 | `ResearchController` → `WorkQueue` → `Worker` → `AgentEngine` |
| [gateway](src/main/java/cn/ledgerlens/gateway) | 研究助手的 HTTP 入口。`execution/` 保存会话、执行任务并发布回复片段，`a2a/` 负责与其他智能体通信。 | `GatewayController` → `PlatformStore` → `PlatformWorker` |
| [flow](src/main/java/cn/ledgerlens/flow) | 编排步骤、节点和待办，保存检查点。默认使用 `graph/` 中的 Spring AI Alibaba Graph，关闭 `ledger.flow.graph-enabled` 时使用原有策略执行器。`web/` 提供流程查询和控制接口。 | `FlowEngine`、`FlowStore` |
| [intelligence](src/main/java/cn/ledgerlens/intelligence) | 组织一轮对话。`intent/` 识别意图，`context/` 查记忆和知识，`skill/` 绑定技能，`connector/` 对接企业接口和 MCP 工具，`approval/` 处理敏感工具的人工确认。 | `IntelligenceService.converse` |
| [documents](src/main/java/cn/ledgerlens/documents) | 解析上传的参考材料、提取与问题有关的片段，按配置归档原件。 | `DocumentController`、`Documents` |
| [sandbox](src/main/java/cn/ledgerlens/sandbox) | 按会话管理工作文件，在隔离环境执行允许的操作。 | `SandboxWorkspace` |
| [ops](src/main/java/cn/ledgerlens/ops) | 运营人员维护模型、技能和流程。`asset/` 管理版本和发布，`preview/` 预演草稿，`policy/` 评估输入规则，`distribution/` 分发变更和同步技能。 | `OpsController`、`AssetService` |

### 后端公共目录

| 目录 | 什么时候看 |
| --- | --- |
| [bootstrap](src/main/java/cn/ledgerlens/bootstrap) | 看应用如何初始化模型、执行数据库迁移和检查表结构。 |
| [runtime](src/main/java/cn/ledgerlens/runtime) | 看 `FinancialHarness` 如何组装 AgentScope 智能体、`DeepSeekModels` 如何创建模型、`ModelCallLimiter` 如何限制并发。 |
| [state](src/main/java/cn/ledgerlens/state) | 看 AgentScope 如何通过 JDBC 保存、读取和更新运行状态。业务对话记忆另见 `intelligence/context`。 |
| [observability](src/main/java/cn/ledgerlens/observability) | 排查一条请求经过了哪些步骤。`middleware/` 观察智能体生命周期，`logging/` 输出结构化日志。如果本地还有 `hook/`，该目录目前为空。 |
| [shared](src/main/java/cn/ledgerlens/shared) | 找公共 JSON 编解码、输入隐私处理和统一业务异常。 |
| [starter](src/main/java/cn/ledgerlens/starter) | 看其他 Spring Boot 项目引入组件时如何自动装配。当前应用从 `LedgerLens.java` 启动。 |

### 配置、网页和测试目录

| 目录 | 内容 |
| --- | --- |
| [src/main/resources](src/main/resources) | `application.yaml` 是基础配置，`application-accounts.yaml` 和 `application-demo.yml` 分别提供账号模式、演示模式的配置。 |
| [db/migration](src/main/resources/db/migration) | Flyway 按版本执行的 SQL。查一个字段从哪里来，先在这里搜索表名，再看后续的 `ALTER TABLE`。 |
| [intelligence](src/main/resources/intelligence) | 默认意图树、知识和技能配置。`review-guide/` 放复核技能说明。对应的 Java 执行逻辑在上面的同名业务包里。 |
| [META-INF/spring](src/main/resources/META-INF/spring) · [sandbox](src/main/resources/sandbox) | 前者声明 Starter 自动配置入口，后者存放隔离环境执行的 Python 脚本。 |
| [frontend/src](frontend/src) | 独立的 Vue 3 工作台。`main.js` 挂载应用，`App.vue` 管理导航，`session/` 处理登录，`shared/` 封装 HTTP，`review/`、`assistant/`、`operations/` 分别对应复核、助手和运营。 |
| [src/test/java/cn/ledgerlens](src/test/java/cn/ledgerlens) | 同名子包验证对应业务。`architecture/` 检查模块依赖边界，`testing/` 提供公共测试工具。 |
| [src/test/python](src/test/python) | 验证沙箱工作区脚本的行为。 |

## 跟着一次提交读代码

以研究员提交持仓检查、复核员审批报告为例，可以沿着下面四步打断点。

| 业务动作 | 代码里发生了什么 |
| --- | --- |
| 研究员点「提交检查」 | 页面先导入快照，再携带请求键提交复核任务。相同请求重试时，服务端返回原任务编号。[页面提交](frontend/src/review/portfolio.js) · [ResearchController](src/main/java/cn/ledgerlens/research/review/ResearchController.java) |
| 后台领取任务 | Worker 领取到期任务并提交领取事务，再调用智能体。多个实例可用 `SKIP LOCKED` 跳过其他实例已锁定的行。[Worker](src/main/java/cn/ledgerlens/research/execution/Worker.java) · [WorkQueue](src/main/java/cn/ledgerlens/research/execution/WorkQueue.java) |
| 智能体检查持仓 | `AgentEngine` 向 AgentScope Java 2.0.5 的 `HarnessAgent` 注册本次快照的工具。工作台要求市值汇总和集中度结果齐全，才能生成待复核草稿。[投研入口](src/main/java/cn/ledgerlens/research/execution/AgentEngine.java) · [Harness 配置](src/main/java/cn/ledgerlens/runtime/FinancialHarness.java) |
| 复核员打开报告 | 服务端按租户和访问权限读取持仓与事件。审批时校验复核人与提交人、草稿状态，并在同一事务里写入结论和意见。[报告详情](src/main/java/cn/ledgerlens/research/review/ReviewWorkspace.java) · [审批事务](src/main/java/cn/ledgerlens/research/review/RunStore.java) |

研究助手的入口在 [gateway](src/main/java/cn/ledgerlens/gateway)，对话和技能在 [intelligence](src/main/java/cn/ledgerlens/intelligence)，多节点编排在 [flow](src/main/java/cn/ledgerlens/flow)。流程定义和 Starter 接入样例放在 [examples](examples)，上游 FinXScope 的公开能力及本项目对应实现见[能力对照](docs/十项能力对照.md)。

## 生产环境里怎样处理拥塞和故障

- **并发调用模型。** 持仓检查和研究助手在 AgentScope 的 `onModelCall` 中间件中共用一份并发额度。意图分类和会话摘要通过独立的 Harness 会话使用同一份额度。标准复核包在本地调度工具，无需占用外部模型额度。一个实例默认最多同时执行 8 个模型调用，满额时立即拒绝本次调用。流结束、异常或取消都会释放额度。独立应用通过 `MODEL_MAX_CONCURRENT_CALLS` 设置上限。Starter 宿主使用 `ledger.model.max-concurrent-calls`。部署多个实例时要按供应商的总额度分配，每个实例独立计数。[模型并发中间件](src/main/java/cn/ledgerlens/runtime/ModelCallLimiter.java)
- **持仓复核实例中断。** Worker 领取任务时得到租约和尝试编号，写回时再次校验。租约过期后其他实例可接管并递增尝试编号，旧实例无法覆盖新结果。任务最多尝试三次。[投研队列](src/main/java/cn/ledgerlens/research/execution/WorkQueue.java)
- **研究助手长时间等待模型。** 网关独立续租，流程心跳也会在同一事务内续流程和网关两份租约。其他实例跳过仍在有效执行的主流程。过期接管时更换执行轮次，保留业务尝试号。流程占用不会耗尽三次业务尝试，已完成的节点可从检查点回放。外部请求仍可能重复，需由对端按幂等键去重，结果不明时核对收据。[网关 Worker](src/main/java/cn/ledgerlens/gateway/execution/PlatformWorker.java) · [编排与恢复](docs/编排示例.md)
- **频繁查看进度。** 读取投研时间线时，数据库在同一条查询中校验租户与报告归属，只返回事件列。页面反复读取进度时，可省去为鉴权而读取和反序列化整份报告的开销。[时间线查询](src/main/java/cn/ledgerlens/research/review/RunStore.java)

`ledgerlens.model.calls.active` 和 `ledgerlens.model.calls.rejected` 分别记录在途模型调用数和累计拒绝数。默认并发值是配置起点。实例容量、端到端 P95/P99 延迟及故障恢复时间仍需在目标环境实测。[部署参数与指标](docs/部署与接口.md) · [跨服务与隔离执行](docs/跨服务与隔离执行.md)

## PostgreSQL 里的表怎么查

按 [V1 到 V17 的迁移脚本](src/main/resources/db/migration) 统计，项目共建了 **31 张业务表**。另外常见的 `flyway_schema_history` 由 Flyway 管理，用来记录哪些迁移已经执行。脚本版本号和表的数量没有一一对应关系。例如 V15 新建了 4 张账号相关表，V16 给已有的 `flow_instance` 增加了 `waiting_approval_id`。

平时先看下面几个入口就够了。**查登录看 `workbench_account`，查报告看 `research_run`，查聊天看 `gw_run`。** 其他表把原始输入、执行过程和最终结果分开保存。一份报告从提交到审批会留下多条时间线记录，一次提问也可以产生很多条回复片段。

### 例子一 · 研究员登录后连续问了两个问题

1. **登录。** 在账号模式下，`analyst` 向 `POST /v1/session/login` 提交账号密码。[WorkbenchAccounts](src/main/java/cn/ledgerlens/security/login/WorkbenchAccounts.java) 从 `workbench_account` 读取账号，验密后复核账号信息并登记 `workbench_session`。[AccountLoginController](src/main/java/cn/ledgerlens/security/login/AccountLoginController.java) 签发有效期一小时的 JWT。表里的 `password_hash` 不能当登录密码使用。
2. **第一次提问。** 新建会话，输入“单一持仓集中度怎么算？”。页面请求 `POST /v2/runs`。[PlatformStore](src/main/java/cn/ledgerlens/gateway/execution/PlatformStore.java) 创建一条 `gw_thread`，再创建一条归属于它的 `gw_run`。页面拿到 `threadId` 和 `runId` 就可以订阅进度。
3. **边生成边读。** [PlatformWorker](src/main/java/cn/ledgerlens/gateway/execution/PlatformWorker.java) 领取任务，通过 `FlowEngine` 调用 [IntelligenceService](src/main/java/cn/ledgerlens/intelligence/IntelligenceService.java)。模型发出的正文片段和工具进度写入 `gw_event`。页面通过 `GET /v2/runs/{runId}/events` 接收 SSE，断线后用最后收到的 `seq` 作为 `Last-Event-ID` 续读。[前端接收代码](frontend/src/assistant/runStream.js)
4. **继续追问。** 再问“刚好等于上限怎么算？”，沿用同一个 `threadId`，生成新的 `runId`。现在是 **1 条会话、2 条任务、多条事件**。打开历史时，页面直接读 `gw_run.result` 里的最终答案。排查中途输出时才需要按顺序看 `gw_event`。

退出登录只撤销当前登录会话，修改密码会撤销该账号的全部会话。`accounts` 模式下，网关读取事件页前和逐帧发送前都会复核会话。发现撤销后停止输出，旧令牌重连返回 401。重新登录后可用原游标续读，后台任务仍会继续。[事件流限制](docs/接口文档.md#assistant)

| 表名 | 一条记录表示什么 |
| --- | --- |
| `workbench_account` | 一个本地账号的用户名、租户、角色、密码摘要、启用状态、连续失败次数和锁定时间。 |
| `workbench_session` | 一次登录的会话编号、账号、岗位和到期时间。与研究助手的对话线程分开存储。 |
| `gw_thread` | 一段会话，包含标题和归属人。 |
| `gw_run` | 一次提问，保存请求内容、执行计划、排队和重试状态、最终回答。通过 `thread_id` 找到会话。 |
| `gw_event` | 一条页面可接收的事件。按 `run_id` 筛选，按 `seq` 排序。收尾时还会发送完整答案，直接拼接全部正文事件会重复。 |
| `gw_document` | 一份上传材料的文件名、类型、摘要、解析后的片段和元数据。 |
| `document_archive` | 开启归档后，一份原件的上传进度。成功写入对象存储后清空暂存的文件字节。 |
| `hitl_request` | 一次敏感工具调用的审批申请，包含参数、审批人、决定、过期时间和执行回执。 |

### 例子二 · 为什么 AAA 超限的报告被退回了

先在 `research_run` 找报告，再按 `tenant + snapshot_id` 找到当时的估值快照，最后用报告的 `id` 查 `run_event.run_id`。这样既能核对当时的持仓金额，也能知道谁在什么时候退回、写了什么意见。

| 表名 | 用途 |
| --- | --- |
| `snapshot` | 保存一次导入的持仓数据、导入人和时间。复核旧报告时仍能找到原始输入。 |
| `research_run` | 一次持仓检查及其报告。保存快照编号、请求键、状态、执行结果，`parent_id` 可关联上一份报告。 |
| `run_event` | 报告时间线，记录发生的动作、操作人、说明和时间。报告审批查这里，敏感工具审批查 `hitl_request`。 |

### 其余 20 张表在什么情况下用

| 场景 | 表名 | 用途 |
| --- | --- | --- |
| 账号管理 | `workbench_application` | 员工提交的待审申请，包含工号、姓名、密码摘要和提交时间。 |
| 账号管理 | `workbench_request_limit` | 按来源统计时间窗口内的请求次数。 |
| 账号管理 | `workbench_account_event` | 注册、审批、登录、改密和退出等操作的审计记录。 |
| 账号管理 | `workbench_provisioning` | 全库只保留一条初始化标记，撤销预置账号后重启也不会补建。 |
| 流程执行 | `flow_instance` | 一次流程的计划、运行状态、执行租约和结果。主流程的 `id` 对应 `gw_run.id`，等待工具审批时 `waiting_approval_id` 对应 `hitl_request.id`。 |
| 流程执行 | `flow_step` | 一个步骤的顺序与状态。 |
| 流程执行 | `flow_checkpoint` | 步骤内某个节点的执行次数、状态和输出，恢复时据此识别已完成的节点。 |
| 流程执行 | `flow_event` | 节点和流程的状态变化。排查卡在哪一步时看这里。 |
| 流程执行 | `flow_todo` | 智能体拆出的待办事项、顺序与完成情况。 |
| 流程执行 | `gw_mount` | 将子流程的 `child_id` 关联回上层网关任务的 `run_id`。 |
| 对话记忆 | `intel_turn` | 一个智能体节点的一轮问答和依据。同一次网关任务可以调用多个节点。 |
| 对话记忆 | `intel_memory` | 从历史对话中提取、可供后续检索的事实和重要程度。 |
| 对话记忆 | `intel_summary` | 某段会话的摘要，供后续追问使用。 |
| 对话记忆 | `intel_profile` | 按用户保存的偏好等信息，可跨会话使用。 |
| 运行状态 | `agent_state` | AgentScope 在某个运行会话下保存的状态和版本号。查用户看到的聊天记录应读 `gw_run`。 |
| 配置运营 | `ops_asset` | 一项配置当前的稳定版本、候选版本和灰度比例。 |
| 配置运营 | `ops_version` | 某个版本的完整配置内容及作者。 |
| 配置运营 | `ops_release` | 谁在何时发布、调整灰度或回滚，以及操作原因。 |
| 沙箱工作区 | `sandbox_session` | 某段会话对应的工作区、所属租户和更新时间。 |
| 沙箱工作区 | `sandbox_file` | 工作区内一个文件的名称和内容。 |

### 在 PostgreSQL 里对照查看

下面是只读查询。先确认数据库和 Schema，再看账号、最近的助手任务和各类事件数量。示例使用本地账号 `analyst`，省略了密码摘要、问题原文和回答正文。

```sql
-- 表没找到时，先核对当前连接是否和后端指向同一个库。
SELECT current_database() AS database_name, current_schema() AS schema_name,
       to_regclass('public.workbench_account') AS account_table;

SELECT username, tenant_id, role_name, enabled, failures, locked_until
FROM public.workbench_account
WHERE username = 'analyst';

-- 同一 thread_id 下有几条记录，就代表这个会话提交过几次任务。
SELECT r.thread_id, r.id AS run_id, r.state, r.attempt, r.resume_epoch,
       f.status AS flow_status, f.waiting_approval_id, r.created_at
FROM public.gw_run r
LEFT JOIN public.flow_instance f ON f.id = r.id AND f.tenant = r.tenant AND f.owner_id = r.owner_id
JOIN public.workbench_account a ON a.tenant_id = r.tenant AND a.username = r.owner_id
WHERE a.username = 'analyst'
ORDER BY r.created_at DESC
LIMIT 10;

-- 看最近一次任务有没有产生正文、调用工具、结束或报错。
WITH latest AS (
    SELECT r.id
    FROM public.gw_run r
    JOIN public.workbench_account a ON a.tenant_id = r.tenant AND a.username = r.owner_id
    WHERE a.username = 'analyst'
    ORDER BY r.created_at DESC
    LIMIT 1
)
SELECT e.event ->> 'type' AS event_type, count(*) AS event_count,
       min(e.seq) AS first_seq, max(e.seq) AS last_seq
FROM public.gw_event e
JOIN latest ON latest.id = e.run_id
GROUP BY e.event ->> 'type'
ORDER BY min(e.seq);
```

如果 `account_table` 返回 `NULL`，先核对后端连接的数据库和 Schema，再检查 [V13 账号迁移](src/main/resources/db/migration/V13__workbench_account.sql) 是否已执行。账号存在但还没提过问题时，后两条查询返回空结果是正常的。
