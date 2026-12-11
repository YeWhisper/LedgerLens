# 澄衡项目开发约定

## 后端智能体

- 持仓检查、标准复核包和研究助手统一使用 `HarnessAgent`。排查时沿 Controller、后台任务、工具注册一直看到实际的 `call` 或 `streamEvents`。工作队列、权限检查和金融计算由相应业务模块负责。
- 先读 [AgentScope Java 2.x 中文文档](https://java.agentscope.io/v2/zh/docs)、[快速开始](https://java.agentscope.io/v2/zh/docs/quickstart)、[中间件](https://java.agentscope.io/v2/zh/docs/building-blocks/middleware) 和 [V1 迁移指南](https://java.agentscope.io/v2/zh/docs/change-log)。项目版本取自 [pom.xml](pom.xml) 的 `agentscope.version`。文档入口与依赖版本有差异时，用该版 SDK 的签名和源码核实。
- 通过 `MiddlewareBase` 接入生命周期观测、限流等横切逻辑。优先复用框架已有中间件。改动 SDK 调用时检查类型、构造器和方法的弃用标记，迁移到受支持的接口。
- DeepSeek 使用项目已有的提供方。租户、快照、工具白名单和审批结果由服务端绑定。日志只记录定位问题所需的标识、状态、耗时和用量。

## Java 与模块组织

- 新增和修改的 Java 代码严格遵守[《阿里巴巴 Java 开发手册》及 P3C 规则](https://github.com/alibaba/p3c)。包名小写，类用 UpperCamelCase，方法和变量用 lowerCamelCase，常量用 UPPER_SNAKE_CASE。HTTP 控制器按业务命名为 `XxxController`。
- 保持按业务组织的模块化单体。同一业务内区分 HTTP 入口、执行、存储等职责。控制器负责协议转换，权限、事务、幂等和金融计算放在对应的业务边界内。
- 类、接口、枚举和记录写中文 Javadoc 说明用途。关键分支解释为何这样处理，尤其是金额精度、并发写回、审批和重试。控制语句加大括号，命名优先表达业务含义，异常保留原因。
- 按真实负载考虑高并发、高可用和高性能，关注有界并发、租约、超时和故障恢复。性能数字必须有对应测量。

## 五项 Java 强制规则

1. 命名和格式统一由仓库的 [Checkstyle 配置](config/checkstyle.xml) 检查，IDE 可导入同一文件。生产源码在 Maven 的 `validate` 阶段执行检查。仅做静态检查时可执行 `mvn checkstyle:check`。
2. 捕获异常后保留原始原因并向上抛出，或在负责重试、降级的边界记录异常堆栈并执行明确的恢复动作。写事务对受检异常和运行时异常都回滚。手动 JDBC 事务显式回滚，回滚失败作为 suppressed 异常保留。禁止在 `finally` 中 `return`。
3. 锁使用私有且不可重新赋值的对象。同一份可变状态的所有读写共用一把锁。业务线程池显式设置线程数、队列容量和拒绝策略，禁用 `Executors` 工厂。定时任务取消后及时移出队列。日期解析使用不可变的 `DateTimeFormatter`，禁止在线程间共享 `SimpleDateFormat`。
4. 使用 `Collectors.toMap` 时必须提供符合业务语义的合并函数。重复键属于数据错误时显式抛错。遍历集合并删除当前元素使用 `Iterator.remove()`，按条件批量删除可使用 `removeIf`。
5. 业务日志携带 `traceId`，异步任务沿用提交方的链路。异常日志保留异常类型、调用栈和原因链。供应商响应、金融原文、凭据或连接串可能出现在异常消息中，写日志前脱敏。客户端只接收业务错误码。

## 与项目负责人的协作方式

- 用中文直接给结果、文件位置和验证范围。解释功能时用一条具体业务链路讲清输入、处理和输出，控制进度消息和篇幅。
- 项目在 `D:\java\code\LedgerLens`。当前阶段优先写产品代码和明确要求的文档。采用静态检查；安装服务、启动程序、运行测试和打包等到负责人明确要求。
- README 写给实际使用者，保留可操作的例子。简历与面试稿分开，简历为 `C:\Users\test\Desktop\1简历.docx`，详细讲稿为 `C:\Users\test\Desktop\面试.docx`。只在明确要求时编辑对应文件。
