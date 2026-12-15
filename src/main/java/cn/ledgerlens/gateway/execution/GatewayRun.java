package cn.ledgerlens.gateway.execution;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.util.UUID;

/** 助手任务的领取投影。JSON 字段在取出后再按业务类型解析。 */
@TableName("gw_run")
public class GatewayRun {
    @TableId(type = IdType.INPUT)
    private UUID id;
    private UUID threadId;
    private String tenant;
    private String ownerId;
    private String state;
    private String fingerprint;
    private String payload;
    private String scopes;
    private String plan;
    private String mountedPlan;
    private String investigation;
    private int attempt;
    private int resumeEpoch;
    private String parentTraceId;
    private String parentSpanId;
    private Boolean parentSampled;

    public UUID getId() { return id; }
    public UUID getThreadId() { return threadId; }
    public String getTenant() { return tenant; }
    public String getOwnerId() { return ownerId; }
    public String getState() { return state; }
    public String getFingerprint() { return fingerprint; }
    public String getPayload() { return payload; }
    public String getScopes() { return scopes; }
    public String getPlan() { return plan; }
    public String getMountedPlan() { return mountedPlan; }
    public String getInvestigation() { return investigation; }
    public int getAttempt() { return attempt; }
    public int getResumeEpoch() { return resumeEpoch; }
    public String getParentTraceId() { return parentTraceId; }
    public String getParentSpanId() { return parentSpanId; }
    public Boolean getParentSampled() { return parentSampled; }
}
