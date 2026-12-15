package cn.ledgerlens.intelligence.context;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 助手会话记忆、异步提取以及按版本更新的用户画像。 */
@Mapper
public interface MemoryMapper {
    SavedTurn existing(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id);

    UUID lockAttempt(@Param("id") UUID id, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("epoch") int epoch, @Param("attempt") int attempt);

    int insertTurn(@Param("tenant") String tenant, @Param("subject") String subject, @Param("session") UUID session,
        @Param("id") UUID id, @Param("agent") String agent, @Param("hash") String hash,
        @Param("question") String question, @Param("result") String result);

    long revision(@Param("tenant") String tenant, @Param("subject") String subject, @Param("session") UUID session);

    List<RecentTurn> recent(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session);

    Optional<String> summary(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session);

    List<FieldRow> profile(@Param("tenant") String tenant, @Param("subject") String subject);

    List<FactRow> recall(@Param("tenant") String tenant, @Param("subject") String subject);

    List<String> nearest(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("vector") String vector);

    Enrichment claim();

    int retry(@Param("status") String status, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("id") UUID id, @Param("attempt") int attempt);

    List<HistoryRow> history(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session, @Param("seq") long seq);

    int complete(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id,
        @Param("attempt") int attempt);

    int saveFact(@Param("tenant") String tenant, @Param("subject") String subject, @Param("id") UUID id,
        @Param("fact") String fact, @Param("importance") double importance);

    int saveVector(@Param("vector") String vector, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("id") UUID id);

    int updateProfile(@Param("tenant") String tenant, @Param("subject") String subject, @Param("field") String field,
        @Param("value") String value, @Param("seq") long seq);

    int updateSummary(@Param("tenant") String tenant, @Param("subject") String subject,
        @Param("session") UUID session, @Param("summary") String summary, @Param("seq") long seq);

    /** 幂等重放使用的原始请求指纹和结果。 */
    record SavedTurn(String hash, String result) {
    }

    /** 短期上下文中按序排列的问答。 */
    record RecentTurn(long seq, String question, String result) {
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
