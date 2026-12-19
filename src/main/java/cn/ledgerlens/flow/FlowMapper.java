package cn.ledgerlens.flow;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 流程实例、节点检查点、事件和待办任务。 */
@Mapper
public interface FlowMapper {
    /**
     * 创建就绪状态的流程实例并保存原始问题和执行计划。
     *
     * @param id 流程实例编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @param question 用户问题
     * @param plan 执行计划 JSON
     * @return 新增行数，实例编号已存在时为零
     */
    int createInstance(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("question") String question, @Param("plan") String plan);

    /**
     * 按租户和所属用户锁定流程实例，供领取或恢复执行时核对状态。
     *
     * @param id 流程实例编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @return 原始问题、计划、状态、结果和租约有效性，未匹配时返回 {@code null}
     */
    Instance lockInstance(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 写入新的执行令牌和租约到期时间，将流程切换为运行中。
     *
     * @param token 本次执行的租约令牌
     * @param id 流程实例编号
     * @return 更新的流程实例数
     */
    int acquire(@Param("token") UUID token, @Param("id") UUID id);

    /**
     * 仅为令牌匹配、仍在运行且租约未过期的流程续租。
     *
     * @param id 流程实例编号
     * @param token 本次执行的租约令牌
     * @return 更新行数，为零表示续租失败
     */
    int heartbeat(@Param("id") UUID id, @Param("token") UUID token);

    /**
     * 锁定流程实例，供调用方在写回前核验执行权。
     *
     * @param id 流程实例编号
     * @return 流程状态、令牌及租约有效性，实例不存在时返回 {@code null}
     */
    LeaseRow lockLease(@Param("id") UUID id);

    /**
     * 创建执行中的步骤，或重新启动待执行和失败的步骤。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param ordinal 步骤在流程中的顺序号
     * @return 新增或更新的行数，已有步骤不允许启动时为零
     */
    int startStep(@Param("id") UUID id, @Param("step") String step, @Param("ordinal") int ordinal);

    /**
     * 为节点创建待执行的检查点，不覆盖已有执行进度。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param node 节点标识
     * @param agent 智能体名称
     * @return 新增行数，检查点已存在时为零
     */
    int createCheckpoint(@Param("id") UUID id, @Param("step") String step, @Param("node") String node,
        @Param("agent") String agent);

    /**
     * 读取节点检查点保存的回复，供恢复执行时复用。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param node 节点标识
     * @return 回复的 JSON 文本，检查点不存在或尚无回复时返回 {@code null}
     */
    String cachedReply(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    /**
     * 将节点置为执行中并递增尝试次数，未绑定待办项时关联当前待办项。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param node 节点标识
     * @return 更新的检查点行数
     */
    int beginNode(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    /**
     * 保存节点回复并将检查点标记为完成。
     *
     * @param reply 节点回复的 JSON 文本
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param node 节点标识
     * @return 更新的检查点行数
     */
    int completeNode(@Param("reply") String reply, @Param("id") UUID id, @Param("step") String step,
        @Param("node") String node);

    /**
     * 将执行中的步骤标记为完成。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @return 更新行数，未匹配到执行中的步骤时为零
     */
    int completeStep(@Param("id") UUID id, @Param("step") String step);

    /**
     * 保存流程最终结果，标记执行成功并释放租约。
     *
     * @param result 执行结果的 JSON 字符串
     * @param id 流程实例编号
     * @return 更新的流程实例数
     */
    int succeed(@Param("result") String result, @Param("id") UUID id);

    /**
     * 将流程置为可重试状态并清除令牌和租约。
     *
     * @param id 流程实例编号
     * @return 更新的流程实例数
     */
    int releaseForRetry(@Param("id") UUID id);

    /**
     * 将流程中仍在执行的步骤标记为失败。
     *
     * @param id 流程实例编号
     * @return 标记失败的步骤数
     */
    int failSteps(@Param("id") UUID id);

    /**
     * 将流程中仍在执行的节点检查点标记为失败。
     *
     * @param id 流程实例编号
     * @return 标记失败的检查点数
     */
    int failNodes(@Param("id") UUID id);

    /**
     * 按序号升序读取游标之后的流程事件。
     *
     * @param id 流程实例编号
     * @param after 已读取的最后一个事件序号，不含该序号
     * @return 最多 200 条流程事件
     */
    List<Map<String, Object>> events(@Param("id") UUID id, @Param("after") long after);

    /**
     * 按执行顺序读取流程步骤。
     *
     * @param id 流程实例编号
     * @return 步骤名称、序号和状态列表
     */
    List<Map<String, Object>> steps(@Param("id") UUID id);

    /**
     * 按步骤名称和节点标识读取流程检查点。
     *
     * @param id 流程实例编号
     * @return 节点所属步骤、智能体、状态、尝试次数和关联待办序号列表
     */
    List<Map<String, Object>> checkpoints(@Param("id") UUID id);

    /**
     * 按租户和所属用户查询可见的流程实例。
     *
     * @param id 流程实例编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @return 实例编号和状态，实例不存在或不可见时为空
     */
    Optional<Map<String, Object>> visibleInstance(@Param("id") UUID id, @Param("tenant") String tenant,
        @Param("owner") String owner);

    /**
     * 在变更流程状态前按租户和所属用户锁定实例。
     *
     * @param id 流程实例编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @return 原始问题、当前状态和等待的审批编号，未匹配时返回 {@code null}
     */
    ControlRow lockControl(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /**
     * 设置流程状态并清除执行令牌和租约。
     *
     * @param status 目标状态
     * @param id 流程实例编号
     * @param approvalId 本次暂停等待的审批编号，手动暂停和恢复时为空
     * @return 更新的流程实例数
     */
    int changeStatus(@Param("status") String status, @Param("id") UUID id, @Param("approvalId") UUID approvalId);

    /**
     * 批量变更网关任务下符合任一指定原状态的子流程，并释放其租约。
     *
     * @param status 目标状态
     * @param id 父级网关任务编号
     * @param fromStatus 允许变更的原状态
     * @param alternateStatus 另一种允许变更的原状态
     * @return 更新的子流程数
     */
    int changeChildren(@Param("status") String status, @Param("id") UUID id, @Param("fromStatus") String fromStatus,
        @Param("alternateStatus") String alternateStatus);

    /**
     * 按序号升序读取流程待办项。
     *
     * @param id 流程实例编号
     * @return 待办项的序号、标题和状态列表
     */
    List<Map<String, Object>> todos(@Param("id") UUID id);

    /**
     * 向流程添加一项尚未开始的待办事项。
     *
     * @param id 流程实例编号
     * @param ordinal 待办项序号
     * @param title 待办项标题
     * @return 新增的待办项数
     */
    int addTodo(@Param("id") UUID id, @Param("ordinal") int ordinal, @Param("title") String title);

    /**
     * 将指定的执行中待办项更新为目标状态。
     *
     * @param next 待办项的目标状态
     * @param id 流程实例编号
     * @param ordinal 待办项序号
     * @return 更新行数，未匹配到执行中待办项时为零
     */
    int finishTodo(@Param("next") String next, @Param("id") UUID id, @Param("ordinal") int ordinal);

    /**
     * 当流程没有正在执行的待办项时，启动序号最小的待办项。
     *
     * @param id 流程实例编号
     * @return 启动的待办项数，无可启动项时为零
     */
    int startNextTodo(@Param("id") UUID id);

    /**
     * 为尚未绑定待办项的节点检查点写入当前执行中的待办序号。
     *
     * @param id 流程实例编号
     * @param step 步骤名称
     * @param node 节点标识
     * @return 匹配的检查点行数，无执行中的待办项时序号仍为空
     */
    int bindTodo(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    /**
     * 追加一条流程执行事件。
     *
     * @param id 流程实例编号
     * @param kind 事件类型
     * @param node 节点标识
     * @param detail 事件详情
     * @return 新增的事件行数
     */
    int appendEvent(@Param("id") UUID id, @Param("kind") String kind, @Param("node") String node,
        @Param("detail") String detail);

    /** 流程启动时锁定的输入、状态和执行计划。 */
    record Instance(String question, String plan, String status, String result, boolean live) {
    }

    /** 写回前锁定的执行令牌及有效期。 */
    record LeaseRow(String status, UUID token, boolean live) {
    }

    /** 控制操作前锁定的原始问题、状态及审批等待项。 */
    record ControlRow(String question, String status, UUID waitingApprovalId) {
    }
}
