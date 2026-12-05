# 澄衡 LedgerLens · 投研复核工作台

澄衡是用 Java 17、Spring Boot、AgentScope Java 2.0.5 和 PostgreSQL 实现的金融智能体底座。项目参照 FinXScope 的公开架构独立开发。可以拿两条业务线学习：在通用助手里追问制度、查看工具证据和工作流进度，在投研复核接口里导入估值、复算集中度并由另一人审批。十项能力的实现位置和仍需机构验证的部分见[逐项对照](docs/十项能力对照.md)。[上游案例](https://github.com/agentscope-ai/agentscope-java/blob/main/docs/v2/zh/blogs/usecases/finxscope.md)

## 打开工作台

Windows 上双击 [启动澄衡.cmd](启动澄衡.cmd)，按回车以研究员身份进入。需要 Java 17、PowerShell 7.2+ 和 PostgreSQL 的命令行程序。本机工作台默认监听 http://127.0.0.1:8217/ 。首次启动会创建专用数据库，以后可以关闭网页、重新登录或重启服务，继续处理同一批报告。

1. 在「新建复核」里点「填入示例」，也可以导入自己的 UTF-8 CSV。填写估值来源和制度条款后，点「提交检查」。
2. 打开「稳健组合」。组合市值为 1,000.00 元，三笔持仓中两笔超限。AAA 是 300.04 元，BBB 是 300.00 元，显示权重都是 30.00%。系统用原始金额比较 30% 限额，因此仅前者超限。
3. 展开「执行与复核记录」，可以看到两次业务工具调用，以及官方 AgentScope Java Harness 的运行记录。再次双击启动器，选「2 复核员」，从待办打开报告，填写意见后通过或退回。研究员刷新即可看到结论。
4. 顶栏的「研究助手」支持连续提问。启动器中的「3 运营员」可进入「配置运营」维护工具和工作流。本机的三个身份供同一 Windows 用户切换体验，机构部署通过身份提供方分配权限。

本机数据保存在 Windows 用户目录的 %LOCALAPPDATA%/LedgerLens/product。数据库密码和签名私钥用当前 Windows 用户的 DPAPI 加密。服务启动后可以关闭命令窗口。停止服务使用以下命令。

~~~powershell
pwsh -File .\scripts\start-product.ps1 -Stop
~~~

### 产品请求如何经过 Harness

「提交检查」先导入不可变估值快照，再提交 HOLDINGS_REVIEW 任务。Worker 领取任务后，AgentEngine 建立官方 HarnessAgent 并调用它。模型选择 portfolio_overview 和 concentration_check，两个 Java 工具从同一快照读取准确金额。任何一个结果缺失，任务会重试，达到上限后标记失败。报告、工具事件和复核意见保存在 PostgreSQL。通用研究助手也通过同一个 Harness 工厂调用 streamEvents，其业务技能按当前身份注册。[Harness 工厂](src/main/java/cn/ledgerlens/runtime/FinancialHarness.java) · [投研入口](src/main/java/cn/ledgerlens/research/AgentEngine.java) · [通用助手入口](src/main/java/cn/ledgerlens/intelligence/IntelligenceService.java)

### 机构部署与登录

使用正式模型及 JWT 验签配置启动应用，对外提供 HTTPS。工作台使用授权码和 PKCE（S256）。在身份提供方注册浏览器公共客户端，将实际域名下的 /review/index.html 登记为精确回调地址，允许该来源向 token 端点交换授权码。配置 PRODUCT_OIDC_AUTHORIZATION_URI、PRODUCT_OIDC_TOKEN_URI、PRODUCT_OIDC_CLIENT_ID 和 PRODUCT_OIDC_SCOPES。访问令牌应包含配置的 audience、tenant_id、sub 及对应岗位所需 scope。研究员需要 research ingest，复核员需要 review，配置运营员需要 research ops。正式数据库先执行 Flyway 迁移。启动器默认的本机模型使用可复验的工具选择，接入真实模型使用 MODEL_ORIGIN、MODEL_API_KEY 和 MODEL_NAME。[部署参数与迁移](docs/部署与接口.md)

## 开发与脚本示例

先在 IDEA 打开 [pom.xml](pom.xml)，选择 JDK 17，或在项目目录使用 Maven 3.9 执行以下命令。单元测试使用本地编程模型、测试夹具或回环服务。首次构建需能下载 Maven 依赖。

```powershell
mvn test
mvn package
```

有 Windows PostgreSQL 命令行程序后，可以运行整套演示。把示例目录换成自己的 PostgreSQL `bin` 位置，使用 PowerShell 7.2+。脚本使用临时集群和演示签名密钥，自动运行报告复核、单 Agent、三节点 DAG、父子工作流、实时 SSE 和审批示例。加上 `-AllWorkflows` 会逐一发布并执行九种模式。交付包根目录已附可执行 JAR。模型采用可复验的演示响应，SDK 仍负责工具分派与事件流转。

```powershell
pwsh -File .\scripts\demo.ps1 -PostgresBin 'D:\db\PostgreSQL 18\bin' -AllWorkflows -Interactive
```

按脚本输出的本地地址访问 `/studio/index.html`，填写 research 令牌。另开 `/console/index.html`，用 ops 令牌管理资产。按 Enter 结束本次演示。数据库、身份服务、在线模型、Redis 以及媒体服务的安装、分配和联调可在阅读代码后进行。[部署与接口](docs/部署与接口.md)

## 从一个问题找到源码

| 你要看什么 | 从哪开始 |
| --- | --- |
| 输入“我是稳健型，茅台的股票代码”，再追问“它的集中渡规则” | [两轮对话实验](docs/意图记忆与技能示例.md)，跟踪识别证券代码、指代消解、工具选择和制度证据 |
| 三个 Agent 分工取证并合并结果，观察中断后重跑范围 | [九种编排示例](docs/编排示例.md) 和 [工作流定义](examples/workflows.json) |
| 在运行中的服务发布规则，再灰度或回滚 | [运营台示例](docs/配置运营示例.md) |
| 一笔 300.04 元持仓，显示权重 30.00%，为什么仍超过 30% 限额 | [源码练习与面试](docs/学习与面试.md)，从未舍入比较跟到幂等、接管及审批 |
| 接入外部模型、企业工具或真实数据库 | [部署与接口](docs/部署与接口.md) 和[能力对照](docs/十项能力对照.md) |

独立 JAR 同时提供 A2A 同步与流式服务。跨服务发现、Docker/Podman 隔离计算、OSS 原文存档和 Spring Boot Starter 的运行例子见[跨服务与隔离执行](docs/跨服务与隔离执行.md)。

## 架构与源码入口

澄衡采用按业务组织的模块化单体架构。一个 Maven 模块生成可独立启动的应用 JAR 和供其他 Spring Boot 应用引入的 Starter JAR。独立启动时，HTTP 接口和后台 Worker 在同一个进程中运行。PostgreSQL 保存任务、结果和事件，多实例也可以从同一张任务表领活。应用入口在 [LedgerLens.java](src/main/java/cn/ledgerlens/LedgerLens.java)。

| 从用户的动作开始 | 请求和后台怎样衔接 | 看哪里 |
| --- | --- | --- |
| 导入估值，问“哪些持仓超过 30%？” | `POST /v1/runs` 把快照绑定到任务，写入 `research_run`。`Worker` 通过 `WorkQueue` 领取任务，`AgentEngine` 调用持仓工具，`Domain.concentration` 判定超限。生成草稿后，另一个账号可以审批。 | [ResearchApi](src/main/java/cn/ledgerlens/research/ResearchApi.java) · [RunStore](src/main/java/cn/ledgerlens/research/RunStore.java) · [Worker](src/main/java/cn/ledgerlens/research/Worker.java) · [AgentEngine](src/main/java/cn/ledgerlens/research/AgentEngine.java) · [Domain](src/main/java/cn/ledgerlens/research/Domain.java) |
| 在工作台问“茅台的股票代码”，再追问“它的集中度规则” | `POST /v2/runs` 经 `GatewayApi` 写入 `gw_run`。`PlatformWorker` 领取任务，交给 `FlowEngine` 执行。节点调用 `IntelligenceService` 读取上一轮实体、选择工具并检索条款。页面通过 SSE 读取同一任务的事件。 | [GatewayApi](src/main/java/cn/ledgerlens/gateway/GatewayApi.java) · [PlatformStore](src/main/java/cn/ledgerlens/gateway/PlatformStore.java) · [PlatformWorker](src/main/java/cn/ledgerlens/gateway/PlatformWorker.java) · [FlowEngine](src/main/java/cn/ledgerlens/flow/FlowEngine.java) · [IntelligenceService](src/main/java/cn/ledgerlens/intelligence/IntelligenceService.java) |

根包只保留启动类和面向宿主的运行观测扩展。投研报告由 `research.Worker` 处理，工作台会话由 `gateway.PlatformWorker` 处理。网关通过投研模块的 `PortfolioSnapshots.read` 绑定估值，两条路径使用同一套集中度规则。[快照读取](src/main/java/cn/ledgerlens/research/PortfolioSnapshots.java) · [集中度判定](src/main/java/cn/ledgerlens/research/Domain.java)

| 在 IDEA 里展开 | 什么时候读 |
| --- | --- |
| [research](src/main/java/cn/ledgerlens/research) | 导入估值、检查集中度、生成报告和双人复核 |
| [gateway](src/main/java/cn/ledgerlens/gateway) | 工作台请求、任务领取、SSE 续传和 A2A 消息 |
| [documents](src/main/java/cn/ledgerlens/documents) | 文档上传、提取证据和原文归档 |
| [sandbox](src/main/java/cn/ledgerlens/sandbox) | 会话文件读写和隔离执行 |
| [flow](src/main/java/cn/ledgerlens/flow) | 看 DAG 中哪些节点可以并行、节点完成后如何保存结果、重启后如何恢复 |
| [intelligence](src/main/java/cn/ledgerlens/intelligence) | 看“它”如何还原成“茅台”、规则如何选中制度检索工具 |
| [ops](src/main/java/cn/ledgerlens/ops) | 看规则版本怎样发布、灰度和回滚 |
| [state](src/main/java/cn/ledgerlens/state) · [observability](src/main/java/cn/ledgerlens/observability) · [starter](src/main/java/cn/ledgerlens/starter) | 分别对应 AgentScope 状态存储、运行日志与追踪、宿主应用自动配置 |

身份与会话归属统一由 [security](src/main/java/cn/ledgerlens/security) 校验。[bootstrap](src/main/java/cn/ledgerlens/bootstrap) 放模型配置和数据库启动检查，[shared](src/main/java/cn/ledgerlens/shared) 放通用异常、JSON 和文本脱敏。所有模块共用一个 PostgreSQL 数据库。模块依赖回归测试会检查编译结果中的包依赖环。[ModuleBoundariesTest](src/test/java/cn/ledgerlens/architecture/ModuleBoundariesTest.java)

仓库顶层的 [examples](examples) 放可修改的输入和接入样例，[scripts](scripts) 放启动与验证脚本，[deploy](deploy) 放部署所需的可选文件。数据库表在 [db/migration](src/main/resources/db/migration)，工作台页面在 [static/studio](src/main/resources/static/studio)。根目录两个 JAR 是已经编译好的交付物。

真实银行系统上线还需要在目标环境完成授权联调、真实模型评测、容量压测和故障演练。项目中的“教学制度”和模拟估值均为演示数据。
