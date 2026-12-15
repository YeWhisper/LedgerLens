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
    int createInstance(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("question") String question, @Param("plan") String plan);

    Instance lockInstance(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    int acquire(@Param("token") UUID token, @Param("id") UUID id);

    int heartbeat(@Param("id") UUID id, @Param("token") UUID token);

    LeaseRow lockLease(@Param("id") UUID id);

    int startStep(@Param("id") UUID id, @Param("step") String step, @Param("ordinal") int ordinal);

    int createCheckpoint(@Param("id") UUID id, @Param("step") String step, @Param("node") String node,
        @Param("agent") String agent);

    String cachedReply(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    int beginNode(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    int completeNode(@Param("reply") String reply, @Param("id") UUID id, @Param("step") String step,
        @Param("node") String node);

    int completeStep(@Param("id") UUID id, @Param("step") String step);

    int succeed(@Param("result") String result, @Param("id") UUID id);

    int releaseForRetry(@Param("id") UUID id);

    int failSteps(@Param("id") UUID id);

    int failNodes(@Param("id") UUID id);

    List<Map<String, Object>> events(@Param("id") UUID id, @Param("after") long after);

    List<Map<String, Object>> steps(@Param("id") UUID id);

    List<Map<String, Object>> checkpoints(@Param("id") UUID id);

    Optional<Map<String, Object>> visibleInstance(@Param("id") UUID id, @Param("tenant") String tenant,
        @Param("owner") String owner);

    ControlRow lockControl(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    int changeStatus(@Param("status") String status, @Param("id") UUID id);

    int changeChildren(@Param("status") String status, @Param("id") UUID id, @Param("fromStatus") String fromStatus,
        @Param("alternateStatus") String alternateStatus);

    List<Map<String, Object>> todos(@Param("id") UUID id);

    int addTodo(@Param("id") UUID id, @Param("ordinal") int ordinal, @Param("title") String title);

    int finishTodo(@Param("next") String next, @Param("id") UUID id, @Param("ordinal") int ordinal);

    int startNextTodo(@Param("id") UUID id);

    int bindTodo(@Param("id") UUID id, @Param("step") String step, @Param("node") String node);

    int appendEvent(@Param("id") UUID id, @Param("kind") String kind, @Param("node") String node,
        @Param("detail") String detail);

    /** 流程启动时锁定的输入、状态和执行计划。 */
    record Instance(String question, String plan, String status, String result, boolean live) {
    }

    /** 写回前锁定的执行令牌及有效期。 */
    record LeaseRow(String status, UUID token, boolean live) {
    }

    /** 控制操作前锁定的原始问题和当前状态。 */
    record ControlRow(String question, String status) {
    }
}
