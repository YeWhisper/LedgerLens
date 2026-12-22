package cn.ledgerlens.gateway.execution;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 助手任务入队、租约、会话证据与 SSE 事件。 */
@Mapper
public interface GatewayMapper extends BaseMapper<GatewayRun> {
    /**
     * 按创建时间读取用户会话中最近一次任务的调查证据。
     *
     * @param thread 助手会话编号
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @return 最新任务的调查证据，没有任务或该任务没有证据时返回 {@code null}
     */
    String latestEvidence(@Param("thread") UUID thread, @Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 获取租户级事务锁，串行处理网关任务的配额检查和入队。
     *
     * @param tenant 租户标识
     */
    void lockTenant(@Param("tenant") String tenant);

    /**
     * 创建助手会话，保留已有会话的归属和标题。
     *
     * @param id 助手会话编号
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param title 会话标题
     * @return 新增行数，会话已存在时为零
     */
    int ensureThread(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("title") String title);

    /**
     * 将请求、权限、执行计划和调查证据一并写入网关队列。
     *
     * @param task 待入队的任务及其执行上下文
     * @return 新增行数，发生唯一键冲突时为零
     */
    int enqueue(@Param("task") Submission task);

    /**
     * 在当前租约下首次归档专项归因与行情，防止过期执行者覆盖接管结果。
     * 租约接管会沿用尝试次数，因此写入还需匹配轮次，并要求尚无补充证据。
     *
     * @param id 网关任务编号
     * @param tenant 任务租户
     * @param owner 报告持有人
     * @param attempt 当前业务尝试次数
     * @param epoch 接管或恢复后的租约轮次
     * @param analysis 已核验的补充证据 JSON
     * @return 成功写入为一，证据已存在或租约失效为零
     */
    int archiveAnalysis(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("attempt") int attempt, @Param("epoch") int epoch, @Param("analysis") String analysis);

    /**
     * 登记网关任务与挂载子流程的关联。
     *
     * @param child 子流程编号
     * @param run 父级网关任务编号
     * @return 新增行数，发生唯一键冲突时为零
     */
    int linkChild(@Param("child") UUID child, @Param("run") UUID run);

    /**
     * 查询本人任务状态，有调查证据时同时校验前后两期所需权限。
     *
     * @param id 网关任务编号
     * @param tenant 租户标识
     * @param owner 任务提交人标识
     * @param scopes 当前用户的权限范围 JSON 数组
     * @return 会话编号、任务状态和结果，任务不存在或不可见时为空
     */
    Optional<RunState> state(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("scopes") String scopes);

    /**
     * 仅允许续写本会话最近一轮触顶的回答，排除本次新任务，禁止跨会话或降权后取回上下文。
     *
     * @param source 上一轮运行编号
     * @param current 本次续写运行编号
     * @param thread 会话编号
     * @param tenant 租户标识
     * @param owner 会话所属用户
     * @param scopes 当前授权范围
     * @return 上一轮问题和可展示回答，无法续写时为空
     */
    Optional<Continuation> continuation(@Param("source") UUID source, @Param("current") UUID current,
        @Param("thread") UUID thread, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("scopes") String scopes);

    /**
     * 按创建时间倒序查询用户在指定会话中的任务历史。
     *
     * @param thread 助手会话编号
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @return 包含问答、任务状态和调查证据的历史记录，最多 100 条
     */
    List<Map<String, Object>> history(@Param("thread") UUID thread, @Param("tenant") String tenant,
        @Param("owner") String owner);

    /**
     * 查询指定会话中最近完成且带有调查证据的任务。
     * 仅向模型提供当前仍有权查看两期制度的问答，避免撤权后通过追问读回原文。
     *
     * @param thread 助手会话编号
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param scopes 本次调用允许访问的制度权限 JSON 数组
     * @return 按创建时间倒序排列的问答片段，最多 6 条
     */
    List<Map<String, Object>> recentResearch(@Param("thread") UUID thread, @Param("tenant") String tenant,
        @Param("owner") String owner, @Param("scopes") String scopes);

    /**
     * 按创建时间倒序列出用户的助手会话。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @return 包含编号、标题和创建时间的会话列表，最多 100 个
     */
    List<Map<String, Object>> threads(@Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 跳过已锁定的任务，锁定一条可出队或运行租约已到期的网关任务。
     *
     * @return 待执行的任务及其上下文，无可用任务时返回 {@code null}
     */
    GatewayRun lockNext();

    /**
     * 将网关任务置为运行中，记录尝试序号并签发租约。
     *
     * @param attempt 本次执行的尝试序号
     * @param epoch 恢复或接管后的执行轮次
     * @param id 网关任务编号
     * @return 更新的任务行数
     */
    int startAttempt(@Param("attempt") int attempt, @Param("epoch") int epoch, @Param("id") UUID id);

    /**
     * 仅当运行中的任务仍处于本次尝试和恢复轮次且租约有效时续租。
     *
     * @param id 网关任务编号
     * @param attempt 本次执行的尝试序号
     * @param epoch 任务恢复轮次
     * @return 更新行数，为零表示续租失败
     */
    int renew(@Param("id") UUID id, @Param("attempt") int attempt, @Param("epoch") int epoch);

    /**
     * 检查网关任务对应的流程是否已就绪。
     *
     * @param id 网关任务编号
     * @return 对应流程存在且状态为 READY 时为真
     */
    boolean ready(@Param("id") UUID id);

    /** 检查流程是否仍在执行或已有可回放结果，避免把网关写回异常判为流程失败。 */
    boolean liveOrSucceeded(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 清除租约并重置尝试次数，使任务立即重新入队。
     *
     * @param id 网关任务编号
     * @return 更新的任务行数
     */
    int requeue(@Param("id") UUID id);

    /**
     * 写入网关任务状态和执行结果并释放租约。
     *
     * @param state 本次执行结束后的状态
     * @param result 任务返回的结果文本
     * @param id 网关任务编号
     * @return 更新的任务行数
     */
    int finish(@Param("state") String state, @Param("result") String result, @Param("id") UUID id);

    /**
     * 清除当前租约，将任务放回队列并延迟三秒重试。
     *
     * @param id 网关任务编号
     * @return 更新的任务行数
     */
    int retry(@Param("id") UUID id);

    /** 已持有网关行锁时退还本次尝试，递增轮次使原执行凭据永久失效。 */
    int defer(@Param("id") UUID id);

    /**
     * 将网关任务标记为失败并清除租约。
     *
     * @param id 网关任务编号
     * @return 更新的任务行数
     */
    int fail(@Param("id") UUID id);

    /**
     * 按尝试序号和恢复轮次锁定仍在运行且租约有效的任务。
     *
     * @param id 网关任务编号
     * @param attempt 本次执行的尝试序号
     * @param epoch 任务恢复轮次
     * @return 已锁定的任务编号，不符合条件时返回 {@code null}
     */
    UUID lockLease(@Param("id") UUID id, @Param("attempt") int attempt, @Param("epoch") int epoch);

    /**
     * 反查挂载指定子流程的网关任务。
     *
     * @param child 子流程编号
     * @return 父级网关任务编号列表
     */
    List<UUID> parentRuns(@Param("child") UUID child);

    /**
     * 按租户和提交人锁定网关任务，供暂停或恢复前检查状态。
     *
     * @param id 网关任务编号
     * @param tenant 租户标识
     * @param owner 任务提交人标识
     * @return 仅含当前任务状态的列表，未匹配时返回空列表
     */
    List<String> lockState(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 暂停运行中的任务并清除租约。
     *
     * @param id 网关任务编号
     * @return 更新行数，任务不在运行中时为零
     */
    int pause(@Param("id") UUID id);

    /**
     * 将已暂停的任务重新入队，重置尝试次数并递增恢复轮次以区分旧执行。
     *
     * @param id 网关任务编号
     * @return 更新行数，任务未暂停时为零
     */
    int resume(@Param("id") UUID id);

    /**
     * 持久化一条网关任务事件，供客户端断线后重放。
     *
     * @param id 网关任务编号
     * @param event 事件内容的 JSON 字符串
     * @return 新增的事件行数
     */
    int appendEvent(@Param("id") UUID id, @Param("event") String event);

    /**
     * 按序号升序读取游标之后的网关事件。
     *
     * @param id 网关任务编号
     * @param after 已读取的最后一个事件序号，不含该序号
     * @return 最多 96 条可重放的事件帧
     */
    List<FrameRow> frames(@Param("id") UUID id, @Param("after") long after);

    /**
     * 同一事务写入的任务、授权、计划及证据。
     *
     * @param id 网关任务编号，同一请求重复提交时用于查找原任务
     * @param thread 承载本轮对话的会话编号
     * @param tenant 提交人所在的租户标识，用于隔离不同租户的任务
     * @param owner 提交任务的用户标识，用于校验任务归属
     * @param fingerprint 归一化请求的 SHA-256 摘要，用于判断同一任务编号对应的输入是否一致
     * @param payload 补齐会话和任务编号、对问题脱敏后保存的请求 JSON
     * @param scopes 提交时用户权限范围的 JSON 数组，供后台恢复执行身份
     * @param plan 提交时确定的主执行计划 JSON，供后台按提交时的配置执行
     * @param mountedPlan 智能体挂载的子工作流计划 JSON，未挂载时为 {@code null}
     * @param traceId 提交请求的链路标识，用于关联异步执行日志
     * @param spanId 提交请求在链路中的操作标识，后台追踪用它关联上游调用
     * @param sampled 提交请求的链路是否被采样，供后台执行沿用
     * @param investigation 本轮持仓对比和制度证据的 JSON，供后台执行及后续追问使用
     */
    record Submission(UUID id, UUID thread, String tenant, String owner, String fingerprint, String payload,
        String scopes, String plan, String mountedPlan, String traceId, String spanId, Boolean sampled,
        String investigation) {
    }

    /**
     * 已校验归属及制度权限的任务状态。
     *
     * @param thread 查询到的任务所属的会话编号
     * @param state 数据库中记录的任务状态，如排队中、运行中或已完成
     * @param result 任务写回的答复正文，尚无答复时为 {@code null}
     * @param answerEnd 研究回答的结束标记，未结束或旧记录为 null
     */
    record RunState(UUID thread, String state, String result, String answerEnd) {
    }

    /** 续写只使用已授权的问答，不读取工具参数或未核验的模型输出。 */
    record Continuation(String question, String answer) {
    }

    /**
     * 按游标返回的持久化事件。
     *
     * @param id 持久化事件的递增序号，用于按游标分页读取
     * @param event 数据库中保存的事件 JSON 字符串，回放前解析为事件对象
     */
    record FrameRow(long id, String event) {
    }

    /**
     * 查询同一租户下本人提交的网关任务，供调用方校验重复请求。
     *
     * @param id 网关任务编号
     * @param tenant 租户标识
     * @param owner 任务提交人标识
     * @return 仅包含会话编号和请求指纹的记录，未找到时返回 {@code null}
     */
    default GatewayRun findSubmission(UUID id, String tenant, String owner) {
        return selectOne(Wrappers.lambdaQuery(GatewayRun.class)
            .select(GatewayRun::getThreadId, GatewayRun::getFingerprint)
            .eq(GatewayRun::getId, id)
            .eq(GatewayRun::getTenant, tenant)
            .eq(GatewayRun::getOwnerId, owner));
    }

    /**
     * 统计本租户排队中、运行中和已暂停的网关任务。
     *
     * @param tenant 租户标识
     * @return 占用租户配额的任务数
     */
    default long activeCount(String tenant) {
        return selectCount(Wrappers.lambdaQuery(GatewayRun.class)
            .eq(GatewayRun::getTenant, tenant)
            .in(GatewayRun::getState, "QUEUED", "RUNNING", "PAUSED"));
    }

    /**
     * 判断会话中是否仍有排队中、运行中或已暂停的任务。
     *
     * @param thread 助手会话编号
     * @return 存在任一此类任务时为真
     */
    default boolean activeThread(UUID thread) {
        return exists(Wrappers.lambdaQuery(GatewayRun.class)
            .eq(GatewayRun::getThreadId, thread)
            .in(GatewayRun::getState, "QUEUED", "RUNNING", "PAUSED"));
    }
}
