package cn.ledgerlens.research.review;

import cn.ledgerlens.research.Domain.Actor;
import cn.ledgerlens.research.Domain.Question;
import cn.ledgerlens.shared.InputPrivacy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;
import java.util.UUID;

/** 检查申请的持久化字段，领取次数、入队时间和租约由数据库管理。 */
@TableName("research_run")
public class ResearchRun {
    @TableId(type = IdType.INPUT)
    private UUID id;
    private String tenant;
    private String ownerId;
    private String requestKey;
    private String requestHash;
    private UUID snapshotId;
    private UUID parentId;
    private String question;
    private String workflow;
    private String status;
    private Integer attempts;
    private Instant createdAt;
    private String result;

    static ResearchRun queued(Actor actor, String key, String digest, UUID snapshot, Question input) {
        var run = new ResearchRun();
        run.id = UUID.randomUUID();
        run.tenant = actor.tenant();
        run.ownerId = actor.subject();
        run.requestKey = key;
        run.requestHash = digest;
        run.snapshotId = snapshot;
        run.parentId = input.previousRunId();
        run.question = InputPrivacy.redact(input.question(), 1500);
        run.workflow = input.workflow() == null ? null : input.workflow().name();
        run.status = "QUEUED";
        return run;
    }

    public UUID getId() { return id; }
    public String getTenant() { return tenant; }
    public String getOwnerId() { return ownerId; }
    public String getRequestKey() { return requestKey; }
    public String getRequestHash() { return requestHash; }
    public UUID getSnapshotId() { return snapshotId; }
    public UUID getParentId() { return parentId; }
    public String getQuestion() { return question; }
    public String getStatus() { return status; }
    public Integer getAttempts() { return attempts; }
    public Instant getCreatedAt() { return createdAt; }
    public String getResult() { return result; }
}
