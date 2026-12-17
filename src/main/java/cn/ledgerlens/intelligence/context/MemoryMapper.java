package cn.ledgerlens.intelligence.context;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 助手会话记忆、异步提取以及按版本更新的用户画像。 */
@Mapper
public interface MemoryMapper {
    /**
     * 按租户、用户和对话轮次查询已保存的回复。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param id 对话轮次编号
     * @return 请求哈希和原始结果，未找到时返回 {@code null}
     */
    SavedTurn existing(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id);

    /**
     * 在写入对话前锁定属于当前用户且执行轮次匹配、租约有效的运行中任务。
     *
     * @param id 网关任务编号
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param epoch 任务恢复轮次
     * @param attempt 网关任务的尝试序号
     * @return 已锁定的网关任务编号，条件不满足时返回 {@code null}
     */
    UUID lockAttempt(@Param("id") UUID id, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("epoch") int epoch, @Param("attempt") int attempt);

    /**
     * 保存一轮对话及请求指纹，保留已写入的同一轮对话。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @param id 对话轮次编号
     * @param agent 智能体名称
     * @param hash 请求内容的哈希值
     * @param question 用户问题
     * @param result 执行结果的 JSON 字符串
     * @return 新增行数，发生唯一键冲突时为零
     */
    int insertTurn(@Param("tenant") String tenant, @Param("subject") String subject, @Param("session") UUID session,
        @Param("id") UUID id, @Param("agent") String agent, @Param("hash") String hash,
        @Param("question") String question, @Param("result") String result);

    /**
     * 查询用户会话的最新对话序号。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @return 最大对话序号，会话中没有记录时为零
     */
    long revision(@Param("tenant") String tenant, @Param("subject") String subject, @Param("session") UUID session);

    /**
     * 在同一数据库快照中读取近期对话、会话摘要和各画像字段的来源版本。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @return 生成缓存键所需的版本信息，不包含问答和画像正文
     */
    Revisions revisions(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session);

    /**
     * 按对话序号倒序读取用户会话近 30 天的问答。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @return 最近的对话记录，最多 8 轮
     */
    List<RecentTurn> recent(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session);

    /**
     * 读取用户会话已生成的摘要。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @return 会话摘要，尚未生成时为空
     */
    Optional<String> summary(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session);

    /**
     * 查询用户画像中已保存的字段。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @return 画像字段及对应的值
     */
    List<FieldRow> profile(@Param("tenant") String tenant, @Param("subject") String subject);

    /**
     * 按创建时间倒序查询用户的记忆，供调用方计算相关性。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @return 最多 160 条记忆及其重要度和距今的天数
     */
    List<FactRow> recall(@Param("tenant") String tenant, @Param("subject") String subject);

    /**
     * 按余弦距离从用户记忆中检索与输入向量相近的事实。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param vector 查询向量的文本表示
     * @return 距离小于 0.65 的事实，按距离升序最多返回 4 条
     */
    List<String> nearest(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("vector") String vector);

    /**
     * 跳过已锁定的记录，领取一轮待提取或处理超时的对话并递增尝试次数。
     *
     * @return 对话内容和本次提取信息，无可领取记录时返回 {@code null}
     */
    Enrichment claim();

    /**
     * 仅更新尝试序号匹配的提取任务，记录失败后的状态并推迟下次可用时间。
     *
     * @param status 等待重试或最终失败的状态
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param id 对话轮次编号
     * @param attempt 本次记忆提取的尝试序号
     * @return 更新行数，尝试序号不匹配时为零
     */
    int retry(@Param("status") String status, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("id") UUID id, @Param("attempt") int attempt);

    /**
     * 在指定序号及以前的对话中跳过最近三轮，读取用于生成摘要的历史问答。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @param seq 参与查询的最大对话序号，包含该序号
     * @return 按序号倒序排列的历史问答，最多 12 轮
     */
    List<HistoryRow> history(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session, @Param("seq") long seq);

    /**
     * 将仍在处理且尝试序号匹配的记忆提取任务标记为完成。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param id 对话轮次编号
     * @param attempt 本次记忆提取的尝试序号
     * @return 更新行数，为零表示本次尝试未能完成写回
     */
    int complete(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id,
        @Param("attempt") int attempt);

    /**
     * 保存从本轮对话提取的事实及重要度，保留已有记录。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param id 对话轮次编号
     * @param fact 提取出的事实文本
     * @param importance 事实的重要度评分
     * @return 新增行数，发生唯一键冲突时为零
     */
    int saveFact(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id,
        @Param("fact") String fact, @Param("importance") double importance);

    /**
     * 为该用户本轮对话对应的记忆写入向量。
     *
     * @param vector 记忆向量的文本表示
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param id 对话轮次编号
     * @return 更新的记忆行数
     */
    int saveVector(@Param("vector") String vector, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("id") UUID id);

    /**
     * 写入用户画像字段，仅在来源对话序号更大时覆盖已有值。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param field 画像字段名
     * @param value 画像字段值
     * @param seq 来源对话的序号
     * @return 新增或更新的行数，来源序号未递增时为零
     */
    int updateProfile(@Param("tenant") String tenant, @Param("subject") String subject, @Param("field") String field,
        @Param("value") String value, @Param("seq") long seq);

    /**
     * 保存会话摘要，避免先前轮次的提取结果覆盖较新的摘要。
     *
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param session 会话编号
     * @param summary 根据历史问答生成的摘要
     * @param seq 来源对话的序号
     * @return 新增或更新的行数，来源序号未递增时为零
     */
    int updateSummary(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session, @Param("summary") String summary, @Param("seq") long seq);

    /** 幂等重放使用的原始请求指纹和结果。 */
    record SavedTurn(String hash, String result) {
    }

    /** 短期上下文中按序排列的问答。 */
    record RecentTurn(long seq, String question, String result) {
    }

    /** 对话和摘要使用各自的来源序号，画像保留每个字段的序号以识别乱序写入。 */
    record Revisions(long turn, long summary, String profile) {
    }

    /** 用户画像中的单个字段。 */
    record FieldRow(String field, String value) {
    }

    /** 本地记忆的内容、重要度和经过的天数。 */
    record FactRow(String fact, double importance, double ageDays) {
    }

    /** 已原子领取的记忆提取任务。 */
    record Enrichment(String tenant, String subject, UUID turnId, UUID sessionId, long seq, String question,
        String result, int attempts) {
    }

    /** 生成摘要的历史问题和回答。 */
    record HistoryRow(String question, String answer) {
    }
}
